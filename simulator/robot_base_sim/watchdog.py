"""監視回路（74HC123）の代わり。心拍の立ち上がりが途絶えたら、駆動を切る。"""

from robot_base_common.constants import Safety


class HeartbeatWatchdog:
    def __init__(self, timeout_ms: int = Safety.HARDWARE_WATCHDOG_NOMINAL_MS) -> None:
        self._timeout_s = timeout_ms / 1000
        self._level = False
        self._rose_at: float | None = None
        self.rising_edges = 0

    def sample(self, level: bool, now: float) -> None:
        # 高いまま固まった心拍では延長しないように、立ち上がりだけを見る
        if level and not self._level:
            self._rose_at = now
            self.rising_edges += 1
        self._level = level

    def disconnect(self) -> None:
        """心拍の線が外れた状態。プルダウンで Low になる。"""
        self._level = False

    def drive_enabled(self, now: float) -> bool:
        return self._rose_at is not None and now - self._rose_at < self._timeout_s
