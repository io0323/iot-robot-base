"""1つのアクションの再生。続きからの再開はしない。"""

import logging
import time

from robot_base_common.constants import Action, Drive, Head
from robot_base_common.messages import Allow, FinishCode, Telemetry

from ..braking import DrivingMotion, brake, is_still
from ..interruption import Interrupted, Interruption
from ..media import Media
from .definition import ActionDefinition
from .interpolate import angle_at, latest_index

logger = logging.getLogger(__name__)

SLEEP_ID = "sleep"
PERIOD_NS = Action.TIME_STEP_MS * 1_000_000
RETURN_S = 1.0
CENTER = (0.0, 0.0)
# 首が答えないときに、いつまでも待たない
CENTER_LIMIT_MS = Head.SETTLE_MS + 1500


class Playback:
    """run を1回だけ動かす。止めたいときは interrupt を呼ぶ。"""

    def __init__(
        self,
        definition: ActionDefinition,
        motion: DrivingMotion,
        media: Media,
        head_deg: tuple[float, float] | None,
    ) -> None:
        self._definition = definition
        self._motion = motion
        self._media = media
        self._head = head_deg or CENTER
        self._head_known = head_deg is not None
        self._twist = (0.0, 0.0)
        self._driving = False
        self._stop = Interruption[FinishCode]()
        self._eyes_index: int | None = None
        self._sound_index: int | None = None

    async def run(self) -> FinishCode:
        try:
            if self._definition.moves_head:
                if not self._head_known:
                    await self._center_head()
                await self._move_head(self._head_at(0), Head.MAX_DPS)
            await self._perform()
            if self._driving:
                await self._settle()
            if self._definition.id != SLEEP_ID:
                if self._definition.moves_head:
                    await self._return_head()
                self._media.show_eyes("normal")
            self._stop.check()
            return "completed"
        except Interrupted:
            assert self._stop.code is not None  # noqa: S101
            self._media.stop_sound()
            self._media.show_eyes("normal")
            # 首は、次の目標を送らないことで止まる。安全停止では motiond が今の角度に固定する
            if self._driving:
                await brake(self._motion, "ACTION")
            return self._stop.code

    def interrupt(self, code: FinishCode) -> None:
        """すぐに終わりの処理へ移る。最初の理由だけを残す。"""
        self._stop.request(code)

    def observe(self) -> None:
        """計測値が変わるたびに、続けてよいかを調べる。分からなければ続けない。"""
        telemetry = self._motion.telemetry
        if telemetry is None or telemetry.safety != "OK":
            self.interrupt("safety_stop")
        elif _is_blocked(telemetry.allow, *self._twist):
            self.interrupt("blocked")

    def _head_at(self, t_ms: float) -> tuple[float, float]:
        tracks = self._definition.tracks
        pan_deg, tilt_deg = self._head
        return (
            angle_at(tracks.pan, t_ms) if tracks.pan else pan_deg,
            angle_at(tracks.tilt, t_ms) if tracks.tilt else tilt_deg,
        )

    async def _perform(self) -> None:
        started_ns = time.monotonic_ns()
        logger.info(
            "action.performing",
            extra={"action_id": self._definition.id, "at_mono_ns": started_ns},
        )
        duration_ns = self._definition.duration_ms * 1_000_000
        elapsed_ns = 0
        while elapsed_ns < duration_ns:
            self._step(elapsed_ns / 1e6)
            # 遅れたときは、過ぎた周を飛ばす
            next_ns = (elapsed_ns // PERIOD_NS + 1) * PERIOD_NS
            await self._stop.wait_until(started_ns + min(next_ns, duration_ns))
            elapsed_ns = time.monotonic_ns() - started_ns
        self._step(self._definition.duration_ms)

    def _step(self, t_ms: float) -> None:
        # 始まる前に止められていたら、最初の指令も送らない
        self._stop.check()
        tracks = self._definition.tracks
        if tracks.drive is not None:
            index = latest_index(tracks.drive, t_ms)
            point = None if index is None else tracks.drive[index]
            self._drive(*((point.linear_mps, point.angular_rps) if point else (0.0, 0.0)))
        if self._definition.moves_head:
            self._send_head(self._head_at(t_ms))
        if tracks.eyes is not None:
            index = latest_index(tracks.eyes, t_ms)
            if index is not None and index != self._eyes_index:
                self._eyes_index = index
                self._media.show_eyes(tracks.eyes[index].pattern)
        if tracks.sound is not None:
            index = latest_index(tracks.sound, t_ms)
            if index is not None and index != self._sound_index:
                self._sound_index = index
                self._media.play_sound(tracks.sound[index].clip)

    def _drive(self, linear_mps: float, angular_rps: float) -> None:
        self._twist = (linear_mps, angular_rps)
        # 許可のない向きの指令は、一度も送らない
        self.observe()
        self._stop.check()
        self._driving = True
        self._send_velocity(linear_mps, angular_rps)

    def _send_velocity(self, linear_mps: float, angular_rps: float) -> None:
        expires_mono_ns = time.monotonic_ns() + Drive.TTL_MAX_MS * 1_000_000
        self._motion.send_velocity(linear_mps, angular_rps, expires_mono_ns, "ACTION")

    def _send_head(self, head_deg: tuple[float, float]) -> None:
        self._head = head_deg
        self._motion.send_head(*head_deg)

    async def _center_head(self) -> None:
        """起動してから初めて首を動かすとき。motiond が中央に合わせ、落ち着くまで待つ。"""
        deadline_ns = time.monotonic_ns() + CENTER_LIMIT_MS * 1_000_000
        while (now_ns := time.monotonic_ns()) < deadline_ns:
            self._send_head(CENTER)
            await self._stop.wait_until(now_ns + PERIOD_NS)
            telemetry = self._motion.telemetry
            if telemetry is not None and telemetry.pan_deg is not None:
                return
        logger.error("action.no_head", extra={"action_id": self._definition.id})
        self.interrupt("blocked")
        self._stop.check()

    async def _return_head(self) -> None:
        distance = max(map(abs, self._head))
        await self._move_head(CENTER, distance / RETURN_S)

    async def _move_head(self, target: tuple[float, float], speed_dps: float) -> None:
        """今の目標から、少しずつ目標を進める。いつ止められても、その場に残る。"""
        start = self._head
        distance = max(abs(target[0] - start[0]), abs(target[1] - start[1]))
        if distance == 0:
            return
        started_ns = time.monotonic_ns()
        duration_ns = distance / speed_dps * 1e9
        elapsed_ns = 0
        while elapsed_ns < duration_ns:
            next_ns = (elapsed_ns // PERIOD_NS + 1) * PERIOD_NS
            await self._stop.wait_until(started_ns + next_ns)
            elapsed_ns = time.monotonic_ns() - started_ns
            share = min(1.0, elapsed_ns / duration_ns)
            self._send_head(
                (
                    start[0] + (target[0] - start[0]) * share,
                    start[1] + (target[1] - start[1]) * share,
                )
            )

    async def _settle(self) -> None:
        """最後まで再生した後の停止。待つ間も中断できる。"""
        self._twist = (0.0, 0.0)
        previous: Telemetry | None = None
        deadline_ns = time.monotonic_ns() + Drive.STOP_WAIT_MS * 1_000_000
        while (now_ns := time.monotonic_ns()) < deadline_ns:
            self._send_velocity(0.0, 0.0)
            await self._stop.wait_until(now_ns + PERIOD_NS)
            telemetry = self._motion.telemetry
            if telemetry is not None and telemetry is not previous:
                if previous is not None and is_still(previous, telemetry):
                    return
                previous = telemetry


def _is_blocked(allow: Allow, linear_mps: float, angular_rps: float) -> bool:
    return (
        (linear_mps > 0 and not allow.forward)
        or (linear_mps < 0 and not allow.backward)
        or (angular_rps != 0 and not allow.rotate)
        # motiond が遅くして走らせると、定義と違う動きになる
        or abs(linear_mps) > allow.limit_mps
    )
