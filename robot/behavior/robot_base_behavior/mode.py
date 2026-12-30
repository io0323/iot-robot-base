"""動作モード。遷移を行うのは ModeManager だけにする。"""

import asyncio
import logging
import time
from collections.abc import Awaitable, Callable, Coroutine
from typing import Any, Protocol

from robot_base_common.constants import Drive
from robot_base_common.messages import ErrorCode, FinishCode, ModeName, Reply, Telemetry

logger = logging.getLogger(__name__)

STOP_INTERVAL_S = Drive.MIN_INTERVAL_MS / 1000


class Motion(Protocol):
    """ModeManager が使う、motiond とのやり取り。"""

    @property
    def telemetry(self) -> Telemetry | None: ...

    def send_beat(self, mode: ModeName) -> None: ...

    def send_velocity(
        self, linear_mps: float, angular_rps: float, expires_mono_ns: int
    ) -> None: ...

    def send_head(self, pan_deg: float, tilt_deg: float) -> None: ...


class Job[C](Protocol):
    """自分で進んで終わる動作。終わったら IDLE に戻る。C は終わり方。"""

    async def run(self) -> C: ...

    def interrupt(self, code: FinishCode) -> None: ...

    def observe(self) -> None: ...


class ModeManager:
    def __init__(self, motion: Motion) -> None:
        self._motion = motion
        self._mode: ModeName = "BOOT"
        self._lock = asyncio.Lock()
        # 終了の処理を始めたら、IDLE になるまで新しい指令を使わない
        self._ending = False
        self._job: Job[Any] | None = None
        self._job_ended = asyncio.Event()

    @property
    def mode(self) -> ModeName:
        return self._mode

    def finish_self_check(self) -> None:
        if self._mode != "BOOT":
            raise RuntimeError(f"self check finished in {self._mode}")
        self._change("IDLE")

    async def start(self, mode: str) -> ErrorCode | None:
        async with self._lock:
            # アクションと巡回は start_job で始める
            if mode != "MANUAL" or self._mode != "IDLE":
                return "INVALID_STATE"
            if not self._safe():
                return "SAFETY_NOT_OK"
            self._ending = False
            self._change("MANUAL")
            return None

    async def start_job[C](
        self,
        mode: ModeName,
        prepare: Callable[[], Awaitable[Job[C] | Reply]],
        spawn: Callable[[Coroutine[None, None, None]], object],
        on_finish: Callable[[C], None],
    ) -> Reply:
        """始めたら、終わりを待たずに返す。on_finish は IDLE に戻った後に呼ぶ。"""
        async with self._lock:
            if self._mode != "IDLE":
                return Reply("INVALID_STATE", f"the mode is {self._mode}")
            if not self._safe():
                return Reply("SAFETY_NOT_OK", "the robot is stopped")
            job = await prepare()
            if isinstance(job, Reply):
                return job
            # 定義を読んでいる間に、止まる理由ができたかもしれない
            if not self._safe():
                return Reply("SAFETY_NOT_OK", "the robot is stopped")
            self._job = job
            self._job_ended.clear()
            self._change(mode)
            spawn(self._run_job(job, on_finish))
            return Reply()

    async def _run_job[C](self, job: Job[C], on_finish: Callable[[C], None]) -> None:
        # 想定外の例外は止めずに伝え、プロセスごと落とす。motiond が BEHAVIOR_LOST で止める
        code = await job.run()
        self._job = None
        logger.info("mode.left", extra={"mode": self._mode, "why": code})
        self._change("IDLE")
        on_finish(code)
        self._job_ended.set()

    async def stop(self, keep_patrol: bool = False) -> ErrorCode | None:
        """速度0を送り、止まるのを待ってから IDLE に戻る。keep_patrol なら、巡回だけは続ける。"""
        async with self._lock:
            if keep_patrol and self._mode == "PATROL":
                return None
            if self._job is not None:
                self._job.interrupt("cancelled")
                await self._job_ended.wait()
                return None
            if self._mode != "MANUAL":
                return "INVALID_STATE"
            self._ending = True
            deadline = time.monotonic() + Drive.STOP_WAIT_MS / 1000
            while self._mode == "MANUAL" and time.monotonic() < deadline:
                # 途切れさせると、自分で終えたのに COMM_LOST になる
                expires_mono_ns = time.monotonic_ns() + Drive.TTL_MAX_MS * 1_000_000
                self._motion.send_velocity(0.0, 0.0, expires_mono_ns)
                await asyncio.sleep(STOP_INTERVAL_S)
                telemetry = self._motion.telemetry
                speed_mps = telemetry.speed_mps if telemetry else None
                if speed_mps is not None and abs(speed_mps) < Drive.STOP_SPEED_MPS:
                    break
            self._leave("stopped")
            return None

    def drive(self, linear_mps: float, angular_rps: float, expires_mono_ns: int) -> None:
        if self._accepts() and expires_mono_ns > time.monotonic_ns():
            self._motion.send_velocity(linear_mps, angular_rps, expires_mono_ns)

    def head(self, pan_deg: float, tilt_deg: float) -> None:
        if self._accepts():
            self._motion.send_head(pan_deg, tilt_deg)

    def check_safety(self) -> None:
        """安全状態が OK でないか、分からなければ、すぐに終える。"""
        if self._job is not None:
            self._job.observe()
        if not self._safe():
            self._leave("safety")

    def controller_disconnected(self) -> None:
        """操縦権を持つ接続が切れた。操縦は、motiond の COMM_LOST に任せる。"""
        if self._job is not None:
            self._job.interrupt("disconnected")

    async def controller_lost(self) -> None:
        """robot-api との接続が切れた。止めるのは motiond の COMM_LOST に任せる。"""
        self.controller_disconnected()
        if self._mode != "MANUAL":
            return
        # ここで速度0を送ると、通信断が正常な終了に見えてしまう
        self._ending = True
        await asyncio.sleep(Drive.STOP_WAIT_MS / 1000)
        if self._ending:
            self._leave("disconnected")

    def _accepts(self) -> bool:
        return self._mode == "MANUAL" and not self._ending

    def _safe(self) -> bool:
        telemetry = self._motion.telemetry
        return telemetry is not None and telemetry.safety == "OK"

    def _leave(self, why: str) -> None:
        if self._mode == "MANUAL":
            logger.info("mode.left", extra={"mode": self._mode, "why": why})
            self._ending = False
            self._change("IDLE")

    def _change(self, mode: ModeName) -> None:
        logger.info("mode.changed", extra={"mode": mode})
        self._mode = mode
        # 周期を待つと、motiond が前のモードのまま指令を捨てる
        self._motion.send_beat(mode)
