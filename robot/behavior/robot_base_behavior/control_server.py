"""robot-api からの要求の受付と、5 Hz の状態通知。"""

import asyncio
import logging
import time
from collections.abc import Callable, Coroutine
from pathlib import Path

from pydantic import ValidationError
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer
from robot_base_common.messages import (
    STATE_INTERVAL_S,
    ControlDrive,
    ControlHead,
    ControllerLost,
    ControlStart,
    ControlStop,
    EventKind,
    FinishCode,
    Reply,
    RunResult,
    StoreActionsDelete,
    StoreActionsList,
    StoreActionsPut,
    StoreRequest,
    VisitCode,
    describe,
    parse_control,
)

from .action.service import ActionService
from .mode import ModeManager
from .motion_client import MotionClient
from .patrol.service import PatrolService
from .store import RobotStore, StoreError

logger = logging.getLogger(__name__)


class ControlServer:
    def __init__(
        self,
        path: Path,
        modes: ModeManager,
        motion: MotionClient,
        store: RobotStore,
        actions: ActionService,
        patrol: PatrolService,
    ) -> None:
        self._modes = modes
        self._motion = motion
        self._store = store
        self._actions = actions
        self._patrol = patrol
        self._ipc = IpcServer(path, self._receive, self._disconnected)
        self._tasks: asyncio.TaskGroup | None = None

    async def run(self, on_ready: Callable[[], None]) -> None:
        async with asyncio.TaskGroup() as group:
            self._tasks = group
            group.create_task(self._ipc.run(on_ready))
            group.create_task(self._publish())

    def state(self) -> Message:
        telemetry = self._motion.telemetry
        return {
            "type": "state",
            "mode": self._modes.mode,
            "speed_mps": telemetry.speed_mps if telemetry else None,
            "pan_deg": telemetry.pan_deg if telemetry else None,
            "tilt_deg": telemetry.tilt_deg if telemetry else None,
            "battery_v": telemetry.battery_v if telemetry else None,
            "patrol": self._patrol.progress,
        }

    async def _publish(self) -> None:
        while True:
            self._ipc.broadcast(self.state())
            await asyncio.sleep(STATE_INTERVAL_S)

    async def _receive(self, peer: IpcPeer, message: Message) -> None:
        try:
            request = parse_control(message)
        except ValidationError as error:
            logger.warning("control.invalid", extra={"detail": describe(error)})
            self._answer(peer, message, Reply("INVALID_REQUEST", describe(error)))
            return
        if isinstance(request, ControlDrive):
            expires_mono_ns = request.recv_mono_ns + request.ttl_ms * 1_000_000
            self._modes.drive(request.linear_mps, request.angular_rps, expires_mono_ns)
            return
        if isinstance(request, ControlHead):
            self._modes.head(request.pan_deg, request.tilt_deg)
            return
        if isinstance(request, ControllerLost):
            logger.info("control.controller_lost")
            self._modes.controller_disconnected()
            return
        if isinstance(request, ControlStart):
            reply = await self._start(request)
        elif isinstance(request, ControlStop):
            reply = Reply(await self._modes.stop(request.keep_patrol))
        else:
            # 保存を待つ間も、後から来た停止と操縦の指令を受け取る
            self._spawn(self._store_request(peer, message, request))
            return
        self._finish_request(peer, message, reply)

    async def _start(self, request: ControlStart) -> Reply:
        if request.mode == "PATROL":
            route_revision = request.route_revision
            assert route_revision is not None  # noqa: S101  ControlStart が確かめている
            return await self._modes.start_job(
                "PATROL",
                lambda: self._patrol.prepare(route_revision, request.recv_mono_ns, self._visited),
                self._spawn,
                self._patrol_finished,
            )
        if request.mode != "ACTION":
            code = await self._modes.start(request.mode)
            if code is None:
                self._actions.wake()
            return Reply(code)
        action_id = request.action_id
        assert action_id is not None  # noqa: S101  ControlStart が確かめている
        return await self._modes.start_job(
            "ACTION",
            lambda: self._actions.prepare(action_id, request.recv_mono_ns),
            self._spawn,
            lambda code: self._action_finished(action_id, code),
        )

    async def _store_request(self, peer: IpcPeer, message: Message, request: StoreRequest) -> None:
        if isinstance(request, StoreActionsList | StoreActionsPut | StoreActionsDelete):
            reply = await self._actions.handle(request)
        else:
            reply = await self._patrol.handle(request)
        self._finish_request(peer, message, reply)

    def _action_finished(self, action_id: str, code: FinishCode) -> None:
        extra = {"action_id": action_id, "code": code, "at_mono_ns": time.monotonic_ns()}
        logger.info("action.finished", extra=extra)
        self._notify("action.finished", code, action_id)

    def powering_off(self) -> None:
        self._notify("power.shutdown", None, None)

    def _visited(self, run_id: str, code: VisitCode) -> None:
        self._notify("patrol.visit", code, run_id)

    def _patrol_finished(self, result: RunResult) -> None:
        progress = self._patrol.progress
        assert progress is not None  # noqa: S101
        self._patrol.finished()
        logger.info("patrol.finished", extra={"run_id": progress["run_id"], "code": result})
        self._notify("patrol.finished", result, progress["run_id"])

    def _notify(self, kind: EventKind, code: str | None, detail: str | None) -> None:
        at_ms = time.time_ns() // 1_000_000
        # 出来事を受け取った端末に、終わる前の状態を見せない
        self._ipc.broadcast(self.state())
        event = {"at_ms": at_ms, "kind": kind, "code": code, "detail": detail}
        self._ipc.broadcast({"type": "event", **event})
        self._spawn(self._save_event(at_ms, kind, code, detail))

    async def _save_event(
        self, at_ms: int, kind: EventKind, code: str | None, detail: str | None
    ) -> None:
        try:
            await self._store.add_event(at_ms, kind, code, detail)
        except StoreError as error:
            logger.error("event.not_saved", extra={"detail": str(error)})

    def _spawn(self, coroutine: Coroutine[None, None, None]) -> None:
        assert self._tasks is not None  # noqa: S101
        self._tasks.create_task(coroutine)

    def _finish_request(self, peer: IpcPeer, message: Message, reply: Reply) -> None:
        logger.info(
            "control.request",
            extra={
                "type": message["type"],
                "request_id": message["request_id"],
                "code": reply.code,
                "detail": reply.message,
            },
        )
        self._answer(peer, message, reply)

    @staticmethod
    def _answer(peer: IpcPeer, message: Message, reply: Reply) -> None:
        request_id = message.get("request_id")
        client_id = message.get("client_id")
        if not isinstance(request_id, str) or not isinstance(client_id, str):
            return  # 応答のあて先がない
        ids = {"client_id": client_id, "request_id": request_id}
        details = {"message": reply.message, "path": reply.path, "body": reply.body}
        result = {"type": "result", **ids, "ok": reply.code is None, "code": reply.code}
        peer.send(result | {key: item for key, item in details.items() if item is not None})

    def _disconnected(self) -> None:
        self._spawn(self._modes.controller_lost())
