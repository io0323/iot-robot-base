"""motiond への心拍と、計測値の受け取り。"""

import asyncio
import logging
import time
from collections.abc import Callable
from pathlib import Path

from pydantic import ValidationError
from robot_base_common.constants import ControlLoop, Ipc
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient
from robot_base_common.messages import ModeName, Telemetry, describe

logger = logging.getLogger(__name__)


class MotionClient:
    def __init__(self, path: Path, mode: Callable[[], ModeName]) -> None:
        self._mode = mode
        self._boot_ack_sent = False
        self._telemetry: Telemetry | None = None
        self._received_at = 0.0
        self._ipc = IpcClient(path, self._receive, self._connected, self._disconnected)

    @property
    def telemetry(self) -> Telemetry | None:
        """古い値を今の値として見せない。"""
        if time.monotonic() - self._received_at > Ipc.PEER_TIMEOUT_MS / 1000:
            return None
        return self._telemetry

    async def run(self) -> None:
        async with asyncio.TaskGroup() as group:
            group.create_task(self._ipc.run())
            group.create_task(self._beat())

    async def _beat(self) -> None:
        # 本体のループが固まったら心拍も止まるように、スレッドを分けない
        while True:
            self._ipc.send({"type": "beat", "mode": self._mode()})
            await asyncio.sleep(ControlLoop.BEHAVIOR_BEAT_INTERVAL_MS / 1000)

    def _connected(self) -> None:
        # 再接続で送ると、motiond の再起動を人の確認なしに確認済みにしてしまう
        if not self._boot_ack_sent:
            self._boot_ack_sent = self._ipc.send({"type": "boot_ack"})

    def _disconnected(self) -> None:
        self._telemetry = None

    def _receive(self, message: Message) -> None:
        try:
            self._telemetry = Telemetry.model_validate(message)
        except ValidationError as error:
            logger.warning("motion.invalid", extra={"detail": describe(error)})
            return
        self._received_at = time.monotonic()
