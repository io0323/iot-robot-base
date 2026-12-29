"""偽の motiond と behavior をつないだ robot-api。"""

import asyncio
import contextlib
import json
import tempfile
from collections.abc import AsyncIterator, Iterable
from pathlib import Path
from typing import Any

import pytest
import uvicorn
from robot_base_api.app import create_app
from robot_base_api.settings import Settings
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer
from websockets.asyncio.client import ClientConnection, connect

TOKEN = "test-value"


class Backend:
    """motiond と behavior の代わり。alive を False にすると、固まったように黙る。"""

    def __init__(self, directory: Path) -> None:
        self.directory = directory
        self.motiond_alive = True
        self.behavior_alive = True
        self.safety: Message = {
            "type": "safety",
            "safety": "SAFE_STOP",
            "reasons": ["RESTARTED"],
            "allow": {"forward": False, "backward": False, "rotate": False, "limit_mps": 0.0},
        }
        self.state: Message = {
            "type": "state",
            "mode": "IDLE",
            "speed_mps": 0.0,
            "pan_deg": 0.0,
            "tilt_deg": 0.0,
            "battery_v": 7.8,
            "patrol": None,
        }
        self.to_motiond: list[Message] = []
        self.to_behavior: list[Message] = []
        self.behavior_delay_s = 0.0
        self._motiond = IpcServer(directory / "safety.sock", self._on_safety)
        self._behavior = IpcServer(directory / "control.sock", self._on_control)

    async def run(self) -> None:
        async with asyncio.TaskGroup() as group:
            group.create_task(self._motiond.run())
            group.create_task(self._behavior.run())
            while True:
                if self.motiond_alive:
                    self._motiond.broadcast(self.safety)
                if self.behavior_alive:
                    self._behavior.broadcast(self.state)
                await asyncio.sleep(0.05)

    async def _on_safety(self, peer: IpcPeer, message: Message) -> None:
        self.to_motiond.append(message)
        if not self.motiond_alive:
            return
        ok = message["type"] == "estop"
        if ok:
            self.safety |= {"safety": "E_STOP", "reasons": ["RESTARTED", "APP_ESTOP"]}
        code = None if ok else "INVALID_STATE"
        result = {"type": "result", "request_id": message["request_id"], "ok": ok, "code": code}
        peer.send(result)

    async def _on_control(self, peer: IpcPeer, message: Message) -> None:
        self.to_behavior.append(message)
        await asyncio.sleep(self.behavior_delay_s)
        if self.behavior_alive:
            keys = ("client_id", "request_id")
            ids = {key: message[key] for key in keys}
            peer.send({"type": "result", **ids, "ok": False, "code": "INVALID_STATE"})


class Robot:
    def __init__(self, port: int, backend: Backend) -> None:
        self.backend = backend
        self.http = f"http://127.0.0.1:{port}"
        self._ws = f"ws://127.0.0.1:{port}"

    def connect(
        self, path: str = "/v1/control", token: str | None = TOKEN, version: str | None = "1"
    ) -> connect:
        headers = {}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if version is not None:
            headers["X-Protocol-Version"] = version
        return connect(self._ws + path, additional_headers=headers, max_size=None)


@pytest.fixture
async def robot() -> AsyncIterator[Robot]:
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        directory = Path(path)
        backend = Backend(directory)
        backend_task = asyncio.create_task(backend.run())
        # 先に待ち受けを始め、つなぎ直しの 200 ms を待たずに済ませる
        while not all((directory / name).exists() for name in ("safety.sock", "control.sock")):
            await asyncio.sleep(0.005)
        app = create_app(
            Settings(
                runtime_dir=directory, robot_id="robot-base-01", max_linear_mps=0.3, dev_token=TOKEN
            )
        )
        server = uvicorn.Server(
            uvicorn.Config(app, host="127.0.0.1", port=0, log_config=None, ws_max_size=1 << 20)
        )
        server_task = asyncio.create_task(server.serve())
        while not server.started:
            await asyncio.sleep(0.01)
        port = server.servers[0].sockets[0].getsockname()[1]
        await asyncio.sleep(0.1)
        yield Robot(port, backend)
        server.should_exit = True
        await server_task
        backend_task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await backend_task


async def send(connection: ClientConnection, message: Message) -> None:
    await connection.send(json.dumps({"v": 1, **message}))


async def receive(
    connection: ClientConnection, kind: str, timeout_s: float = 2.0, **fields: Any
) -> Message:
    """種類と項目の値が合う、次の1件を待つ。"""
    async with asyncio.timeout(timeout_s):
        while True:
            message: Message = json.loads(await connection.recv())
            if message["type"] == kind and fields.items() <= message.items():
                return message


async def drain(connection: ClientConnection, seconds: float) -> list[Message]:
    messages: list[Message] = []
    with contextlib.suppress(TimeoutError):
        async with asyncio.timeout(seconds):
            while True:
                messages.append(json.loads(await connection.recv()))
    return messages


def of_type(messages: Iterable[Message], kind: str) -> list[Message]:
    return [message for message in messages if message["type"] == kind]
