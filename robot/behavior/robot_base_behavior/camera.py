"""カメラからの取り出しと、JPEG の書き出し。待つ処理なので、必ず専用のスレッドから呼ぶ。"""

import contextlib
import json
import socket
import threading
import time
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated, Any, Protocol

import cv2
import numpy as np
from numpy.typing import NDArray
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from robot_base_common.constants import Video
from robot_base_common.framing import HEADER_BYTES, Message, encode, parse_object

TIMEOUT_S = 1.0
JPEG_QUALITY = 85
VIDEO_WAIT_S = 1 / Video.FPS

type Image = NDArray[np.uint8]


class CameraError(Exception):
    """1枚を取り出せなかった。"""


@dataclass(frozen=True)
class Frame:
    # 撮影した時刻。取り出しにかかった時間を、首の角度のずれにしない
    at_ns: int
    image: Image


class Camera(Protocol):
    def capture(self, color: bool = False) -> Frame:
        """今の1枚。color でなければ、明るさだけの画像。"""
        ...


class Device(Camera, Protocol):
    """カメラそのもの。"""

    def video(self) -> Frame:
        """配信用の、小さい今の1枚。"""
        ...


class SharedCamera:
    """1つのカメラを分け合う。認識と撮影が使っている間は、映像の1枚を諦める。"""

    def __init__(self, device: Device) -> None:
        self._device = device
        self._changed = threading.Condition()
        self._urgent = 0

    def capture(self, color: bool = False) -> Frame:
        with self._changed:
            self._urgent += 1
        try:
            return self._device.capture(color)
        finally:
            with self._changed:
                self._urgent -= 1
                self._changed.notify_all()

    def video(self) -> Frame | None:
        with self._changed:
            if not self._changed.wait_for(lambda: self._urgent == 0, VIDEO_WAIT_S):
                return None
        return self._device.video()


class Calibration(BaseModel):
    """camera.json。校正で求めた値。"""

    model_config = ConfigDict(strict=True, extra="ignore", allow_inf_nan=False, frozen=True)

    width: Annotated[int, Field(gt=0)]
    height: Annotated[int, Field(gt=0)]
    fx: Annotated[float, Field(gt=0)]
    fy: Annotated[float, Field(gt=0)]
    cx: float
    cy: float
    distortion: Annotated[list[float], Field(min_length=5, max_length=5)]
    # 校正したときのピントの位置。仮想のカメラにはない
    lens_position: float | None = None


def load_calibration(path: Path) -> Calibration:
    """読めなければ CameraError。値のないまま、仮の値で距離を計算しない。"""
    try:
        return Calibration.model_validate(json.loads(path.read_text(encoding="utf-8")))
    except (OSError, ValueError, ValidationError) as error:
        raise CameraError(f"cannot read {path}: {error!r}") from error


class MissingCamera:
    """カメラの設定が使えないとき。巡回を始められない。"""

    def capture(self, color: bool = False) -> Frame:
        raise CameraError("no camera")

    def video(self) -> Frame:
        raise CameraError("no camera")


class SimCamera:
    """仮想の部屋のカメラ。1枚ごとにつなぐので、部屋が落ちても次から戻る。"""

    def __init__(self, path: Path) -> None:
        self._path = path

    def capture(self, color: bool = False) -> Frame:
        return self._ask({"color": color}, color)

    def video(self) -> Frame:
        return self._ask({"color": True, "video": True}, True)

    def _ask(self, request: Message, color: bool) -> Frame:
        try:
            with self._connect() as connection:
                connection.sendall(encode(request))
                length = int.from_bytes(_read(connection, HEADER_BYTES), "big")
                header = parse_object(bytes(_read(connection, length)))
                shape = [header["height"], header["width"], header["channels"]]
                pixels = _read(connection, shape[0] * shape[1] * shape[2])
                image = np.frombuffer(pixels, np.uint8).reshape(shape if color else shape[:2])
                return Frame(int(header["at_ns"]), image)
        except (OSError, ValueError, KeyError, TypeError) as error:
            raise CameraError(repr(error)) from error

    @contextlib.contextmanager
    def _connect(self) -> Iterator[socket.socket]:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
            connection.settimeout(TIMEOUT_S)
            connection.connect(str(self._path))
            yield connection


def _read(connection: socket.socket, size: int) -> bytearray:
    data = bytearray(size)
    view = memoryview(data)
    deadline = time.monotonic() + TIMEOUT_S
    while view:
        count = connection.recv_into(view)
        if count == 0:
            raise ConnectionError("closed inside a frame")
        if time.monotonic() > deadline:
            raise TimeoutError("too slow")
        view = view[count:]
    return data


def encode_jpeg(image: Image, quality: int = JPEG_QUALITY) -> bytes:
    options: list[Any] = [cv2.IMWRITE_JPEG_QUALITY, quality]
    ok, data = cv2.imencode(".jpg", image, options)
    if not ok:
        raise CameraError("cannot encode a photo")
    return data.tobytes()
