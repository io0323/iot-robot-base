"""偽の motiond と behavior をつないだ robot-api。"""

import asyncio
import contextlib
import json
import socket
import tempfile
import time
import uuid
from collections.abc import AsyncIterator, Iterable
from pathlib import Path
from typing import Any

import pytest
import uvicorn
from robot_base_api.app import create_app
from robot_base_api.clients import ClientStore
from robot_base_api.server import OPTIONS
from robot_base_api.settings import Settings
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer
from robot_base_common.messages import Reply
from websockets.asyncio.client import ClientConnection, connect

TOKEN = "test-value"
SECRET = "test-pairing-value"


class Backend:
    """motiond と behavior の代わり。alive を False にすると、固まったように黙る。"""

    def __init__(self, directory: Path) -> None:
        self.directory = directory
        self.motiond_alive = True
        # None なら、前の版の motiond と同じく項目を付けない
        self.cliffs: list[str] | None = None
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
        self.api_beats: list[float] = []
        self.to_behavior: list[Message] = []
        self.behavior_delay_s = 0.0
        # 操縦を始められない理由。なければ始める
        self.start_code: str | None = None
        # None でなければ、変わった後も、この状態を知らせ続ける
        self.stale_state: Message | None = None
        # store.* の要求への応答
        self.store_reply = Reply()
        self._motiond = IpcServer(directory / "safety.sock", self._on_safety)
        self._behavior = IpcServer(directory / "control.sock", self._on_control)

    async def run(self) -> None:
        async with asyncio.TaskGroup() as group:
            group.create_task(self._motiond.run())
            group.create_task(self._behavior.run())
            while True:
                if self.motiond_alive:
                    cliffs = {} if self.cliffs is None else {"cliffs": self.cliffs}
                    self._motiond.broadcast(self.safety | cliffs)
                if self.behavior_alive:
                    self._behavior.broadcast(self.stale_state or self.state)
                await asyncio.sleep(0.05)

    def send_event(self, **event: Any) -> None:
        self._behavior.broadcast({"type": "event", **event})

    def set_safety(self, safety: str, *reasons: str) -> None:
        self.safety |= {"safety": safety, "reasons": sorted(reasons)}

    async def _on_safety(self, peer: IpcPeer, message: Message) -> None:
        if message["type"] == "beat":
            self.api_beats.append(time.monotonic())
            return
        self.to_motiond.append(message)
        if not self.motiond_alive:
            return
        if message["type"] == "estop":
            self.set_safety("E_STOP", *{*self.safety["reasons"], "APP_ESTOP"})
        elif message["type"] == "release":
            self.set_safety("SAFE_STOP", "RESTARTED")
        else:
            self.set_safety("OK")
        result = {"type": "result", "request_id": message["request_id"], "ok": True, "code": None}
        peer.send(result)

    async def _on_control(self, peer: IpcPeer, message: Message) -> None:
        self.to_behavior.append(message)
        await asyncio.sleep(self.behavior_delay_s)
        if not self.behavior_alive or message["type"] in (
            "drive",
            "head",
            "controller.lost",
        ):
            return
        if message["type"].startswith("store."):
            reply = self.store_reply
            ids = {key: message[key] for key in ("client_id", "request_id")}
            details = {"message": reply.message, "path": reply.path, "body": reply.body}
            found = {key: value for key, value in details.items() if value is not None}
            ok = reply.code is None
            peer.send({"type": "result", **ids, "ok": ok, "code": reply.code, **found})
            return
        code = self.start_code if message["type"] == "mode.start" else None
        if code is None and message["type"] == "mode.start":
            self.state["mode"] = message["mode"]
        elif code is None and not (message.get("keep_patrol") and self.state["mode"] == "PATROL"):
            self.state["mode"] = "IDLE"
        ids = {key: message[key] for key in ("client_id", "request_id")}
        reason = {"message": "drive[0] too fast"} if code == "ACTION_INVALID" else {}
        peer.send({"type": "result", **ids, "ok": code is None, "code": code, **reason})


class Clock:
    """試験で進める時計。"""

    def __init__(self) -> None:
        self.ahead_s = 0.0

    def __call__(self) -> float:
        return time.monotonic() + self.ahead_s


class Robot:
    def __init__(self, port: int, backend: Backend, clock: Clock, data_dir: Path) -> None:
        self.backend = backend
        self.clock = clock
        self.data_dir = data_dir
        self.http = f"http://127.0.0.1:{port}"
        self._port = port
        self._ws = f"ws://127.0.0.1:{port}"

    def connect(
        self,
        path: str = "/v1/control",
        token: str | None = TOKEN,
        version: str | None = "1",
        receive_buffer_bytes: int | None = None,
    ) -> connect:
        headers = {}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if version is not None:
            headers["X-Protocol-Version"] = version
        options: dict[str, Any] = {}
        if receive_buffer_bytes is not None:
            # Linux では、つないだ後に縮めると、読み直しても遅いままになる。つなぐ前に決める
            raw = socket.socket()
            raw.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, receive_buffer_bytes)
            raw.connect(("127.0.0.1", self._port))
            raw.setblocking(False)
            options["sock"] = raw
        return connect(self._ws + path, additional_headers=headers, max_size=None, **options)


@pytest.fixture
async def robot() -> AsyncIterator[Robot]:
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        directory = Path(path)
        backend = Backend(directory)
        backend_task = asyncio.create_task(backend.run())
        # 先に待ち受けを始め、つなぎ直しの 200 ms を待たずに済ませる
        while not all((directory / name).exists() for name in ("safety.sock", "control.sock")):
            await asyncio.sleep(0.005)
        clock = Clock()
        app = create_app(
            Settings(
                runtime_dir=directory,
                robot_id="robot-base-01",
                max_linear_mps=0.3,
                data_dir=directory,
                dev_token=TOKEN,
                pairing_secret=SECRET,
            ),
            ClientStore(directory / "clients.db"),
            clock,
        )
        server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, **OPTIONS))
        server_task = asyncio.create_task(server.serve())
        while not server.started:
            await asyncio.sleep(0.01)
        port = server.servers[0].sockets[0].getsockname()[1]
        await asyncio.sleep(0.1)
        yield Robot(port, backend, clock, directory)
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


async def ask(connection: ClientConnection, kind: str, request_id: str = "", **extra: Any) -> str:
    """要求を送り、エラーのコードを返す。成功なら OK。"""
    request_id = request_id or f"{kind}-{uuid.uuid4()}"
    await send(connection, {"type": kind, "request_id": request_id, **extra})
    ack = await receive(connection, "ack", request_id=request_id)
    return "OK" if ack["ok"] else str(ack["error"]["code"])
