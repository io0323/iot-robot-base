import asyncio
import tempfile
import time
from collections.abc import AsyncIterator
from pathlib import Path

import pytest
from robot_base_behavior.action.service import ActionService
from robot_base_behavior.camera import MissingCamera
from robot_base_behavior.control_server import ControlServer
from robot_base_behavior.media import LogMedia
from robot_base_behavior.mode import ModeManager
from robot_base_behavior.motion_client import MotionClient
from robot_base_behavior.patrol.job import Parts
from robot_base_behavior.patrol.readings import Readings
from robot_base_behavior.patrol.records import Recorder
from robot_base_behavior.patrol.service import PatrolService
from robot_base_behavior.settings import DriveLimits
from robot_base_behavior.store import RobotStore
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient, IpcPeer, IpcServer
from robot_base_common.messages import ModeName, Telemetry

TELEMETRY: Message = {
    "type": "telemetry",
    "safety": "SAFE_STOP",
    "reasons": ["RESTARTED"],
    "allow": {"forward": False, "backward": False, "rotate": False, "limit_mps": 0.0},
    "speed_mps": None,
    "yaw_deg": None,
    "pan_deg": None,
    "tilt_deg": None,
    "battery_v": 7.8,
    "temp_c": None,
    "humid_pct": None,
}
LIMITS = DriveLimits(0.3, 0.15, 1.0)


@pytest.fixture
async def directory() -> AsyncIterator[Path]:
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        yield Path(path)


async def cancel(*tasks: asyncio.Task[None]) -> None:
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)


class FakeMotion:
    """motiond の代わり。送った内容を覚える。"""

    def __init__(self, safety: str = "OK", speed_mps: float | None = 0.0) -> None:
        self.telemetry: Telemetry | None = None
        self.set(safety, speed_mps)
        self.beats: list[str] = []
        self.velocities: list[tuple[float, float, int]] = []
        self.heads: list[tuple[float, float]] = []

    def set(self, safety: str, speed_mps: float | None = 0.0) -> None:
        self.telemetry = Telemetry.model_validate(
            TELEMETRY | {"safety": safety, "speed_mps": speed_mps}
        )

    def send_beat(self, mode: ModeName) -> None:
        self.beats.append(mode)

    def send_velocity(self, linear_mps: float, angular_rps: float, expires_mono_ns: int) -> None:
        self.velocities.append((linear_mps, angular_rps, expires_mono_ns))

    def send_head(self, pan_deg: float, tilt_deg: float) -> None:
        self.heads.append((pan_deg, tilt_deg))


def idle(motion: FakeMotion) -> ModeManager:
    modes = ModeManager(motion)
    modes.finish_self_check()
    return modes


def mode_of(modes: ModeManager) -> str:
    """型検査に、前に確かめた値のままだと思わせない。"""
    return modes.mode


def later(milliseconds: int = 300) -> int:
    return time.monotonic_ns() + milliseconds * 1_000_000


def test_boot_becomes_idle_only_once() -> None:
    motion = FakeMotion()
    modes = ModeManager(motion)
    assert mode_of(modes) == "BOOT"
    modes.finish_self_check()
    assert mode_of(modes) == "IDLE"
    assert motion.beats == ["IDLE"]
    with pytest.raises(RuntimeError):
        modes.finish_self_check()


async def test_manual_starts_only_when_safe_and_idle() -> None:
    motion = FakeMotion("SAFE_STOP")
    modes = ModeManager(motion)
    assert await modes.start("MANUAL") == "INVALID_STATE"  # BOOT
    modes.finish_self_check()
    for safety in ("SAFE_STOP", "E_STOP"):
        motion.set(safety)
        assert await modes.start("MANUAL") == "SAFETY_NOT_OK"
    motion.telemetry = None
    assert await modes.start("MANUAL") == "SAFETY_NOT_OK"
    motion.set("OK")
    for mode in ("PATROL", "ACTION"):
        assert await modes.start(mode) == "INVALID_STATE"
    assert await modes.start("MANUAL") is None
    assert motion.beats == ["IDLE", "MANUAL"]  # 周期を待たない
    assert await modes.start("MANUAL") == "INVALID_STATE"


async def test_commands_are_passed_only_in_manual_and_before_they_expire() -> None:
    motion = FakeMotion()
    modes = idle(motion)
    modes.drive(0.3, 0.0, later())
    modes.head(10, 5)
    assert (motion.velocities, motion.heads) == ([], [])
    await modes.start("MANUAL")
    expires = later()
    modes.drive(0.3, -0.5, expires)
    modes.drive(0.2, 0.0, time.monotonic_ns() - 1)
    modes.head(10, 5)
    assert motion.velocities == [(0.3, -0.5, expires)]
    assert motion.heads == [(10, 5)]


async def test_stop_sends_zero_until_the_robot_is_still() -> None:
    motion = FakeMotion()
    modes = idle(motion)
    assert await modes.stop() == "INVALID_STATE"
    await modes.start("MANUAL")
    motion.set("OK", 0.3)
    task = asyncio.create_task(modes.stop())
    await asyncio.sleep(0.2)
    modes.drive(0.3, 0.0, later())  # 終える途中の指令は使わない
    assert mode_of(modes) == "MANUAL"
    motion.set("OK", -0.019)
    assert await task is None
    assert mode_of(modes) == "IDLE"
    assert len(motion.velocities) >= 3
    assert all(velocity[:2] == (0.0, 0.0) for velocity in motion.velocities)
    assert motion.beats[-1] == "IDLE"


@pytest.mark.parametrize("speed_mps", [0.3, None])
async def test_stop_waits_at_most_one_second(speed_mps: float | None) -> None:
    motion = FakeMotion()
    modes = idle(motion)
    await modes.start("MANUAL")
    motion.set("OK", speed_mps)
    started = time.monotonic()
    assert await modes.stop() is None
    assert 0.95 <= time.monotonic() - started < 1.3
    assert mode_of(modes) == "IDLE"


@pytest.mark.parametrize("safety", ["SAFE_STOP", "E_STOP", None])
async def test_leaves_manual_when_not_safe_and_does_not_return(safety: str | None) -> None:
    motion = FakeMotion()
    modes = idle(motion)
    await modes.start("MANUAL")
    modes.check_safety()
    assert mode_of(modes) == "MANUAL"
    if safety is None:
        motion.telemetry = None
    else:
        motion.set(safety)
    modes.check_safety()
    assert (mode_of(modes), motion.beats[-1]) == ("IDLE", "IDLE")
    motion.set("OK")
    modes.check_safety()
    modes.drive(0.3, 0.0, later())
    assert mode_of(modes) == "IDLE"
    assert motion.velocities == []


async def test_lost_controller_is_left_to_motiond() -> None:
    motion = FakeMotion()
    modes = idle(motion)
    await modes.controller_lost()
    assert mode_of(modes) == "IDLE"
    await modes.start("MANUAL")
    task = asyncio.create_task(modes.controller_lost())
    await asyncio.sleep(0.05)
    modes.drive(0.3, 0.0, later())
    # 速度0も送らない。motiond が COMM_LOST で止める
    assert (mode_of(modes), motion.velocities) == ("MANUAL", [])
    motion.set("SAFE_STOP")
    modes.check_safety()
    assert mode_of(modes) == "IDLE"
    # 確認して始め直した操縦を、前の切断の後始末で終わらせない
    motion.set("OK")
    assert await modes.start("MANUAL") is None
    await task
    assert mode_of(modes) == "MANUAL"


async def test_lost_controller_ends_manual_within_a_second() -> None:
    modes = idle(FakeMotion())
    await modes.start("MANUAL")
    await modes.controller_lost()
    assert mode_of(modes) == "IDLE"


async def test_sends_only_beats_after_connecting_and_reconnecting(directory: Path) -> None:
    received: list[Message] = []

    async def on_message(peer: IpcPeer, message: Message) -> None:
        received.append(message)
        peer.send(TELEMETRY)

    path = directory / "motion.sock"
    client = MotionClient(path)
    changes: list[bool] = []
    task = asyncio.create_task(
        client.run(lambda: "IDLE", lambda: changes.append(client.telemetry is not None))
    )
    server = asyncio.create_task(IpcServer(path, on_message).run())
    await asyncio.sleep(0.75)
    assert all(message == {"type": "beat", "mode": "IDLE"} for message in received)
    assert 3 <= len(received) <= 8
    assert client.telemetry is not None and client.telemetry.battery_v == 7.8
    assert changes[-1] is True

    await cancel(server)
    await asyncio.sleep(0.05)
    assert client.telemetry is None
    assert changes[-1] is False
    received.clear()
    server = asyncio.create_task(IpcServer(path, on_message).run())
    await asyncio.sleep(0.6)
    assert received
    assert all(message == {"type": "beat", "mode": "IDLE"} for message in received)
    await cancel(server, task)


async def test_control_requests_reach_motiond(directory: Path) -> None:
    received: list[Message] = []
    motion = FakeMotion()
    modes = ModeManager(motion)
    motion_client = MotionClient(directory / "motion.sock")
    store = RobotStore(directory / "robot.db")
    actions = ActionService(store, motion_client, LogMedia(), LIMITS)
    parts = Parts(
        motion=motion_client,
        camera=MissingCamera(),
        readings=Readings(),
        recorder=Recorder(store, directory / "photos", lambda: True),
        limits=LIMITS,
        warning=actions.warning,
    )
    patrol = PatrolService(store, parts, None)
    server = ControlServer(directory / "control.sock", modes, motion_client, store, actions, patrol)
    client = IpcClient(directory / "control.sock", received.append)
    tasks = [
        asyncio.create_task(server.run(modes.finish_self_check)),
        asyncio.create_task(client.run()),
    ]
    await asyncio.sleep(0.5)
    now = time.monotonic_ns()
    common = {"client_id": "dev", "recv_mono_ns": now}
    client.send({"type": "mode.start", "request_id": "r1", "mode": "MANUAL", **common})
    drive = {"type": "drive", "linear_mps": 0.2, "angular_rps": 0.1, "ttl_ms": 300, **common}
    client.send({**drive, "seq": 1})
    client.send({**drive, "seq": 2, "linear_mps": 0.51})
    client.send({"type": "head", "seq": 1, "pan_deg": 10.0, "tilt_deg": 0.0, **common})
    client.send({"type": "mode.start", "request_id": "r2", "mode": "ACTION", **common})
    await asyncio.sleep(0.3)
    assert motion.velocities == [(0.2, 0.1, now + 300_000_000)]
    assert motion.heads == [(10.0, 0.0)]
    client.send({"type": "mode.stop", "request_id": "r3", **common})
    await asyncio.sleep(0.3)
    results = {
        message["request_id"]: message["code"]
        for message in received
        if message["type"] == "result" and message["client_id"] == "dev"
    }
    assert results == {"r1": None, "r2": "INVALID_REQUEST", "r3": None}
    states = [message for message in received if message["type"] == "state"]
    assert {state["mode"] for state in states} == {"IDLE", "MANUAL"}
    assert states[-1]["battery_v"] is None

    # robot-api が落ちたら、操縦を終える
    assert await modes.start("MANUAL") is None
    await cancel(tasks[1])
    await asyncio.sleep(1.2)
    assert mode_of(modes) == "IDLE"
    await cancel(tasks[0])
    store.close()
