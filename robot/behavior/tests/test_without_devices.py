"""カメラ、目、音のどれもない本体で、behavior を実機の設定のまま動かす。"""

import asyncio
import tempfile
import time
from pathlib import Path

from robot_base_behavior.__main__ import run
from robot_base_behavior.settings import load
from robot_base_behavior.store import RobotStore
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient, IpcPeer, IpcServer

ROOT = Path(__file__).parents[3]
TELEMETRY: Message = {
    "type": "telemetry",
    "safety": "OK",
    "reasons": [],
    "allow": {"forward": True, "backward": True, "rotate": True, "limit_mps": 0.3},
    "speed_mps": 0.0,
    "yaw_deg": 0.0,
    "pan_deg": None,
    "tilt_deg": None,
    "battery_v": 7.8,
    "temp_c": None,
    "humid_pct": None,
}


async def test_driving_works_without_camera_eyes_and_sound() -> None:
    received: list[Message] = []
    answers: list[Message] = []

    async def receive(peer: IpcPeer, message: Message) -> None:
        received.append(message)
        peer.send(TELEMETRY)

    with tempfile.TemporaryDirectory(prefix="rb", dir="/tmp") as name:
        folder = Path(name)
        settings = load(
            {
                "ROBOT_BASE_HAL": "rpi",
                "ROBOT_BASE_CONFIG": str(ROOT / "robot/deploy/robot.toml"),
                "ROBOT_BASE_RUNTIME_DIR": name,
                "ROBOT_BASE_DATA_DIR": name,
                "ROBOT_BASE_CAMERA_FILE": str(folder / "camera.json"),
            }
        )
        assert settings.sim_dir is None
        store = RobotStore(folder / "robot.db")
        motiond = IpcServer(folder / "motion.sock", receive)
        client = IpcClient(folder / "control.sock", answers.append)
        tasks = [
            asyncio.create_task(motiond.run()),
            asyncio.create_task(run(settings, store)),
            asyncio.create_task(client.run()),
        ]
        await asyncio.sleep(2)
        now = time.monotonic_ns()
        common = {"client_id": "dev", "recv_mono_ns": now}
        client.send({"type": "mode.start", "request_id": "r1", "mode": "MANUAL", **common})
        drive = {"type": "drive", "linear_mps": 0.2, "angular_rps": 0.1, "ttl_ms": 300}
        client.send({**drive, "seq": 1, **common})
        client.send({"type": "head", "seq": 1, "pan_deg": 10.0, "tilt_deg": 0.0, **common})
        await asyncio.sleep(0.5)
        results = [answer for answer in answers if answer["type"] == "result"]
        assert [(result["request_id"], result["code"]) for result in results] == [("r1", None)]
        velocity = next(message for message in received if message["type"] == "velocity")
        assert (velocity["linear_mps"], velocity["angular_rps"]) == (0.2, 0.1)
        assert velocity["expires_mono_ns"] == now + 300_000_000
        assert any(message["type"] == "head" for message in received)
        for task in tasks:
            assert not task.done()
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        store.close()
