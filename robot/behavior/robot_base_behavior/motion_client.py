"""motiond への指令と心拍、計測値の受け取り。"""

import asyncio
import logging
import time
from collections.abc import Callable
from pathlib import Path

from pydantic import ValidationError
from robot_base_common.constants import ControlLoop, Head, Ipc
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient
from robot_base_common.messages import ModeName, Source, Telemetry, describe

from .vision import HeadHistory

logger = logging.getLogger(__name__)

BEATS_PER_REPORT = 100


class MotionClient:
    def __init__(self, path: Path) -> None:
        self._telemetry: Telemetry | None = None
        self._received_at = 0.0
        self._on_change: Callable[[], None] = lambda: None
        self.heads = HeadHistory()
        self._ipc = IpcClient(path, self._receive, on_disconnect=self._disconnected)

    @property
    def telemetry(self) -> Telemetry | None:
        """古い値を今の値として見せない。"""
        if time.monotonic() - self._received_at > Ipc.PEER_TIMEOUT_MS / 1000:
            return None
        return self._telemetry

    async def run(self, mode: Callable[[], ModeName], on_change: Callable[[], None]) -> None:
        """on_change は、計測値を受け取ったときと、受け取れなくなったときに呼ぶ。"""
        self._on_change = on_change
        async with asyncio.TaskGroup() as group:
            group.create_task(self._ipc.run())
            group.create_task(self._beat(mode))

    def send_beat(self, mode: ModeName) -> None:
        self._ipc.send({"type": "beat", "mode": mode})

    def send_velocity(
        self,
        linear_mps: float,
        angular_rps: float,
        expires_mono_ns: int,
        source: Source = "MANUAL",
    ) -> None:
        self._ipc.send(
            {
                "type": "velocity",
                "source": source,
                "linear_mps": linear_mps,
                "angular_rps": angular_rps,
                "expires_mono_ns": expires_mono_ns,
            }
        )

    def send_head(self, pan_deg: float, tilt_deg: float) -> None:
        self._ipc.send(
            {"type": "head", "pan_deg": pan_deg, "tilt_deg": tilt_deg, "max_dps": Head.MAX_DPS}
        )

    async def _beat(self, mode: Callable[[], ModeName]) -> None:
        # 本体のループが固まったら心拍も止まるように、スレッドを分けない
        sent_ns = time.monotonic_ns()
        longest_ns = count = 0
        while True:
            # 計測値が途絶えただけのときも気づけるように、ここでも調べる
            self._on_change()
            self.send_beat(mode())
            now_ns = time.monotonic_ns()
            longest_ns = max(longest_ns, now_ns - sent_ns)
            sent_ns = now_ns
            count += 1
            if count == BEATS_PER_REPORT:
                # 重い処理が心拍を遅らせていないかを、後から確かめられるようにする
                logger.info(
                    "motion.beat_timing",
                    extra={"at_mono_ns": now_ns, "max_interval_ms": longest_ns / 1e6},
                )
                longest_ns = count = 0
            await asyncio.sleep(ControlLoop.BEHAVIOR_BEAT_INTERVAL_MS / 1000)

    def _disconnected(self) -> None:
        self._telemetry = None
        self._on_change()

    def _receive(self, message: Message) -> None:
        try:
            self._telemetry = Telemetry.model_validate(message)
        except ValidationError as error:
            logger.warning("motion.invalid", extra={"detail": describe(error)})
            return
        self._received_at = time.monotonic()
        self.heads.add(time.monotonic_ns(), self._telemetry.pan_deg, self._telemetry.tilt_deg)
        self._on_change()
