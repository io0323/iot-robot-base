"""心拍の間隔の記録。重い処理が心拍を遅らせていないかを、後から確かめられるようにする。"""

import logging
import time

BEATS_PER_REPORT = 100


class BeatTiming:
    def __init__(self, logger: logging.Logger, event: str) -> None:
        self._logger = logger
        self._event = event
        self._sent_ns = time.monotonic_ns()
        self._longest_ns = 0
        self._count = 0

    def sent(self) -> None:
        now_ns = time.monotonic_ns()
        self._longest_ns = max(self._longest_ns, now_ns - self._sent_ns)
        self._sent_ns = now_ns
        self._count += 1
        if self._count == BEATS_PER_REPORT:
            interval_ms = self._longest_ns / 1e6
            self._logger.info(
                self._event, extra={"at_mono_ns": now_ns, "max_interval_ms": interval_ms}
            )
            self._longest_ns = self._count = 0
