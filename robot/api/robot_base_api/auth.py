"""トークンの照合と、ペアリングの受付。"""

import hmac
import time
from collections.abc import Callable

from robot_base_common.constants import Pairing as Limits
from robot_base_common.messages import ErrorCode

from .clients import ClientStore

DEV_CLIENT_ID = "dev"


class Authenticator:
    def __init__(self, clients: ClientStore, dev_token: str | None) -> None:
        self._clients = clients
        self._dev_token = dev_token

    def client_id(self, authorization: str | None) -> str | None:
        """正しければ端末の ID、不正なら None。"""
        if authorization is None:
            return None
        scheme, _, token = authorization.partition(" ")
        if scheme.lower() != "bearer" or not token:
            return None
        # 時間差から値を推測されないように、== で比べない
        if self._dev_token is not None and hmac.compare_digest(
            token.encode(), self._dev_token.encode()
        ):
            return DEV_CLIENT_ID
        return self._clients.find(token)


class PairingWindow:
    """起動から10分だけ開く。5回失敗したら、次の起動まで閉じる。"""

    def __init__(self, secret: str | None, now: Callable[[], float] = time.monotonic) -> None:
        self._secret = secret
        self._now = now
        self._started_at = now()
        self._failures = 0

    @property
    def open(self) -> bool:
        elapsed_ms = (self._now() - self._started_at) * 1000
        return (
            self._secret is not None
            and elapsed_ms < Limits.OPEN_MS
            and self._failures < Limits.MAX_FAILURES
        )

    def check(self, secret: str) -> ErrorCode | None:
        if self._secret is None or not self.open:
            return "PAIRING_CLOSED"
        if not hmac.compare_digest(secret.encode(), self._secret.encode()):
            self._failures += 1
            return "PAIRING_FAILED"
        return None
