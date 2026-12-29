"""robot-api からの要求の受付と、5 Hz の状態通知。"""

import asyncio
import logging
from collections.abc import Callable
from pathlib import Path

from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer
from robot_base_common.messages import STATE_INTERVAL_S, ErrorCode

from .mode import ModeManager
from .motion_client import MotionClient

logger = logging.getLogger(__name__)


class ControlServer:
    def __init__(self, path: Path, modes: ModeManager, motion: MotionClient) -> None:
        self._modes = modes
        self._motion = motion
        self._ipc = IpcServer(path, self._receive)

    async def run(self, on_ready: Callable[[], None]) -> None:
        async with asyncio.TaskGroup() as group:
            group.create_task(self._ipc.run(on_ready))
            group.create_task(self._publish())

    def state(self) -> Message:
        telemetry = self._motion.telemetry
        return {
            "type": "state",
            "mode": self._modes.mode,
            "speed_mps": telemetry.speed_mps if telemetry else None,
            "pan_deg": telemetry.pan_deg if telemetry else None,
            "tilt_deg": telemetry.tilt_deg if telemetry else None,
            "battery_v": telemetry.battery_v if telemetry else None,
            "patrol": None,
        }

    async def _publish(self) -> None:
        while True:
            self._ipc.broadcast(self.state())
            await asyncio.sleep(STATE_INTERVAL_S)

    async def _receive(self, peer: IpcPeer, message: Message) -> None:
        kind = message.get("type")
        request_id = message.get("request_id")
        client_id = message.get("client_id")
        if not isinstance(request_id, str) or not isinstance(client_id, str):
            # 応答のあて先がない。走行の指令は、P1 では受け取っても使わない
            logger.warning("control.ignored", extra={"type": str(kind)})
            return
        code: ErrorCode | None = "INVALID_REQUEST"
        if kind in ("mode.start", "mode.stop"):
            code = self._modes.request(kind)
        logger.info(
            "control.request", extra={"type": str(kind), "request_id": request_id, "code": code}
        )
        peer.send(
            {
                "type": "result",
                "client_id": client_id,
                "request_id": request_id,
                "ok": code is None,
                "code": code,
            }
        )
