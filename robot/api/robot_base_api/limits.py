"""受信の頻度と連番の確認。"""

from collections import deque

from robot_base_common.constants import Protocol


class RateLimiter:
    """直近1秒の件数で数える。"""

    def __init__(self, max_per_s: int = Protocol.WS_MOTION_MAX_PER_S) -> None:
        self._max = max_per_s
        self._accepted: deque[float] = deque()

    def allow(self, now: float) -> bool:
        while self._accepted and now - self._accepted[0] >= 1.0:
            self._accepted.popleft()
        if len(self._accepted) >= self._max:
            return False
        self._accepted.append(now)
        return True


class SequenceGate:
    """drive と head を別々に数え、前回以下の値を捨てる。"""

    def __init__(self) -> None:
        self._last: dict[str, int] = {}

    def accept(self, kind: str, seq: int) -> bool:
        if seq <= self._last.get(kind, 0):
            return False
        self._last[kind] = seq
        return True
