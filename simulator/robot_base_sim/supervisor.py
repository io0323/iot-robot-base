"""本体の3プロセスを起動し、落ちたら再起動する。実機の systemd の代わり。"""

import asyncio
import contextlib
import logging
import os
import signal
import sys
from dataclasses import dataclass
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

    def kill(self) -> bool:
        return self._signal(signal.SIGKILL)

    def stop(self) -> bool:
        """固まらせる。実機と同じく、監視の時間が過ぎたら落として再起動する。"""
        process = self._process
        if not self._signal(signal.SIGSTOP):
            return False

        def expire() -> None:
            if self._process is process:
                logger.warning("supervisor.watchdog", extra={"service": self.service.name})
                self.kill()

        asyncio.get_running_loop().call_later(self.service.watchdog_s, expire)
        return True

    def _signal(self, number: signal.Signals) -> bool:
        if self._process is None or self._process.returncode is not None:
            return False
        self._process.send_signal(number)
        return True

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
        ok = False
        if isinstance(fault, faults.ProcessFault):
            unit = units[fault.process]
            ok = unit.stop() if fault.action == "stop" else unit.kill()
            logger.warning(
                "supervisor.fault",
                extra={"action": fault.action, "service": fault.process, "ok": ok},
            )
        peer.send({"ok": ok})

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
