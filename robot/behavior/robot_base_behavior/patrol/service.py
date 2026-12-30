"""巡回の開始の確認と、設定、記録、写真の要求。"""

import asyncio
import logging
import time
from collections.abc import Callable

import cv2
from robot_base_common.constants import Ipc
from robot_base_common.framing import Message
from robot_base_common.messages import (
    PatrolRequest,
    Reply,
    StorePhotosGet,
    StoreRouteGet,
    StoreRoutePut,
    StoreRunsDelete,
    StoreRunsGet,
    StoreRunsList,
    VisitCode,
)

from ..camera import CameraError
from ..store import Refused, RobotStore, StoreError
from ..vision import Vision
from .job import Parts, PatrolJob
from .readings import is_low
from .route import Route, RouteInvalid
from .storage import RouteStore

logger = logging.getLogger(__name__)

CLEAN_INTERVAL_S = 3600


class PatrolService:
    """vision が None なら、巡回は始めない。設定と記録の読み書きだけを行う。"""

    def __init__(self, store: RobotStore, parts: Parts, vision: Vision | None) -> None:
        self._routes = RouteStore(store)
        self._parts = parts
        self._vision = vision
        self._job: PatrolJob | None = None
        # 始める準備の間に、履歴を消したり設定を変えたりさせない
        self._starting = False

    @property
    def progress(self) -> Message | None:
        return None if self._job is None else self._job.progress

    def observe(self) -> None:
        """計測値を平均に加える。始めるときの電池の判定に使うので、巡回の前から続ける。"""
        telemetry = self._parts.motion.telemetry
        if telemetry is not None:
            self._parts.readings.add(time.monotonic_ns(), telemetry)

    async def clean_regularly(self) -> None:
        while True:
            await self._parts.recorder.clean(self._job.run_id if self._job else None)
            await asyncio.sleep(CLEAN_INTERVAL_S)

    async def prepare(
        self, route_revision: int, recv_mono_ns: int, on_visit: Callable[[str, VisitCode], None]
    ) -> PatrolJob | Reply:
        """始められなければ、その理由を返す。route_revision は、端末の画面に出ていた版。"""
        self._starting = True
        try:
            return await self._prepare(route_revision, recv_mono_ns, on_visit)
        except StoreError as error:
            return _unavailable(error)
        finally:
            self._starting = False

    async def _prepare(
        self, route_revision: int, recv_mono_ns: int, on_visit: Callable[[str, VisitCode], None]
    ) -> PatrolJob | Reply:
        # ここで読んだものだけで走る。読んだ後の保存は _starting が断る
        route = await self._routes.get()
        if route.revision != route_revision:
            detail = f"the saved revision is {route.revision}, not {route_revision}"
            return Reply("REVISION_CONFLICT", detail)
        if route.home is None or not route.is_complete:
            return Reply("ROUTE_INCOMPLETE", "the route needs a home and a waypoint")
        if is_low(self._parts.readings.battery_v(time.monotonic_ns())):
            return Reply("BATTERY_LOW", "the battery is low or unknown")
        if self._vision is None:
            return Reply("BACKEND_UNAVAILABLE", "the camera is not calibrated")
        try:
            # 見えないまま走り出さない
            await asyncio.to_thread(self._parts.camera.capture)
        except (CameraError, cv2.error) as error:
            logger.error("patrol.no_camera", extra={"detail": repr(error)})
            return Reply("BACKEND_UNAVAILABLE", "the camera does not work")
        if time.monotonic_ns() - recv_mono_ns > Ipc.BEHAVIOR_RESULT_TIMEOUT_MS * 1_000_000:
            # robot-api は、もう「応答なし」と返している。失敗したと見えた後に動き出さない
            return Reply("BACKEND_UNAVAILABLE", "too late to start")
        run_id = await self._parts.recorder.begin()
        telemetry = self._parts.motion.telemetry
        if telemetry is None or telemetry.safety != "OK":
            await self._parts.recorder.discard(run_id)
            return Reply("SAFETY_NOT_OK", "the robot is stopped")
        self._job = PatrolJob(
            run_id,
            route.home,
            route.waypoints,
            self._parts,
            self._vision,
            lambda code: on_visit(run_id, code),
        )
        return self._job

    def finished(self) -> None:
        self._job = None

    async def handle(self, request: PatrolRequest) -> Reply:
        try:
            return await self._handle(request)
        except RouteInvalid as error:
            return Reply("INVALID_REQUEST", error.message, error.path)
        except Refused as error:
            return Reply(error.code, error.message, error.path)
        except StoreError as error:
            return _unavailable(error)

    async def _handle(self, request: PatrolRequest) -> Reply:
        recorder = self._parts.recorder
        busy = self._job is not None or self._starting
        match request:
            case StoreRouteGet():
                return Reply(body=(await self._routes.get()).dump())
            case StoreRoutePut():
                route = Route.parse(request.route)
                if busy:
                    return Reply("INVALID_STATE", "the robot is patrolling")
                return Reply(body={"revision": await self._routes.put(route)})
            case StoreRunsList():
                return Reply(body=await recorder.runs(request.before, request.limit))
            case StoreRunsGet():
                run = await recorder.details(request.run_id)
                return Reply("NOT_FOUND", "no such run") if run is None else Reply(body=run)
            case StoreRunsDelete():
                if busy:
                    return Reply("INVALID_STATE", "the robot is patrolling")
                return Reply(body={"deleted": await recorder.delete_all()})
            case StorePhotosGet():
                name = await recorder.photo_file(request.photo_id)
                if name is None:
                    return Reply("NOT_FOUND", "no such photo")
                return Reply(body={"file_name": name})


def _unavailable(error: StoreError) -> Reply:
    logger.error("store.failed", extra={"detail": str(error)})
    return Reply("BACKEND_UNAVAILABLE", "the storage is not available")
