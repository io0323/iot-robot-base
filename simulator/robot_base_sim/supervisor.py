"""本体の3プロセスを起動し、落ちたら再起動する。実機の systemd の代わり。"""

import asyncio
import contextlib
import logging
import os
import signal
import sys
import time
from dataclasses import asdict, dataclass
from pathlib import Path

from robot_base_common import jsonlog
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer

from . import faults

logger = logging.getLogger(__name__)

STOP_TIMEOUT_S = 3.0
API_ONLY = ("ROBOT_BASE_DEV_TOKEN", "ROBOT_BASE_PAIRING_SECRET_FILE")


@dataclass(frozen=True)
class Service:
    """設計書の「起動の設定」と同じ、再起動までの時間と監視の時間。"""

    name: str
    command: tuple[str, ...]
    restart_after_s: float
    watchdog_s: float


SERVICES = (
    Service("motiond", ("robot-base-motiond",), restart_after_s=0.2, watchdog_s=1),
    Service("behavior", (sys.executable, "-m", "robot_base_behavior"), 1, 10),
    Service("api", (sys.executable, "-m", "robot_base_api"), 1, 10),
)


@dataclass(frozen=True)
class Signaled:
    """信号を送る直前と直後の時刻。

    頼んだ時刻から測ると、頼みが届くまでの遅れが、本体の遅れに見える。
    """

    before_ns: int
    after_ns: int


class Unit:
    def __init__(self, service: Service) -> None:
        self.service = service
        self._process: asyncio.subprocess.Process | None = None

    async def run(self) -> None:
        name = self.service.name
        while True:
            # トークンと秘密の値を使うのは api だけ。ほかのプロセスには渡さない
            env = {
                key: value
                for key, value in os.environ.items()
                if name == "api" or key not in API_ONLY
            }
            self._process = await asyncio.create_subprocess_exec(*self.service.command, env=env)
            logger.info("supervisor.started", extra={"service": name, "pid": self._process.pid})
            try:
                code = await self._process.wait()
            except asyncio.CancelledError:
                await self._terminate(self._process)
                raise
            logger.warning("supervisor.exited", extra={"service": name, "code": code})
            await asyncio.sleep(self.service.restart_after_s)

    def kill(self) -> Signaled | None:
        return self._signal(signal.SIGKILL)

    def stop(self) -> Signaled | None:
        """固まらせる。実機と同じく、監視の時間が過ぎたら落として再起動する。"""
        process = self._process
        signaled = self._signal(signal.SIGSTOP)
        if signaled is None:
            return None

        def expire() -> None:
            if self._process is process:
                logger.warning("supervisor.watchdog", extra={"service": self.service.name})
                self.kill()

        asyncio.get_running_loop().call_later(self.service.watchdog_s, expire)
        return signaled

    def _signal(self, number: signal.Signals) -> Signaled | None:
        if self._process is None or self._process.returncode is not None:
            return None
        before_ns = time.monotonic_ns()
        self._process.send_signal(number)
        return Signaled(before_ns, time.monotonic_ns())

    @staticmethod
    async def _terminate(process: asyncio.subprocess.Process) -> None:
        with contextlib.suppress(ProcessLookupError):
            process.send_signal(signal.SIGCONT)
            process.terminate()
            try:
                async with asyncio.timeout(STOP_TIMEOUT_S):
                    await process.wait()
            except TimeoutError:
                process.kill()
                await process.wait()


async def run(socket: Path) -> None:
    units = {service.name: Unit(service) for service in SERVICES}

    async def receive(peer: IpcPeer, message: Message) -> None:
        try:
            fault = faults.parse(str(message.get("command")))
        except faults.FaultError:
            fault = None
        signaled = None
        if isinstance(fault, faults.ProcessFault):
            unit = units[fault.process]
            signaled = unit.stop() if fault.action == "stop" else unit.kill()
            logger.warning(
                "supervisor.fault",
                extra={
                    "action": fault.action,
                    "service": fault.process,
                    "ok": signaled is not None,
                },
            )
        peer.send({"ok": signaled is not None, **(asdict(signaled) if signaled else {})})

    main = asyncio.current_task()
    assert main is not None  # noqa: S101
    for number in (signal.SIGTERM, signal.SIGINT):
        asyncio.get_running_loop().add_signal_handler(number, main.cancel)
    async with asyncio.TaskGroup() as group:
        group.create_task(IpcServer(socket, receive).run())
        for unit in units.values():
            group.create_task(unit.run())


def main() -> None:
    jsonlog.configure("supervisor")
    directory = Path(os.environ.get("ROBOT_BASE_SIM_DIR", "/run/robot-base-sim"))
    with contextlib.suppress(asyncio.CancelledError):
        asyncio.run(run(directory / "supervisor.sock"))


if __name__ == "__main__":
    main()
