"""robot-api からの要求の受付と、5 Hz の状態通知。"""

import asyncio
import logging
from collections.abc import Callable
from pathlib import Path

from pydantic import ValidationError
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer
from robot_base_common.messages import (
    STATE_INTERVAL_S,
    ControlDrive,
    ControlHead,
    ControlStart,
    ErrorCode,
    describe,
    parse_control,
)

from .mode import ModeManager
from .motion_client import MotionClient

logger = logging.getLogger(__name__)


class ControlServer:
    def __init__(self, path: Path, modes: ModeManager, motion: MotionClient) -> None:
        self._modes = modes
        self._motion = motion
        self._ipc = IpcServer(path, self._receive, self._disconnected)
        self._tasks: asyncio.TaskGroup | None = None

    async def run(self, on_ready: Callable[[], None]) -> None:
        async with asyncio.TaskGroup() as group:
            self._tasks = group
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
        try:
            request = parse_control(message)
        except ValidationError as error:
            logger.warning("control.invalid", extra={"detail": describe(error)})
            self._answer(peer, message, "INVALID_REQUEST")
            return
        if isinstance(request, ControlDrive):
            expires_mono_ns = request.recv_mono_ns + request.ttl_ms * 1_000_000
            self._modes.drive(request.linear_mps, request.angular_rps, expires_mono_ns)
            return
        if isinstance(request, ControlHead):
            self._modes.head(request.pan_deg, request.tilt_deg)
            return
        if isinstance(request, ControlStart):
            code = await self._modes.start(request.mode)
        else:
            code = await self._modes.stop()
        logger.info(
            "control.request",
            extra={"type": request.type, "request_id": request.request_id, "code": code},
        )
        self._answer(peer, message, code)

    @staticmethod
    def _answer(peer: IpcPeer, message: Message, code: ErrorCode | None) -> None:
        request_id = message.get("request_id")
        client_id = message.get("client_id")
        if not isinstance(request_id, str) or not isinstance(client_id, str):
            return  # 応答のあて先がない
        ids = {"client_id": client_id, "request_id": request_id}
        peer.send({"type": "result", **ids, "ok": code is None, "code": code})

    def _disconnected(self) -> None:
        assert self._tasks is not None  # noqa: S101
        self._tasks.create_task(self._modes.controller_lost())
