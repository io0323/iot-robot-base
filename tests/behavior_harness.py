"""control.sock につないだ behavior。車体、カメラ、目と音は、すぐに応える代わりの部品にする。"""

import asyncio
import contextlib
import time
from collections.abc import Callable, Collection, Iterator
from pathlib import Path
from typing import Any

import numpy as np
from robot_base_behavior.action.definition import EyePattern, SoundClip
from robot_base_behavior.action.service import ActionService
from robot_base_behavior.camera import CameraError, Frame
from robot_base_behavior.control_server import ControlServer
from robot_base_behavior.mode import ModeManager
from robot_base_behavior.patrol.job import Parts
from robot_base_behavior.patrol.readings import Readings
from robot_base_behavior.patrol.records import Recorder as Records
from robot_base_behavior.patrol.service import PatrolService
from robot_base_behavior.settings import DriveLimits
from robot_base_behavior.store import RobotStore
from robot_base_behavior.vision import Bearing, Sighting
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient
from robot_base_common.messages import ModeName, Source, Telemetry

LIMITS = DriveLimits(0.3, 0.15, 1.0)
FREE = {"forward": True, "backward": True, "rotate": True, "limit_mps": 0.3}


class Body:
    """motiond の代わり。最後の指令のとおりに、すぐ動く。"""

    def __init__(self, pan_deg: float | None = 0.0, tilt_deg: float | None = 0.0) -> None:
        self.head: tuple[float | None, float | None] = (pan_deg, tilt_deg)
        self.safety = "OK"
        self.allow: dict[str, Any] = dict(FREE)
        self.lost = False
        # None でなければ、指令に関係なくこの速さで動き続ける
        self.coasting_mps: float | None = None
        self.battery_v: float | None = 7.8
        self.temp_c: float | None = 24.0
        self.yaw_deg = 0.0
        self.beats: list[str] = []
        self.heads: list[tuple[float, float, float]] = []
        self.velocities: list[tuple[float, float, float]] = []
        self.sources: set[str] = set()

    @property
    def telemetry(self) -> Telemetry | None:
        if self.lost:
            return None
        speed, turn = self.velocities[-1][1:] if self.velocities else (0.0, 0.0)
        self.yaw_deg += turn
        return Telemetry.model_validate(
            {
                "type": "telemetry",
                "safety": self.safety,
                "reasons": [],
                "allow": self.allow,
                "speed_mps": speed if self.coasting_mps is None else self.coasting_mps,
                "yaw_deg": self.yaw_deg,
                "pan_deg": self.head[0],
                "tilt_deg": self.head[1],
                "battery_v": self.battery_v,
                "temp_c": self.temp_c,
                "humid_pct": 45.0,
            }
        )

    def send_beat(self, mode: ModeName) -> None:
        self.beats.append(mode)

    def send_velocity(
        self,
        linear_mps: float,
        angular_rps: float,
        expires_mono_ns: int,
        source: Source = "MANUAL",
    ) -> None:
        assert 0 < expires_mono_ns - time.monotonic_ns() <= 300_000_000
        self.sources.add(source)
        self.velocities.append((time.monotonic(), linear_mps, angular_rps))

    def send_head(self, pan_deg: float, tilt_deg: float) -> None:
        self.head = (pan_deg, tilt_deg)
        self.heads.append((time.monotonic(), pan_deg, tilt_deg))


class Recorder:
    def __init__(self) -> None:
        self.calls: list[tuple[float, str]] = []

    @property
    def names(self) -> list[str]:
        return [name for _, name in self.calls]

    def show_eyes(self, pattern: EyePattern) -> None:
        self.calls.append((time.monotonic(), pattern))

    def play_sound(self, clip: SoundClip) -> None:
        self.calls.append((time.monotonic(), clip))

    def stop_sound(self) -> None:
        self.calls.append((time.monotonic(), "silence"))


class FakeCamera:
    def __init__(self) -> None:
        self.broken = False

    def capture(self, color: bool = False) -> Frame:
        if self.broken:
            raise CameraError("broken")
        return Frame(time.monotonic_ns(), np.zeros((48, 64, 3) if color else (48, 64), np.uint8))

    def video(self) -> Frame:
        if self.broken:
            raise CameraError("broken")
        return Frame(time.monotonic_ns(), np.zeros((480, 640, 3), np.uint8))


class FakeVision:
    """隠していないマーカーが、いつも正面 50 cm に見える。"""

    def __init__(self) -> None:
        self.hidden: set[int] = set()
        self.watching_now = False

    @contextlib.contextmanager
    def watching(
        self, wanted: Collection[int], on_sighting: Callable[[Sighting], None]
    ) -> Iterator[None]:
        async def look() -> None:
            while True:
                seen = dict.fromkeys(set(wanted) - self.hidden, Bearing(0.0, 0.5))
                on_sighting(Sighting(time.monotonic_ns(), seen))
                await asyncio.sleep(0.02)

        task = asyncio.create_task(look())
        self.watching_now = True
        try:
            yield
        finally:
            self.watching_now = False
            task.cancel()


class Service:
    """control.sock につないだ robot-api の代わり。"""

    def __init__(self, directory: Path, body: Body) -> None:
        self.directory = directory
        self.body = body
        self.media = Recorder()
        self.store = RobotStore(directory / "robot.db")
        self.modes = ModeManager(body)
        self.actions = ActionService(self.store, body, self.media, LIMITS)
        self.camera = FakeCamera()
        self.vision = FakeVision()
        self.records = Records(self.store, directory / "photos", lambda: True, lambda _path: 1.0)
        parts = Parts(
            motion=body,
            camera=self.camera,
            readings=Readings(),
            recorder=self.records,
            limits=LIMITS,
            warning=self.actions.warning,
        )
        self.patrol = PatrolService(self.store, parts, self.vision)  # type: ignore[arg-type]
        self.server = ControlServer(
            directory / "control.sock",
            self.modes,
            body,  # type: ignore[arg-type]
            self.store,
            self.actions,
            self.patrol,
        )
        self.received: list[Message] = []
        self.client = IpcClient(directory / "control.sock", self.received.append)
        self.tasks: list[asyncio.Task[None]] = []
        self._count = 0

    async def start(self) -> None:
        await self.records.recover()
        self.tasks = [
            asyncio.create_task(self.server.run(self.modes.finish_self_check)),
            asyncio.create_task(self.client.run()),
            asyncio.create_task(self._watch()),
        ]
        while not self.client.connected:
            await asyncio.sleep(0.01)

    async def _watch(self) -> None:
        while True:
            self.patrol.observe()
            self.modes.check_safety()
            await asyncio.sleep(0.05)

    async def stop(self) -> None:
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        self.store.close()

    def send(self, kind: str, **fields: Any) -> None:
        common = {"client_id": "dev", "recv_mono_ns": time.monotonic_ns()}
        self.client.send({"type": kind, **common, **fields})

    async def ask(self, kind: str, **fields: Any) -> Message:
        self._count += 1
        request_id = str(self._count)
        self.send(kind, request_id=request_id, **fields)
        async with asyncio.timeout(3):
            while True:
                for message in self.received:
                    if message["type"] == "result" and message["request_id"] == request_id:
                        return message
                await asyncio.sleep(0.005)

    async def play(self, action_id: str) -> str | None:
        reply = await self.ask("mode.start", mode="ACTION", action_id=action_id)
        code: str | None = reply["code"]
        return code

    async def finished(self, count: int = 1) -> list[Message]:
        async with asyncio.timeout(6):
            while len(self.events) < count:
                await asyncio.sleep(0.01)
        return self.events

    async def saved_events(self) -> list[tuple[str, str | None, str | None]]:
        """終わりの記録は IDLE に戻った後に別のスレッドで書くので、書かれるまで待つ。"""
        query = "SELECT kind, code, detail FROM events"
        async with asyncio.timeout(2):
            while not (rows := self.store.db.execute(query).fetchall()):
                await asyncio.sleep(0.01)
        return rows

    @property
    def events(self) -> list[Message]:
        return [message for message in self.received if message["type"] == "event"]

    def mode(self) -> str:
        return self.modes.mode
