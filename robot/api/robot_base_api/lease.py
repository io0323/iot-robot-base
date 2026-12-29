"""操縦権。端末ごとに1つだけ渡し、使うのは取った接続だけにする。"""

import time
from collections.abc import Callable
from typing import Literal

from robot_base_common.constants import ControlLease as Limits
from robot_base_common.messages import ErrorCode

type Holder = Literal["self", "other", "none"]


class ControlLease:
    def __init__(self, now: Callable[[], float] = time.monotonic) -> None:
        self._now = now
        self._client_id: str | None = None
        self._connection: object | None = None
        self._lost_at = 0.0

    def acquire(self, client_id: str, connection: object) -> ErrorCode | None:
        self._expire()
        if self._client_id not in (None, client_id):
            return "CONTROL_BUSY"
        # 同じ端末の新しい接続へは、古い接続が残っていても移す
        self._client_id, self._connection = client_id, connection
        return None

    def release(self, connection: object) -> None:
        if self.holds(connection):
            self._client_id = self._connection = None

    def holds(self, connection: object) -> bool:
        return self._connection is not None and self._connection is connection

    def disconnected(self, connection: object) -> None:
        """すぐには空けず、同じ端末がつなぎ直すのを待つ。"""
        if self.holds(connection):
            self._connection = None
            self._lost_at = self._now()

    def forget(self, client_id: str) -> bool:
        """登録を解除した端末のために、待たずに空ける。操縦している接続があったかを返す。"""
        if self._client_id != client_id:
            return False
        controlling = self._connection is not None
        self._client_id = self._connection = None
        return controlling

    def holder(self, client_id: str, connection: object) -> Holder:
        """client_id の端末の connection から見た、操縦権の持ち主。"""
        self._expire()
        if self._client_id is None:
            return "none"
        if self.holds(connection):
            return "self"
        if self._connection is None and self._client_id == client_id:
            # つなぎ直した端末は待たずに取り直せる。「ほかの端末が操縦中」と見せない
            return "none"
        return "other"

    def _expire(self) -> None:
        waited_ms = (self._now() - self._lost_at) * 1000
        if self._connection is None and waited_ms >= Limits.RELEASE_AFTER_DISCONNECT_MS:
            self._client_id = None
