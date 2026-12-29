"""1つのアクションの再生。続きからの再開はしない。"""

import asyncio
import contextlib
import logging
import time
from typing import Protocol

from robot_base_common.constants import Action, Drive, Head
from robot_base_common.messages import Allow, FinishCode, Source, Telemetry

from ..media import Media
from .definition import ActionDefinition
from .interpolate import angle_at, latest_index

logger = logging.getLogger(__name__)

SLEEP_ID = "sleep"
PERIOD_NS = Action.TIME_STEP_MS * 1_000_000
RETURN_S = 1.0
# 旋回では speed_mps が 0 のままなので、向きの変化でも止まったことを確かめる
STILL_YAW_DEG = 0.5


class PlayerMotion(Protocol):
    @property
    def telemetry(self) -> Telemetry | None: ...

    def send_velocity(
        self,
        linear_mps: float,
        angular_rps: float,
        expires_mono_ns: int,
        source: Source = "MANUAL",
    ) -> None: ...

    def send_head(self, pan_deg: float, tilt_deg: float) -> None: ...


class _Interrupted(Exception):
    pass


class Playback:
    """run を1回だけ動かす。止めたいときは interrupt を呼ぶ。"""

    def __init__(
        self,
        definition: ActionDefinition,
        motion: PlayerMotion,
        media: Media,
        head_deg: tuple[float, float] | None,
    ) -> None:
        if definition.moves_head and head_deg is None:
            raise ValueError("the head angle is unknown")
        self._definition = definition
        self._motion = motion
        self._media = media
        self._head = head_deg or (0.0, 0.0)
        self._twist = (0.0, 0.0)
        self._driving = False
        self._code: FinishCode | None = None
        self._interrupted = asyncio.Event()
        self._eyes_index: int | None = None
        self._sound_index: int | None = None

    async def run(self) -> FinishCode:
        try:
            if self._definition.moves_head:
                await self._move_head(self._head_at(0), Head.MAX_DPS)
            await self._perform()
            if self._driving:
                await self._brake(interruptible=True)
            if self._definition.id != SLEEP_ID:
                if self._definition.moves_head:
                    await self._return_head()
                self._media.show_eyes("normal")
            self._raise_if_interrupted()
            return "completed"
        except _Interrupted:
            assert self._code is not None  # noqa: S101
            self._media.stop_sound()
            self._media.show_eyes("normal")
            # 首は、次の目標を送らないことで止まる。安全停止では motiond が今の角度に固定する
            if self._driving:
                await self._brake(interruptible=False)
            return self._code

    def interrupt(self, code: FinishCode) -> None:
        """すぐに終わりの処理へ移る。最初の理由だけを残す。"""
        if self._code is None:
            self._code = code
            self._interrupted.set()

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
            await self._wait_until(started_ns + min(next_ns, duration_ns))
            elapsed_ns = time.monotonic_ns() - started_ns
        self._step(self._definition.duration_ms)

    def _step(self, t_ms: float) -> None:
        # 始まる前に止められていたら、最初の指令も送らない
        self._raise_if_interrupted()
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
        self._raise_if_interrupted()
        self._driving = True
        self._send_velocity(linear_mps, angular_rps)

    def _send_velocity(self, linear_mps: float, angular_rps: float) -> None:
        expires_mono_ns = time.monotonic_ns() + Drive.TTL_MAX_MS * 1_000_000
        self._motion.send_velocity(linear_mps, angular_rps, expires_mono_ns, "ACTION")

    def _send_head(self, head_deg: tuple[float, float]) -> None:
        self._head = head_deg
        self._motion.send_head(*head_deg)

    async def _return_head(self) -> None:
        distance = max(map(abs, self._head))
        await self._move_head((0.0, 0.0), distance / RETURN_S)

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
            await self._wait_until(started_ns + next_ns)
            elapsed_ns = time.monotonic_ns() - started_ns
            share = min(1.0, elapsed_ns / duration_ns)
            self._send_head(
                (
                    start[0] + (target[0] - start[0]) * share,
                    start[1] + (target[1] - start[1]) * share,
                )
            )

    async def _brake(self, interruptible: bool) -> None:
        """速度0を送り、止まるのを最長1秒待つ。"""
        self._twist = (0.0, 0.0)
        previous: Telemetry | None = None
        deadline_ns = time.monotonic_ns() + Drive.STOP_WAIT_MS * 1_000_000
        while (now_ns := time.monotonic_ns()) < deadline_ns:
            self._send_velocity(0.0, 0.0)
            if interruptible:
                await self._wait_until(now_ns + PERIOD_NS)
            else:
                await asyncio.sleep(PERIOD_NS / 1e9)
            telemetry = self._motion.telemetry
            if telemetry is not None and telemetry is not previous:
                if previous is not None and _is_still(previous, telemetry):
                    return
                previous = telemetry

    async def _wait_until(self, at_ns: int) -> None:
        while True:
            self._raise_if_interrupted()
            remaining_ns = at_ns - time.monotonic_ns()
            if remaining_ns <= 0:
                return
            with contextlib.suppress(TimeoutError):
                async with asyncio.timeout(remaining_ns / 1e9):
                    await self._interrupted.wait()

    def _raise_if_interrupted(self) -> None:
        if self._code is not None:
            raise _Interrupted


def _is_blocked(allow: Allow, linear_mps: float, angular_rps: float) -> bool:
    return (
        (linear_mps > 0 and not allow.forward)
        or (linear_mps < 0 and not allow.backward)
        or (angular_rps != 0 and not allow.rotate)
        # motiond が遅くして走らせると、定義と違う動きになる
        or abs(linear_mps) > allow.limit_mps
    )


def _is_still(previous: Telemetry, latest: Telemetry) -> bool:
    if latest.speed_mps is None or latest.yaw_deg is None or previous.yaw_deg is None:
        return False
    turned_deg = abs((latest.yaw_deg - previous.yaw_deg + 180) % 360 - 180)
    return abs(latest.speed_mps) < Drive.STOP_SPEED_MPS and turned_deg < STILL_YAW_DEG
