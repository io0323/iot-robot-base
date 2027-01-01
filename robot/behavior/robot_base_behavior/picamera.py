"""Raspberry Pi のカメラ。1つのスレッドだけが触り、固まっても使う側を待たせ続けない。"""

import importlib
import logging
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any, Literal, Protocol

import cv2
import numpy as np
from robot_base_common.constants import Video

from .camera import TIMEOUT_S, CameraError, Frame, Image
from .devices import CameraSettings

logger = logging.getLogger(__name__)

WIDTH_PX, HEIGHT_PX = 1280, 960
# 縦を全部使う読み出し方。小さい読み出し方では、画角が狭くなる
SENSOR_SIZE = (2304, 1296)
FRAME_US = 33_333
REOPEN_S = 5.0
# これより古いか未来なら、時計の基準が違う
MAX_AGE_NS = 2_000_000_000

type Stream = Literal["main", "lores"]
SIZES: dict[Stream, tuple[int, int]] = {
    "main": (WIDTH_PX, HEIGHT_PX),
    "lores": (Video.WIDTH_PX, Video.HEIGHT_PX),
}


@dataclass(frozen=True)
class Shot:
    """同じ瞬間の画像。頼まれた大きさだけを持つ。中身は YUV420。"""

    at_ns: int
    images: dict[Stream, Image]


class Source(Protocol):
    def take(self, streams: frozenset[Stream]) -> Shot: ...

    def close(self) -> None: ...


class PiCamera:
    """開けない、外れた、固まった、のどれでも、CameraError にして後で開き直す。"""

    def __init__(
        self,
        open_source: Callable[[], Source],
        timeout_s: float = TIMEOUT_S,
        reopen_s: float = REOPEN_S,
    ) -> None:
        self._open = open_source
        self._timeout_s = timeout_s
        self._reopen_s = reopen_s
        self._changed = threading.Condition()
        self._wanted: set[Stream] = set()
        self._served: dict[Stream, int] = {"main": 0, "lores": 0}
        self._latest: dict[Stream, tuple[int, Image]] = {}
        self._error: str | None = None
        # 固まったカメラを待って、プロセスが終われなくなるのを防ぐ
        threading.Thread(target=self._work, name="camera", daemon=True).start()

    def capture(self, color: bool = False) -> Frame:
        at_ns, image = self._take("main")
        if not color:
            return Frame(at_ns, image[:HEIGHT_PX])
        return Frame(at_ns, _to_bgr(image))

    def video(self) -> Frame:
        at_ns, image = self._take("lores")
        return Frame(at_ns, _to_bgr(image))

    def _take(self, stream: Stream) -> tuple[int, Image]:
        with self._changed:
            before = self._served[stream]
            self._wanted.add(stream)
            self._changed.notify_all()
            # 同じ1枚を2回返すと、認識が「続けて見えた」と取り違える
            self._changed.wait_for(
                lambda: self._served[stream] > before or self._error is not None,
                self._timeout_s,
            )
            if self._served[stream] > before:
                return self._latest[stream]
            raise CameraError(self._error or "the camera does not answer")

    # --- 専用のスレッド ---

    def _work(self) -> None:
        while True:
            source = None
            try:
                source = self._open()
                logger.info("camera.opened")
                with self._changed:
                    self._error = None
                while True:
                    self._serve(source)
            except Exception as error:  # noqa: BLE001  Picamera2 の例外の種類は決まっていない
                with self._changed:
                    if self._error is None:
                        logger.error("camera.failed", extra={"detail": repr(error)})
                    self._error = repr(error)
                    self._wanted.clear()
                    self._changed.notify_all()
            if source is not None:
                try:
                    source.close()
                except Exception as error:  # noqa: BLE001
                    logger.warning("camera.not_closed", extra={"detail": repr(error)})
            time.sleep(self._reopen_s)

    def _serve(self, source: Source) -> None:
        with self._changed:
            self._changed.wait_for(lambda: bool(self._wanted))
            wanted = frozenset(self._wanted)
        shot = source.take(wanted)
        for name in wanted:
            width, height = SIZES[name]
            if shot.images[name].shape != (height * 3 // 2, width):
                raise CameraError(f"{name} is {shot.images[name].shape}")
        with self._changed:
            for name in wanted:
                self._latest[name] = (shot.at_ns, shot.images[name])
                self._served[name] += 1
                # 撮っている間に頼んだ相手にも、この1枚で足りる
                self._wanted.discard(name)
            self._changed.notify_all()


def _to_bgr(image: Image) -> Image:
    return np.asarray(cv2.cvtColor(image, cv2.COLOR_YUV2BGR_I420), np.uint8)


def to_monotonic(sensor_ns: int, boot_ns: int, mono_ns: int) -> int:
    """libcamera の時刻（CLOCK_BOOTTIME）を、首の角度の記録と同じ単調時計にそろえる。

    2つは、OS が休止した時間だけずれる。違う時計だったら、使わずに断る。
    """
    at_ns = sensor_ns - (boot_ns - mono_ns)
    if not 0 <= mono_ns - at_ns <= MAX_AGE_NS:
        raise CameraError(f"the time of the image is off by {(mono_ns - at_ns) / 1e9:.3f} s")
    return at_ns


def cap_exposure(tuning: dict[str, Any], max_us: int) -> None:
    """自動露出の時間に上限をかける。足りない明るさは、感度を上げて補わせる。"""
    capped = False
    for algorithm in tuning["algorithms"]:
        agc = algorithm.get("rpi.agc")
        for channel in agc.get("channels", [agc]) if agc else []:
            for mode in channel["exposure_modes"].values():
                mode["shutter"] = [min(shutter, max_us) for shutter in mode["shutter"]]
                capped = True
    if not capped:
        raise CameraError("the tuning file has no exposure modes")


class Picamera2Source:
    def __init__(self, settings: CameraSettings) -> None:
        # OS のパッケージなので、本体にしかない
        libcamera = importlib.import_module("libcamera")
        picamera2 = importlib.import_module("picamera2").Picamera2
        found = picamera2.global_camera_info()
        if not found:
            raise CameraError("no camera")
        tuning = picamera2.load_tuning_file(f"{found[0]['Model']}.json")
        cap_exposure(tuning, settings.exposure_max_us)
        self._max_us = settings.exposure_max_us
        self._warned = False
        self._camera = picamera2(tuning=tuning)
        try:
            flip = int(settings.rotate_180)
            self._camera.configure(
                self._camera.create_video_configuration(
                    main={"size": SIZES["main"], "format": "YUV420"},
                    lores={"size": SIZES["lores"], "format": "YUV420"},
                    sensor={"output_size": SENSOR_SIZE},
                    transform=libcamera.Transform(hflip=flip, vflip=flip),
                    # OpenCV の色の変換と同じ式にそろえる
                    colour_space=libcamera.ColorSpace.Smpte170m(),
                    controls={
                        "FrameDurationLimits": (FRAME_US, FRAME_US),
                        "AfMode": libcamera.controls.AfModeEnum.Manual,
                        "LensPosition": settings.lens_position,
                    },
                )
            )
            self._camera.start()
        except BaseException:
            self._camera.close()
            raise

    def take(self, streams: frozenset[Stream]) -> Shot:
        job = self._camera.capture_request(wait=False)
        try:
            request = self._camera.wait(job, timeout=TIMEOUT_S)
        except TimeoutError:
            # 残った要求があると、閉じられない
            self._camera.cancel_all_and_flush()
            raise
        try:
            metadata = request.get_metadata()
            images = {name: request.make_array(name) for name in streams}
        finally:
            request.release()
        exposure_us = metadata.get("ExposureTime", 0)
        if exposure_us > self._max_us and not self._warned:
            self._warned = True
            logger.warning("camera.exposure_over", extra={"exposure_us": exposure_us})
        clock_boottime = time.CLOCK_BOOTTIME  # type: ignore[attr-defined,unused-ignore]
        boot_ns = time.clock_gettime_ns(clock_boottime)
        at_ns = to_monotonic(metadata["SensorTimestamp"], boot_ns, time.monotonic_ns())
        return Shot(at_ns, images)

    def close(self) -> None:
        self._camera.close()
