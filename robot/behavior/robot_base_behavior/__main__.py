import asyncio
import logging
import signal
import sys
from pathlib import Path

from robot_base_common import jsonlog, photos
from robot_base_common.database import DatabaseError

from . import settings as config
from .action.service import ActionService
from .camera import (
    Calibration,
    CameraError,
    Device,
    MissingCamera,
    SharedCamera,
    SimCamera,
    load_calibration,
)
from .control_server import ControlServer
from .media import LogMedia, ThreadedMedia
from .mode import ModeManager
from .motion_client import MotionClient
from .patrol.job import Parts
from .patrol.readings import Readings
from .patrol.records import Recorder
from .patrol.service import PatrolService
from .store import RobotStore, StoreError
from .video import VideoServer
from .vision import MarkerDetector, Vision

logger = logging.getLogger(__name__)

# 時刻が合ったときに systemd-timesyncd が作る
CLOCK_SYNCED = Path("/run/systemd/timesync/synchronized")


async def run(settings: config.Settings, store: RobotStore) -> None:
    motion = MotionClient(settings.runtime_dir / "motion.sock")
    modes = ModeManager(motion)
    actions = ActionService(store, motion, ThreadedMedia(LogMedia()), settings.limits)
    device: Device = (
        MissingCamera() if settings.sim_dir is None else SimCamera(settings.sim_dir / "camera.sock")
    )
    camera = SharedCamera(device)
    video = VideoServer(settings.runtime_dir / "video.sock", camera)
    recorder = Recorder(
        store,
        photos.directory(settings.data_dir),
        # シミュレーターのコンテナには timesyncd がない。時刻は開発機が合わせている
        CLOCK_SYNCED.exists if settings.sim_dir is None else lambda: True,
    )
    parts = Parts(
        motion=motion,
        camera=camera,
        readings=Readings(),
        recorder=recorder,
        limits=settings.limits,
        warning=actions.warning,
    )
    calibration = calibrate(settings.camera_file)
    vision = None
    if calibration is not None:
        vision = Vision(camera, MarkerDetector(calibration), motion.heads)
    patrol = PatrolService(store, parts, vision)
    control = ControlServer(
        settings.runtime_dir / "control.sock", modes, motion, store, actions, patrol
    )

    def changed() -> None:
        patrol.observe()
        modes.check_safety()

    def ready() -> None:
        # P1 の自己診断は、受付を始められたことだけ。カメラなどは使うフェーズで足す
        modes.finish_self_check()
        logger.info("behavior.ready")

    main = asyncio.current_task()
    assert main is not None  # noqa: S101
    for number in (signal.SIGTERM, signal.SIGINT):
        asyncio.get_running_loop().add_signal_handler(number, main.cancel)
    try:
        await recorder.recover()
    except StoreError as error:
        # 前の記録を直せなくても、操縦と緊急停止は使えるようにする
        logger.error("patrol.not_recovered", extra={"detail": str(error)})
    async with asyncio.TaskGroup() as group:
        group.create_task(motion.run(lambda: modes.mode, changed))
        group.create_task(control.run(ready))
        group.create_task(patrol.clean_regularly())
        group.create_task(video.run())


def calibrate(path: Path) -> Calibration | None:
    try:
        return load_calibration(path)
    except CameraError as error:
        logger.warning("camera.not_calibrated", extra={"detail": str(error)})
        return None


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
