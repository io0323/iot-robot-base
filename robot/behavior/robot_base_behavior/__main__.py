import asyncio
import logging
import signal
import sys
from functools import partial
from pathlib import Path

from robot_base_common import jsonlog, photos, service
from robot_base_common.database import DatabaseError

from . import devices, power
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
from .media import LogMedia, Media, ThreadedMedia, open_media
from .mode import ModeManager
from .motion_client import MotionClient
from .patrol.job import Parts
from .patrol.readings import Readings
from .patrol.records import Recorder
from .patrol.service import PatrolService
from .picamera import PiCamera, Picamera2Source
from .store import RobotStore, StoreError
from .video import VideoServer
from .vision import MarkerDetector, Vision

logger = logging.getLogger(__name__)

# 時刻が合ったときに systemd-timesyncd が作る
CLOCK_SYNCED = Path("/run/systemd/timesync/synchronized")
POWEROFF_DIR = Path("/run/robot-base-power")


async def run(settings: config.Settings, store: RobotStore) -> None:
    motion = MotionClient(settings.runtime_dir / "motion.sock")
    modes = ModeManager(motion)
    device: Device
    media: Media
    lens_position = None
    if settings.sim_dir is not None:
        device = SimCamera(settings.sim_dir / "camera.sock")
        media = LogMedia()
    else:
        parts_settings = devices.load(settings.config_file)
        media = open_media(parts_settings)
        if (camera_settings := parts_settings.camera) is None:
            device = MissingCamera()
        else:
            device = PiCamera(lambda: Picamera2Source(camera_settings))
            lens_position = camera_settings.lens_position
    actions = ActionService(store, motion, ThreadedMedia(media), settings.limits)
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
    calibration = calibrate(settings.camera_file, lens_position)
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
        group.create_task(service.keep_alive())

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
        group.create_task(
            power.watch(
                parts.readings.battery_v,
                lambda: patrol.progress is not None,
                control.powering_off,
                power.simulated_poweroff
                if settings.sim_dir is not None
                else partial(power.request_poweroff, POWEROFF_DIR),
            )
        )


def calibrate(path: Path, lens_position: float | None) -> Calibration | None:
    """lens_position は、今のカメラのピントの位置。シミュレーターでは None。"""
    try:
        calibration = load_calibration(path)
        if calibration.lens_position != lens_position:
            # ピントが違うと、距離の計算がずれる。シミュレーターの値も、ここで断る
            raise CameraError("calibrated at another lens position")
        return calibration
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
