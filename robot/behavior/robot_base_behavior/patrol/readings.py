"""計測値の平均。時刻は外から渡す。"""

from collections import deque
from collections.abc import Iterable

from robot_base_common.constants import Battery, Safety
from robot_base_common.messages import Telemetry

CLIMATE_AVERAGE_NS = 3_000_000_000
STALE_NS = Safety.ENV_STALE_MS * 1_000_000
BATTERY_NS = Battery.AVERAGE_MS * 1_000_000


def _mean(values: Iterable[float]) -> float | None:
    found = list(values)
    return sum(found) / len(found) if found else None


class _Window:
    def __init__(self, keep_ns: int) -> None:
        self._keep_ns = keep_ns
        self._values: deque[tuple[int, float]] = deque()

    def add(self, now_ns: int, value: float | None) -> None:
        if value is not None:
            self._values.append((now_ns, value))
        while self._values and now_ns - self._values[0][0] > self._keep_ns:
            self._values.popleft()

    def mean(self, now_ns: int, span_ns: int) -> float | None:
        return _mean(value for at_ns, value in self._values if now_ns - at_ns <= span_ns)

    def last(self, now_ns: int) -> float | None:
        if not self._values or now_ns - self._values[-1][0] > self._keep_ns:
            return None
        return self._values[-1][1]


class Readings:
    def __init__(self) -> None:
        self._battery = _Window(BATTERY_NS)
        self._temp = _Window(STALE_NS)
        self._humid = _Window(STALE_NS)

    def add(self, now_ns: int, telemetry: Telemetry) -> None:
        self._battery.add(now_ns, telemetry.battery_v)
        self._temp.add(now_ns, telemetry.temp_c)
        self._humid.add(now_ns, telemetry.humid_pct)

    def battery_v(self, now_ns: int) -> float | None:
        """1秒平均。分からなければ None。"""
        return self._battery.mean(now_ns, BATTERY_NS)

    def climate(self, now_ns: int) -> tuple[float | None, float | None]:
        """直近3秒の平均。3秒の間になければ、5秒より新しい最後の値。それもなければ None。"""
        values = []
        for window in (self._temp, self._humid):
            mean = window.mean(now_ns, CLIMATE_AVERAGE_NS)
            values.append(window.last(now_ns) if mean is None else mean)
        return values[0], values[1]


def is_low(battery_v: float | None) -> bool:
    """分からない電圧を、足りているとみなさない。"""
    return battery_v is None or battery_v < Battery.LOW_V
