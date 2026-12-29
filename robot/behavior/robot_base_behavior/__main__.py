import asyncio
import logging
import os
import signal
from pathlib import Path

from robot_base_common import jsonlog

from .control_server import ControlServer
from .mode import ModeManager
from .motion_client import MotionClient

logger = logging.getLogger(__name__)


async def run(runtime_dir: Path) -> None:
    motion = MotionClient(runtime_dir / "motion.sock")
    modes = ModeManager(motion)
    control = ControlServer(runtime_dir / "control.sock", modes, motion)

    def ready() -> None:
        # P1 の自己診断は、受付を始められたことだけ。カメラなどは使うフェーズで足す
        modes.finish_self_check()
        logger.info("behavior.ready")

    main = asyncio.current_task()
    assert main is not None  # noqa: S101
    for number in (signal.SIGTERM, signal.SIGINT):
        asyncio.get_running_loop().add_signal_handler(number, main.cancel)
    async with asyncio.TaskGroup() as group:
        group.create_task(motion.run(lambda: modes.mode, modes.check_safety))
        group.create_task(control.run(ready))


def main() -> None:
    jsonlog.configure("behavior")
    try:
        asyncio.run(run(Path(os.environ.get("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base"))))
    except asyncio.CancelledError:
        logger.info("behavior.stopped")


if __name__ == "__main__":
    main()
