import asyncio
import logging
import signal
import sys

from robot_base_common import jsonlog
from robot_base_common.database import DatabaseError

from . import settings as config
from .action.service import ActionService
from .control_server import ControlServer
from .media import LogMedia, ThreadedMedia
from .mode import ModeManager
from .motion_client import MotionClient
from .store import RobotStore

logger = logging.getLogger(__name__)


async def run(settings: config.Settings, store: RobotStore) -> None:
    motion = MotionClient(settings.runtime_dir / "motion.sock")
    modes = ModeManager(motion)
    actions = ActionService(store, motion, ThreadedMedia(LogMedia()), settings.limits)
    control = ControlServer(settings.runtime_dir / "control.sock", modes, motion, store, actions)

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


def main() -> int:
    jsonlog.configure("behavior")
    try:
        settings = config.load()
        store = RobotStore(settings.data_dir / "robot.db")
    except (config.SettingsError, DatabaseError) as error:
        logger.critical("behavior.cannot_start", extra={"detail": str(error)})
        return 1
    try:
        asyncio.run(run(settings, store))
    except asyncio.CancelledError:
        logger.info("behavior.stopped")
    finally:
        store.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
