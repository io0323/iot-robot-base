"""WebSocket の1接続分の受信と送信。"""

import asyncio
import json
import logging
import time
import uuid
from collections import deque
from typing import Any

from pydantic import ValidationError
from robot_base_common.constants import Action, Ipc, Protocol
from robot_base_common.framing import Message, parse_object
from robot_base_common.messages import (
    CLIENT_TYPES,
    ClientRequest,
    DriveMessage,
    ErrorCode,
    HeadMessage,
    Ping,
    Reply,
    SimpleRequest,
    describe,
    parse_client,
)
from starlette.websockets import WebSocket, WebSocketDisconnect

from .gateway import Gateway
from .idempotency import IdempotencyStore
from .lease import ControlLease
from .limits import RateLimiter, SequenceGate

logger = logging.getLogger(__name__)

# 送信待ちの超過と、本体の終了で使う標準のコード
WS_GOING_AWAY = 1001
WS_NORMAL_CLOSURE = 1000


class Closed(Exception):
    def __init__(self, code: int) -> None:
        super().__init__(code)
        self.code = code


class Outbox:
    """送信待ち。遅い端末のために溜め込まず、状態は最新の1件だけを残す。"""

    def __init__(self) -> None:
        self._status: Message | None = None
        self._replies: deque[Message] = deque()
        # あふれたら古い方から捨てる。今の状態は status で分かる
        self._events: deque[Message] = deque(maxlen=Ipc.EVENT_QUEUE_MAX)
        self._ready = asyncio.Event()

    def put_status(self, message: Message) -> None:
        self._status = message
        self._ready.set()

    def put_reply(self, message: Message) -> None:
        if len(self._replies) >= Ipc.EVENT_QUEUE_MAX:
            raise Closed(WS_GOING_AWAY)
        self._replies.append(message)
        self._ready.set()

    def put_event(self, message: Message) -> None:
        self._events.append(message)
        self._ready.set()

    async def get(self) -> Message:
        while True:
            if self._replies:
                return self._replies.popleft()
            if self._events:
                return self._events.popleft()
            if self._status is not None:
                message, self._status = self._status, None
                return message
            self._ready.clear()
            await self._ready.wait()


async def receive_text(websocket: WebSocket) -> str:
    """大きさと無通信を確かめて、1件受け取る。"""
    try:
        async with asyncio.timeout(Protocol.ROBOT_DISCONNECT_AFTER_MS / 1000):
            message = await websocket.receive()
    except TimeoutError as error:
        raise Closed(Protocol.WS_CLOSE_IDLE) from error
    if message["type"] == "websocket.disconnect":
        raise WebSocketDisconnect(message.get("code", 1005))
    text: str | None = message.get("text")
    data: bytes = message.get("bytes") or b""
    size = len(data) if text is None else len(text.encode())
    if size > Protocol.WS_MAX_MESSAGE_BYTES:
        raise Closed(Protocol.WS_CLOSE_MESSAGE_TOO_BIG)
    return "" if text is None else text


def ack(request_id: str | None, code: ErrorCode | None, message: str) -> Message:
    error = None if code is None else {"code": code, "message": message, "request_id": request_id}
    return {"type": "ack", "request_id": request_id, "ok": code is None, "error": error}


class ControlSession:
    def __init__(
        self,
        websocket: WebSocket,
        client_id: str,
        gateway: Gateway,
        results: IdempotencyStore[Reply],
        lease: ControlLease,
    ) -> None:
        self._websocket = websocket
        self._client_id = client_id
        self._gateway = gateway
        self._results = results
        self._lease = lease
        self._outbox = Outbox()
        self._rate = RateLimiter()
        self._sequence = SequenceGate()
        self._tasks: asyncio.TaskGroup | None = None
        self._silence: asyncio.TimerHandle | None = None

    async def run(self) -> None:
        close_code: int | None = None
        self._gateway.add_listener(self._outbox.put_event)
        try:
            async with asyncio.TaskGroup() as group:
                self._tasks = group
                group.create_task(self._send())
                group.create_task(self._publish_status())
                try:
                    while True:
                        self._watch_silence()
                        self._handle(await receive_text(self._websocket))
                except WebSocketDisconnect as error:
                    close_code = error.code
                    raise
        finally:
            if self._silence is not None:
                self._silence.cancel()
            self._gateway.remove_listener(self._outbox.put_event)
            controlling = self._lease.holds(self)
            self._lease.disconnected(self)
            if controlling:
                self._gateway.controller_lost(self._client_id)
            # 通信断を「操縦の終了」と取り違えない。1000 以外は motiond の COMM_LOST に任せる
            if controlling and close_code == WS_NORMAL_CLOSURE:
                await self._stop_manual(f"disconnect-{uuid.uuid4()}")

    def _watch_silence(self) -> None:
        if self._silence is not None:
            self._silence.cancel()
        delay_s = Action.CONTROLLER_SILENT_MS / 1000
        self._silence = asyncio.get_running_loop().call_later(delay_s, self._silent)

    def _silent(self) -> None:
        """接続を残したまま黙った。切れるのを待つ間も、見ている人のいない再生を続けさせない。"""
        if self._lease.holds(self):
            logger.warning("ws.controller_silent", extra={"client_id": self._client_id})
            self._gateway.controller_lost(self._client_id)

    async def _send(self) -> None:
        while True:
            message = {"v": Protocol.VERSION, **await self._outbox.get()}
            await self._websocket.send_text(json.dumps(message, ensure_ascii=False))

    async def _publish_status(self) -> None:
        seq = 0
        while True:
            seq += 1
            controller = self._lease.holder(self._client_id, self)
            status = {**self._gateway.status(), "controller": controller}
            self._outbox.put_status({"type": "status", "seq": seq, **status})
            await asyncio.sleep(1 / Protocol.STATUS_HZ)

    def _handle(self, text: str) -> None:
        recv_mono_ns = time.monotonic_ns()
        try:
            raw = parse_object(text)
        except ValueError:
            logger.warning("ws.invalid_json", extra={"client_id": self._client_id})
            self._outbox.put_reply(ack(None, "INVALID_REQUEST", "not a valid JSON object"))
            return
        kind = raw.get("type")
        if kind in ("drive", "head") and not self._rate.allow(time.monotonic()):
            return
        try:
            message = parse_client(raw)
        except ValidationError as error:
            self._reject(raw, error)
            return

        if isinstance(message, Ping):
            self._outbox.put_reply({"type": "pong", "t": raw["t"]})
        elif isinstance(message, DriveMessage | HeadMessage):
            if self._sequence.accept(message.type, message.seq) and self._lease.holds(self):
                self._gateway.forward(self._client_id, message, recv_mono_ns)
        else:
            self._spawn(self._execute(message, recv_mono_ns))

    def _reject(self, raw: Message, error: ValidationError) -> None:
        kind = raw.get("type")
        request_id = raw.get("request_id")
        valid_id = request_id if isinstance(request_id, str) and request_id else None
        logger.warning(
            "ws.invalid_message",
            extra={
                "client_id": self._client_id,
                "type": kind if isinstance(kind, str) and kind in CLIENT_TYPES else "unknown",
                "detail": describe(error),
            },
        )
        if kind == "safety.estop":
            # 書式の誤りを理由に、止める要求を捨てない
            self._spawn(self._stop_anyway(valid_id or "invalid"))
        # drive と head は応答を持たない指令なので、捨てるだけにする
        if kind not in ("drive", "head"):
            self._outbox.put_reply(ack(valid_id, "INVALID_REQUEST", describe(error)))

    def _spawn(self, coroutine: Any) -> None:
        # 応答を待つ間も受信を続け、後から来た緊急停止を待たせない
        assert self._tasks is not None  # noqa: S101
        self._tasks.create_task(coroutine)

    async def _stop_anyway(self, request_id: str) -> None:
        reply = await self._gateway.estop(request_id)
        logger.warning("ws.malformed_estop_forwarded", extra={"code": reply.code})

    async def _execute(self, request: ClientRequest, recv_mono_ns: int) -> None:
        async def execute() -> Reply:
            if request.type == "control.acquire":
                return Reply(self._lease.acquire(self._client_id, self))
            if request.type != "safety.estop" and not self._lease.holds(self):
                return Reply("NOT_CONTROLLER")
            if request.type == "control.release":
                return Reply(await self._release(request.request_id))
            return await self._gateway.execute(self._client_id, request, recv_mono_ns)

        if request.type == "safety.estop":
            reply = await execute()
        else:
            reply = await self._results.run((self._client_id, request.request_id), execute)
        logger.info(
            "ws.request",
            extra={"type": request.type, "request_id": request.request_id, "code": reply.code},
        )
        detail = reply.message or f"{request.type} was refused"
        self._outbox.put_reply(ack(request.request_id, reply.code, detail))

    async def _release(self, request_id: str) -> ErrorCode | None:
        # 止まったことを確かめられないうちは、手放したことにしない
        if await self._stop_manual(request_id) == "BACKEND_UNAVAILABLE":
            return "BACKEND_UNAVAILABLE"
        self._lease.release(self)
        return None

    async def _stop_manual(self, request_id: str) -> ErrorCode | None:
        """MANUAL と ACTION なら終える。巡回は、操縦の終了では止めない。"""
        if self._gateway.mode == "PATROL":
            return None
        # 状態の通知は遅れて届くため、IDLE に見えても送る。IDLE なら断られるだけ
        request = SimpleRequest(type="mode.stop", request_id=request_id)
        reply = await self._gateway.execute(self._client_id, request, time.monotonic_ns())
        return reply.code


async def run_video(websocket: WebSocket) -> None:
    """P1 では映像を送らない。つながっていることの確認にだけ応える。"""
    while True:
        try:
            message = parse_client(parse_object(await receive_text(websocket)))
        except ValueError:
            continue
        if isinstance(message, Ping):
            pong = {"v": Protocol.VERSION, "type": "pong", "t": message.t}
            await websocket.send_text(json.dumps(pong))
