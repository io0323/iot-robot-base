"""1回の巡回。状態機械を、実際の時計、motiond、カメラ、記録につなぐ。"""

import asyncio
import logging
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass

import cv2
from robot_base_common.constants import Drive
from robot_base_common.framing import Message
from robot_base_common.messages import FinishCode, RunResult, VisitCode

from ..action.player import Playback
from ..braking import DrivingMotion, brake
from ..camera import Camera, CameraError, encode_jpeg
from ..interruption import Interrupted, Interruption
from ..settings import DriveLimits
from ..vision import Sighting, Vision
from .machine import Capture, Patroller, Progress, State, Tick, Visit
from .readings import Readings
from .records import Recorder
from .route import Home, Waypoint

logger = logging.getLogger(__name__)

PERIOD_NS = Drive.MIN_INTERVAL_MS * 1_000_000


@dataclass(frozen=True)
class Parts:
    """巡回に使う部品。"""

    motion: DrivingMotion
    camera: Camera
    readings: Readings
    recorder: Recorder
    limits: DriveLimits
    # 警告アクションを読んで検証し直す。再生できなければ None
    warning: Callable[[str], Awaitable[Playback | None]]


class PatrolJob:
    """run を1回だけ動かす。止めたいときは interrupt を呼ぶ。"""

    def __init__(
        self,
        run_id: str,
        home: Home,
        waypoints: list[Waypoint],
        parts: Parts,
        vision: Vision,
        on_visit: Callable[[VisitCode], None],
    ) -> None:
        self.run_id = run_id
        self._home = home
        self._waypoints = waypoints
        self._parts = parts
        self._vision = vision
        self._on_visit = on_visit
        self._stop = Interruption[RunResult]()
        self._started_ns = time.monotonic_ns()
        self._next_ns = self._started_ns
        self._sightings: list[Sighting] = []
        self._pan_deg: float | None = None
        self._playback: Playback | None = None
        self._early = False
        self._progress = Progress("outbound", 0, len(waypoints), home.name)

    @property
    def progress(self) -> Message:
        """status の patrol。"""
        return {
            "run_id": self.run_id,
            "phase": self._progress.phase,
            "index": self._progress.index,
            "total": self._progress.total,
            "waypoint_name": self._progress.waypoint_name,
        }

    async def run(self) -> RunResult:
        wanted = {self._home.marker_id, *(waypoint.marker_id for waypoint in self._waypoints)}
        try:
            with self._vision.watching(wanted, self._sightings.append):
                patroller = Patroller(self._home, self._waypoints, self._parts.limits, self)
                result: RunResult = "completed" if await patroller.run() else "return_failed"
        except Interrupted:
            assert self._stop.code is not None  # noqa: S101
            result = self._stop.code
            # 首は、次の目標を送らないことで止まる
            await brake(self._parts.motion, "PATROL")
        duration_ms = (time.monotonic_ns() - self._started_ns) // 1_000_000
        await self._parts.recorder.finish(self.run_id, result, self._early, duration_ms)
        return result

    def interrupt(self, code: FinishCode) -> None:
        # 巡回は人の指令に頼らない。始めた端末が切れても続ける
        if code != "disconnected":
            self._halt("cancelled" if code == "cancelled" else "safety_stop")

    def observe(self) -> None:
        telemetry = self._parts.motion.telemetry
        if telemetry is None or telemetry.safety != "OK":
            self._halt("safety_stop")

    def _halt(self, code: RunResult) -> None:
        self._stop.request(code)
        if self._playback is not None:
            self._playback.interrupt("cancelled" if code == "cancelled" else "safety_stop")

    # --- 状態機械から使う ---

    async def step(self, linear_mps: float, angular_rps: float, pan_deg: float) -> Tick:
        self.observe()
        self._stop.check()
        motion = self._parts.motion
        # 首が中央に落ち着くまでは、指令が届いていないかもしれないので送り直す
        latest = motion.telemetry
        if pan_deg != self._pan_deg or latest is None or latest.pan_deg is None:
            motion.send_head(pan_deg, 0.0)
            self._pan_deg = pan_deg
        now_ns = time.monotonic_ns()
        expires_mono_ns = now_ns + Drive.TTL_MAX_MS * 1_000_000
        motion.send_velocity(linear_mps, angular_rps, expires_mono_ns, "PATROL")
        # 遅れた周を、続けて送って取り戻さない
        self._next_ns = max(self._next_ns + PERIOD_NS, now_ns)
        await self._stop.wait_until(self._next_ns)
        self.observe()
        self._stop.check()
        now_ns = time.monotonic_ns()
        telemetry = motion.telemetry
        assert telemetry is not None  # noqa: S101  observe が確かめている
        sightings, self._sightings[:] = tuple(self._sightings), []
        return Tick(
            now_ns=now_ns,
            speed_mps=telemetry.speed_mps,
            yaw_deg=telemetry.yaw_deg,
            pan_deg=telemetry.pan_deg,
            battery_v=self._parts.readings.battery_v(now_ns),
            sightings=sightings,
        )

    async def capture(self) -> Capture:
        try:
            jpeg = await asyncio.to_thread(take_photo, self._parts.camera)
        except (CameraError, cv2.error) as error:
            # 写真がなくても、測った値は残す
            logger.error("patrol.no_photo", extra={"detail": repr(error)})
            jpeg = None
        self._stop.check()
        return Capture(jpeg, *self._parts.readings.climate(time.monotonic_ns()))

    async def warn(self, action_id: str) -> None:
        playback = await self._parts.warning(action_id)
        self._stop.check()
        if playback is None:
            return
        self._playback = playback
        try:
            code = await playback.run()
        finally:
            self._playback = None
        logger.info("patrol.warned", extra={"action_id": action_id, "code": code})
        # 再生が首を動かしたので、次の向きは必ず送り直す
        self._pan_deg = None
        self._stop.check()

    async def save(self, visit: Visit) -> None:
        self._early = self._early or visit.reason == "low_battery"
        # 確定した後に知らせる。受け取った端末が、すぐに記録を読めるようにする
        if not await self._parts.recorder.add_visit(self.run_id, visit):
            self._on_visit("not_saved")
        else:
            self._on_visit("reached" if visit.reason is None else "unreached")

    def entered(self, state: State, progress: Progress) -> None:
        self._progress = progress
        logger.info(
            "patrol.state",
            extra={
                "state": state.value,
                "waypoint": progress.waypoint_name,
                "at_mono_ns": time.monotonic_ns(),
            },
        )


def take_photo(camera: Camera) -> bytes:
    return encode_jpeg(camera.capture(color=True).image)
