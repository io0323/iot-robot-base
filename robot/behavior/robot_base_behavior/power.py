"""電池が空に近いとき、記録を守って本体の電源を切る。"""

import asyncio
import logging
import time
from collections.abc import Callable
from pathlib import Path

from robot_base_common.constants import Battery

logger = logging.getLogger(__name__)

# 1秒平均が下回り続けた時間。誤った1回の値や、動き出しの電圧の落ち込みでは切らない
HOLD_NS = 5_000_000_000
# 5 V の降圧が動けない電圧。これより低い値は、モーターの系統に電池がないか、計測の誤り
IMPOSSIBLE_V = 5.0
CHECK_S = 0.5
# 巡回の記録が閉じるのを待つ上限
FINISH_S = 10.0
# 知らせがアプリに届くのを待つ。切り始めると、robot-api もすぐに止まる
NOTICE_S = 1.0


class LowBattery:
    """切るべきかの判定。時刻は外から渡す。"""

    def __init__(self) -> None:
        self._since_ns: int | None = None

    def update(self, now_ns: int, battery_v: float | None) -> bool:
        if battery_v is None or not IMPOSSIBLE_V <= battery_v < Battery.SHUTDOWN_V:
            self._since_ns = None
            return False
        if self._since_ns is None:
            self._since_ns = now_ns
        return now_ns - self._since_ns >= HOLD_NS


def request_poweroff(folder: Path) -> None:
    """電源を切る権限は持たない。root のサービスが、この印を見つけて切る。"""
    try:
        (folder / "poweroff").touch()
    except OSError as error:
        logger.critical("power.not_requested", extra={"detail": repr(error)})


def simulated_poweroff() -> None:
    logger.critical("power.simulated")


async def watch(
    battery_v: Callable[[int], float | None],
    busy: Callable[[], bool],
    notify: Callable[[], None],
    poweroff: Callable[[], None],
) -> None:
    low = LowBattery()
    while True:
        now_ns = time.monotonic_ns()
        voltage = battery_v(now_ns)
        if low.update(now_ns, voltage):
            break
        await asyncio.sleep(CHECK_S)
    logger.critical("power.battery_empty", extra={"battery_v": voltage})
    # 走行は、もっと高い電圧で motiond が止めている
    deadline = time.monotonic() + FINISH_S
    while time.monotonic() < deadline:
        if not busy():
            break
        await asyncio.sleep(CHECK_S)
    try:
        notify()
        await asyncio.sleep(NOTICE_S)
    except Exception as error:  # noqa: BLE001  知らせの失敗で、電池を空にしない
        logger.error("power.not_notified", extra={"detail": repr(error)})
    poweroff()
