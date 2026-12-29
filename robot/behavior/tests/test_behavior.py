import asyncio
import tempfile
from collections.abc import AsyncIterator
from pathlib import Path

import pytest
from robot_base_behavior.control_server import ControlServer
from robot_base_behavior.mode import ModeManager
from robot_base_behavior.motion_client import MotionClient
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient, IpcPeer, IpcServer

TELEMETRY: Message = {
    "type": "telemetry",
    "safety": "SAFE_STOP",
    "reasons": ["RESTARTED"],
    "allow": {"forward": False, "backward": False, "rotate": False, "limit_mps": 0.0},
    "speed_mps": None,
    "pan_deg": None,
    "tilt_deg": None,
    "battery_v": 7.8,
}


@pytest.fixture
async def directory() -> AsyncIterator[Path]:
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        yield Path(path)


async def cancel(*tasks: asyncio.Task[None]) -> None:
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)


def test_boot_becomes_idle_only_once() -> None:
    modes = ModeManager()
    seen = [modes.mode]
    modes.finish_self_check()
    seen.append(modes.mode)
    assert seen == ["BOOT", "IDLE"]
    with pytest.raises(RuntimeError):
        modes.finish_self_check()


async def test_sends_beats_and_boot_ack_only_for_the_first_connection(directory: Path) -> None:
    received: list[Message] = []

    async def on_message(peer: IpcPeer, message: Message) -> None:
        received.append(message)
        peer.send(TELEMETRY)

    path = directory / "motion.sock"
    client = MotionClient(path, lambda: "IDLE")
    task = asyncio.create_task(client.run())
    server = asyncio.create_task(IpcServer(path, on_message).run())
    await asyncio.sleep(0.75)
    assert received[0] == {"type": "boot_ack"}
    beats = [message for message in received if message["type"] == "beat"]
    assert beats[0] == {"type": "beat", "mode": "IDLE"}
    assert 3 <= len(beats) <= 8
    assert client.telemetry is not None and client.telemetry.battery_v == 7.8

    await cancel(server)
    await asyncio.sleep(0.05)
    assert client.telemetry is None
    received.clear()
    server = asyncio.create_task(IpcServer(path, on_message).run())
    await asyncio.sleep(0.6)
    assert received
    assert {"type": "boot_ack"} not in received
    await cancel(server, task)


async def test_publishes_state_and_refuses_mode_start(directory: Path) -> None:
    received: list[Message] = []
    modes = ModeManager()
    motion = MotionClient(directory / "motion.sock", lambda: modes.mode)
    server = ControlServer(directory / "control.sock", modes, motion)
    client = IpcClient(directory / "control.sock", received.append)
    tasks = [
        asyncio.create_task(server.run(modes.finish_self_check)),
        asyncio.create_task(client.run()),
    ]
    await asyncio.sleep(0.5)
    client.send(
        {
            "type": "mode.start",
            "request_id": "r1",
            "client_id": "dev",
            "mode": "MANUAL",
            "recv_mono_ns": 1,
        }
    )
    client.send({"type": "drive", "seq": 1})
    await asyncio.sleep(0.5)
    results = [message for message in received if message["type"] == "result"]
    states = [message for message in received if message["type"] == "state"]
    assert results == [
        {
            "type": "result",
            "client_id": "dev",
            "request_id": "r1",
            "ok": False,
            "code": "INVALID_STATE",
        }
    ]
    assert 2 <= len(states) <= 6
    assert states[-1]["mode"] == "IDLE"
    assert states[-1]["battery_v"] is None
    await cancel(*tasks)
