"""仮想の部屋を実時間で進め、motiond の SimHal とソケットでやり取りする。"""

import asyncio
import logging
import time
from pathlib import Path
from typing import Any

from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer

from .watchdog import HeartbeatWatchdog
from .world import STEP_S, World

logger = logging.getLogger(__name__)

BATTERY_V = 7.8
TEMP_C = 24.0
HUMID_PCT = 45.0
# 開発機のスリープなどで大きく遅れたとき、まとめて計算して応答を止めない
MAX_CATCH_UP_S = 0.5


class Simulation:
    def __init__(self) -> None:
        self.world = World()
        self.watchdog = HeartbeatWatchdog()
        self._left = 0.0
        self._right = 0.0
        self._max_output = 0.0
        self._last_command_at: float | None = None

    async def run(self, socket: Path) -> None:
        server = IpcServer(socket, self._receive)
        async with asyncio.TaskGroup() as group:
            group.create_task(server.run())
            group.create_task(self._advance())

    def apply(self, command: Message, now: float) -> None:
        self._left = 0.0 if command["brake"] else float(command["left"])
        self._right = 0.0 if command["brake"] else float(command["right"])
        self._max_output = max(
            self._max_output, abs(float(command["left"])), abs(float(command["right"]))
        )
        self.watchdog.sample(bool(command["heartbeat"]), now)
        self._last_command_at = now

    def step(self, now: float) -> None:
        self.world.step(self._left, self._right, self.watchdog.drive_enabled(now))

    def sensors(self) -> Message:
        left, right = self.world.encoder_edges()
        return {
            "encoder_left": left,
            "encoder_right": right,
            "cliff": dict.fromkeys(("front_left", "front_right", "rear_left", "rear_right"), False),
            "drive_power": True,
            "ranges_m": self.world.ranges(),
            "yaw_deg": 0.0,
            "battery_v": BATTERY_V,
            "temp_c": TEMP_C,
            "humid_pct": HUMID_PCT,
        }

    def state(self) -> dict[str, Any]:
        now = time.monotonic()
        last = self._last_command_at
        return {
            "x_m": self.world.x_m,
            "y_m": self.world.y_m,
            "heading_rad": self.world.heading_rad,
            "left_mps": self.world.left_mps,
            "right_mps": self.world.right_mps,
            "travel_m": abs(self.world.left_travel_m) + abs(self.world.right_travel_m),
            "ranges_m": self.world.ranges(),
            "drive_enabled": self.watchdog.drive_enabled(now),
            "heartbeat_rising_edges": self.watchdog.rising_edges,
            "max_abs_output": self._max_output,
            "motiond_connected": last is not None and now - last < 0.2,
        }

    async def _advance(self) -> None:
        simulated = time.monotonic()
        while True:
            now = time.monotonic()
            simulated = max(simulated, now - MAX_CATCH_UP_S)
            while simulated + STEP_S <= now:
                simulated += STEP_S
                self.step(simulated)
            await asyncio.sleep(STEP_S)

    async def _receive(self, peer: IpcPeer, message: Message) -> None:
        try:
            self.apply(message, time.monotonic())
        except (KeyError, TypeError, ValueError) as error:
            logger.warning("world.invalid_command", extra={"detail": repr(error)})
            return
        peer.send(self.sensors())
