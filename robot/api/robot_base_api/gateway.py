"""behavior と motiond への接続。応答がなければ、状態を UNKNOWN にする。"""

import asyncio
import logging
import time
import uuid
from collections import defaultdict, deque
from collections.abc import Callable
from pathlib import Path
from typing import Any

from pydantic import BaseModel, ValidationError
from robot_base_common.constants import Battery, ControlLoop, Ipc
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient
from robot_base_common.messages import (
    ALLOW_NONE,
    ClientRequest,
    ControlEvent,
    ControlResult,
    DriveMessage,
    HeadMessage,
    ModeStart,
    Reply,
    Safety,
    SafetyAck,
    SafetyResult,
    State,
    describe,
)
from robot_base_common.timing import BeatTiming

logger = logging.getLogger(__name__)

SAFETY_WATCH_INTERVAL_S = 0.1


class _Peer[S: BaseModel, R: (SafetyResult, ControlResult)]:
    """1つのソケットの、最新の状態と、結果を待つ要求。"""

    def __init__(
        self,
        path: Path,
        state: type[S],
        result: type[R],
        on_change: Callable[[], None] = lambda: None,
        on_event: Callable[[Message], None] = lambda _message: None,
    ) -> None:
        self._on_event = on_event
        self._on_change = on_change
        self._state_type = state
        self._result_type: type[R] = result
        self._latest: S | None = None
        self._received_at = 0.0
        self._waiting: defaultdict[str, deque[asyncio.Future[Reply]]] = defaultdict(deque)
        self._ipc = IpcClient(path, self._receive, on_disconnect=self._disconnected)

    async def run(self) -> None:
        await self._ipc.run()

    @property
    def latest(self) -> S | None:
        if time.monotonic() - self._received_at > Ipc.PEER_TIMEOUT_MS / 1000:
            return None
        return self._latest

    def send(self, message: Message) -> bool:
        """応答のない指令を送る。"""
        return self._ipc.send(message)

    async def request(self, request_id: str, message: Message, timeout_ms: int) -> Reply:
        future: asyncio.Future[Reply] = asyncio.get_running_loop().create_future()
        waiting = self._waiting[request_id]
        waiting.append(future)
        try:
            if not self._ipc.send(message):
                return Reply("BACKEND_UNAVAILABLE")
            async with asyncio.timeout(timeout_ms / 1000):
                return await future
        except TimeoutError:
            return Reply("BACKEND_UNAVAILABLE")
        finally:
            if future in waiting:
                waiting.remove(future)
            if not waiting:
                self._waiting.pop(request_id, None)

    def _receive(self, message: Message) -> None:
        try:
            if message.get("type") == "result":
                self._resolve(self._result_type.model_validate(message))
            elif message.get("type") == "event":
                self._on_event(message)
            else:
                self._latest = self._state_type.model_validate(message)
                self._received_at = time.monotonic()
                self._on_change()
        except ValidationError as error:
            logger.warning("gateway.invalid", extra={"detail": describe(error)})

    def _resolve(self, result: R) -> None:
        # 失敗なのにコードがない応答を、成功として扱わない
        code = None if result.ok else (result.code or "BACKEND_UNAVAILABLE")
        reply = Reply(code)
        if isinstance(result, ControlResult):
            reply = Reply(code, result.message, result.path, result.body)
        waiting = self._waiting.get(result.request_id)
        if waiting:
            future = waiting.popleft()
            if not future.done():
                future.set_result(reply)

    def _disconnected(self) -> None:
        self._latest = None
        self._on_change()
        for waiting in self._waiting.values():
            for future in waiting:
                if not future.done():
                    future.set_result(Reply("BACKEND_UNAVAILABLE"))


class Gateway:
    def __init__(self, runtime_dir: Path, max_linear_mps: float) -> None:
        self._max_linear_mps = max_linear_mps
        self._motiond = _Peer(runtime_dir / "safety.sock", Safety, SafetyResult, self._check_safety)
        self._safety: tuple[str, str] | None = None
        self._listeners: set[Callable[[Message], None]] = set()
        self._behavior = _Peer(
            runtime_dir / "control.sock", State, ControlResult, on_event=self._relay_event
        )
        # 一覧は大きいので、続けて頼むと、behavior の送信待ちがあふれて捨てられる
        self._listing = asyncio.Lock()

    async def run(self) -> None:
        async with asyncio.TaskGroup() as group:
            group.create_task(self._motiond.run())
            group.create_task(self._behavior.run())
            group.create_task(self._watch_safety())
            group.create_task(self._beat())

    @property
    def mode(self) -> str:
        state = self._behavior.latest
        return state.mode if state else "UNKNOWN"

    def add_listener(self, listener: Callable[[Message], None]) -> None:
        """出来事を受け取る。"""
        self._listeners.add(listener)

    def remove_listener(self, listener: Callable[[Message], None]) -> None:
        self._listeners.discard(listener)

    async def _beat(self) -> None:
        # 緊急停止を渡すのと同じ接続とループから送る。別のスレッドにすると、固まっても心拍が続く
        timing = BeatTiming(logger, "gateway.beat_timing")
        while True:
            self._motiond.send({"type": "beat"})
            timing.sent()
            await asyncio.sleep(ControlLoop.API_BEAT_INTERVAL_MS / 1000)

    async def _watch_safety(self) -> None:
        # 黙って応答しなくなったときは、受信では気づけない
        while True:
            self._check_safety()
            await asyncio.sleep(SAFETY_WATCH_INTERVAL_S)

    def _check_safety(self) -> None:
        latest = self._motiond.latest
        current = (latest.safety, ",".join(latest.reasons)) if latest else ("UNKNOWN", "")
        previous, self._safety = self._safety, current
        if previous in (None, current):
            return
        code, detail = current
        event = {
            "type": "event",
            "at_ms": time.time_ns() // 1_000_000,
            "kind": "safety.changed",
            "code": code,
            "detail": detail or None,
        }
        self._publish(event)

    def _relay_event(self, message: Message) -> None:
        self._publish(ControlEvent.model_validate(message).model_dump())

    def _publish(self, event: Message) -> None:
        for listener in tuple(self._listeners):
            listener(event)

    def controller_lost(self, client_id: str) -> None:
        """操縦権を持つ接続が切れたことを伝える。どうするかは、モードを知る behavior が決める。"""
        self._behavior.send(
            {
                "type": "controller.lost",
                "client_id": client_id,
                "recv_mono_ns": time.monotonic_ns(),
            }
        )

    async def list_actions(self, client_id: str) -> Reply:
        async with self._listing:
            return await self._store(client_id, {"type": "store.actions.list"})

    async def put_action(self, client_id: str, revision: int | None, definition: Message) -> Reply:
        message = {"type": "store.actions.put", "revision": revision, "definition": definition}
        return await self._store(client_id, message)

    async def delete_action(self, client_id: str, action_id: str) -> Reply:
        message = {"type": "store.actions.delete", "action_id": action_id}
        return await self._store(client_id, message)

    async def get_route(self, client_id: str) -> Reply:
        return await self._store(client_id, {"type": "store.route.get"})

    async def put_route(self, client_id: str, route: Message) -> Reply:
        return await self._store(client_id, {"type": "store.route.put", "route": route})

    async def list_runs(self, client_id: str, before: str | None, limit: int) -> Reply:
        message = {"type": "store.runs.list", "before": before, "limit": limit}
        return await self._store(client_id, message)

    async def get_run(self, client_id: str, run_id: str) -> Reply:
        return await self._store(client_id, {"type": "store.runs.get", "run_id": run_id})

    async def delete_runs(self, client_id: str) -> Reply:
        return await self._store(client_id, {"type": "store.runs.delete"})

    async def find_photo(self, client_id: str, photo_id: str) -> Reply:
        return await self._store(client_id, {"type": "store.photos.get", "photo_id": photo_id})

    async def _store(self, client_id: str, message: Message) -> Reply:
        request_id = str(uuid.uuid4())
        ids = {
            "request_id": request_id,
            "client_id": client_id,
            "recv_mono_ns": time.monotonic_ns(),
        }
        return await self._behavior.request(
            request_id, {**message, **ids}, Ipc.STORE_RESULT_TIMEOUT_MS
        )

    def forward(
        self, client_id: str, message: DriveMessage | HeadMessage, recv_mono_ns: int
    ) -> None:
        """drive と head を、受信した時刻を付けて behavior へ渡す。"""
        command = message.model_dump(exclude={"v"})
        self._behavior.send({**command, "client_id": client_id, "recv_mono_ns": recv_mono_ns})

    async def estop(self, request_id: str) -> Reply:
        """behavior を経由せず、motiond へ直通させる。"""
        return await self._motiond.request(
            request_id,
            {"type": "estop", "request_id": request_id},
            Ipc.ESTOP_RESULT_TIMEOUT_MS,
        )

    async def execute(self, client_id: str, request: ClientRequest, recv_mono_ns: int) -> Reply:
        request_id = request.request_id
        if request.type == "safety.estop":
            return await self.estop(request_id)
        message: Message
        if isinstance(request, SafetyAck):
            message = {"type": "ack", "request_id": request_id, "reasons": request.reasons}
            return await self._to_motiond(request_id, message)
        if request.type == "safety.release":
            return await self._to_motiond(request_id, {"type": "release", "request_id": request_id})
        if request.type in ("mode.start", "mode.stop"):
            message = {
                "type": request.type,
                "request_id": request_id,
                "client_id": client_id,
                "recv_mono_ns": recv_mono_ns,
            }
            if isinstance(request, ModeStart):
                message["mode"] = request.mode
                if request.action_id is not None:
                    message["action_id"] = request.action_id
                if request.route_revision is not None:
                    message["route_revision"] = request.route_revision
            return await self._behavior.request(request_id, message, Ipc.BEHAVIOR_RESULT_TIMEOUT_MS)
        # 操縦権の要求は、ここへ渡す前に処理する
        raise ValueError(request.type)

    async def leave_control(self, client_id: str, request_id: str) -> Reply:
        """操縦とアクションを終える。巡回は続ける。

        どのモードかは behavior に決めさせる。ここに届いている状態は遅れているので、
        始めた直後の巡回を止めたり、始めた直後のアクションを残したりしうる。
        """
        message: Message = {
            "type": "mode.stop",
            "request_id": request_id,
            "client_id": client_id,
            "recv_mono_ns": time.monotonic_ns(),
            "keep_patrol": True,
        }
        return await self._behavior.request(request_id, message, Ipc.BEHAVIOR_RESULT_TIMEOUT_MS)

    async def _to_motiond(self, request_id: str, message: Message) -> Reply:
        return await self._motiond.request(request_id, message, Ipc.ESTOP_RESULT_TIMEOUT_MS)

    def status(self) -> dict[str, Any]:
        """status のうち、どの接続にも同じ項目。"""
        safety = self._motiond.latest
        state = self._behavior.latest
        # 分からないときは項目を付けない。空の一覧にすると「床がある」と読めてしまう
        cliffs = {} if safety is None or safety.cliffs is None else {"cliffs": list(safety.cliffs)}
        return {
            "mode": self.mode,
            "safety": safety.safety if safety else "UNKNOWN",
            "reasons": list(safety.reasons) if safety else [],
            "allow": (safety.allow if safety else ALLOW_NONE).model_dump(),
            # 分からない値を 0 にすると、「止まっている」と読めてしまう
            "battery_v": state.battery_v if state else None,
            "battery_level": battery_level(state.battery_v if state else None),
            "speed_mps": state.speed_mps if state else None,
            "pan_deg": state.pan_deg if state else None,
            "tilt_deg": state.tilt_deg if state else None,
            "patrol": state.patrol.model_dump() if state and state.patrol else None,
            "max_linear_mps": self._max_linear_mps,
            **cliffs,
        }


def battery_level(volts: float | None) -> str:
    if volts is None:
        return "unknown"
    if volts < Battery.CRITICAL_V:
        return "critical"
    if volts < Battery.LOW_V:
        return "low"
    return "normal"
