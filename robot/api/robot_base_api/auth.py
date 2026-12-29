"""トークンの照合。P1 は開発用の1つだけで、ペアリングは P2 で足す。"""

import hmac

DEV_CLIENT_ID = "dev"


class Authenticator:
    def __init__(self, dev_token: str | None) -> None:
        self._dev_token = dev_token

    def client_id(self, authorization: str | None) -> str | None:
        """正しければ端末の ID、不正なら None。"""
        if self._dev_token is None or authorization is None:
            return None
        scheme, _, token = authorization.partition(" ")
        if scheme.lower() != "bearer":
            return None
        # 時間差から値を推測されないように、== で比べない
        if not hmac.compare_digest(token.encode(), self._dev_token.encode()):
            return None
        return DEV_CLIENT_ID
