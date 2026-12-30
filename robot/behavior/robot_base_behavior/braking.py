"""自走の終わりに、速度0を送って止まるのを待つ。"""

import asyncio
import time
from typing import Protocol

from robot_base_common.constants import Drive
from robot_base_common.messages import Source, Telemetry

PERIOD_S = Drive.MIN_INTERVAL_MS / 1000
# 旋回では speed_mps が 0 のままなので、向きの変化でも止まったことを確かめる
STILL_YAW_DEG = 0.5


class DrivingMotion(Protocol):
    @property
    def telemetry(self) -> Telemetry | None: ...

    def send_velocity(
        self,
        linear_mps: float,
        angular_rps: float,
        expires_mono_ns: int,
        source: Source = "MANUAL",
    ) -> None: ...

    def send_head(self, pan_deg: float, tilt_deg: float) -> None: ...


def is_still(previous: Telemetry, latest: Telemetry) -> bool:
    if latest.speed_mps is None or latest.yaw_deg is None or previous.yaw_deg is None:
        return False
    turned_deg = abs((latest.yaw_deg - previous.yaw_deg + 180) % 360 - 180)
    return abs(latest.speed_mps) < Drive.STOP_SPEED_MPS and turned_deg < STILL_YAW_DEG


async def brake(motion: DrivingMotion, source: Source) -> None:
    """最長1秒待つ。止まったと確かめられなくても戻る。"""
    previous: Telemetry | None = None
    deadline = time.monotonic() + Drive.STOP_WAIT_MS / 1000
    while time.monotonic() < deadline:
        expires_mono_ns = time.monotonic_ns() + Drive.TTL_MAX_MS * 1_000_000
        motion.send_velocity(0.0, 0.0, expires_mono_ns, source)
        await asyncio.sleep(PERIOD_S)
        telemetry = motion.telemetry
        if telemetry is not None and telemetry is not previous:
            if previous is not None and is_still(previous, telemetry):
                return
            previous = telemetry
