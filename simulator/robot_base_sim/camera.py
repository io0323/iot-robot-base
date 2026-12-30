"""首のカメラから見た部屋を描く。

カメラは、首の左右の軸の真上、車体の中心にある。壁は塗りつぶし、マーカーは細かく描いてから縮める。
ぶれ、レンズのゆがみ、照明のむらは描かない。
"""

import asyncio
import logging
import math
import os
from collections.abc import Callable
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
from functools import cache
from multiprocessing import get_context
from pathlib import Path
from typing import Any

import cv2
import numpy as np
from numpy.typing import NDArray
from robot_base_common.constants import Patrol, Video
from robot_base_common.framing import FramingError, encode, read_message

from .scene import Marker, Segment

logger = logging.getLogger(__name__)

WIDTH, HEIGHT = 1280, 960
# 3 m 先の 10 cm が、設計書のとおりおよそ 40 ピクセルになる焦点距離
FOCAL_PX = 1200.0

CAMERA_HEIGHT_M = 0.20
WALL_HEIGHT_M = 2.4
NEAR_M = 0.05
STRIP_M = 0.25
FLOOR, CEILING = (92, 100, 108), (212, 216, 218)
NOISE = 3.0

# 枠を含めて6マス。外側に、検出に要る白い余白を1マスずつ付ける
MODULES = 6
PLATE_MODULES = MODULES + 2
MODULE_PX = 40
PLATE_PX = PLATE_MODULES * MODULE_PX
PLATE_M = Patrol.MARKER_SIDE_M * PLATE_MODULES / MODULES
SUPERSAMPLE = 4
OCCLUSION_SLICES = 16

type Image = NDArray[np.uint8]
type Floats = NDArray[np.float64]


@dataclass(frozen=True)
class View:
    at_ns: int
    x_m: float
    y_m: float
    heading_rad: float
    pan_rad: float
    tilt_rad: float
    walls: tuple[Segment, ...]
    markers: tuple[Marker, ...]


@dataclass(frozen=True)
class Lens:
    """画像の大きさ。どの大きさでも、写る範囲は同じ。"""

    width: int
    height: int

    @property
    def focal_px(self) -> float:
        return FOCAL_PX * self.width / WIDTH

    @property
    def center(self) -> tuple[float, float]:
        return (self.width - 1) / 2, (self.height - 1) / 2


FULL = Lens(WIDTH, HEIGHT)
# 縮めるのでなく、はじめから小さく描く。大きく描くと、映像だけで1コアを使い切る
SMALL = Lens(Video.WIDTH_PX, Video.HEIGHT_PX)


def render(view: View, lens: Lens = FULL) -> Image:
    """BGR の画像。"""
    image = np.empty((lens.height, lens.width, 3), np.uint8)
    horizon = round(lens.center[1] + math.tan(view.tilt_rad) * lens.focal_px)
    image[: max(0, horizon)] = CEILING
    image[max(0, horizon) :] = FLOOR
    axes = _axes(view)
    _draw_walls(image, view, axes, lens)
    for marker in view.markers:
        _draw_marker(image, view, axes, marker, lens)
    image = cv2.GaussianBlur(image, (3, 3), 0.6).astype(np.uint8)
    noise = _noise()
    shift = view.at_ns // 1000 % (noise.shape[0] - HEIGHT)
    # 明るさのずれは3色で同じにする
    return cv2.add(image, noise[shift : shift + lens.height, : lens.width], dtype=cv2.CV_8U).astype(
        np.uint8
    )


@cache
def _noise() -> NDArray[np.int16]:
    # 1枚ごとに作ると描くより遅いので、大きめに作って、ずらして使う
    gray = np.random.default_rng(1).normal(0, NOISE, (HEIGHT + 211, WIDTH, 1))
    return np.repeat(gray.round().astype(np.int16), 3, axis=2)


def _axes(view: View) -> Floats:
    """カメラの右、下、前の向き。部屋の座標は、x と y が床、z が上。"""
    yaw = view.heading_rad + view.pan_rad
    cos, sin = math.cos(yaw), math.sin(yaw)
    up, level = math.sin(view.tilt_rad), math.cos(view.tilt_rad)
    return np.array(
        [[sin, -cos, 0.0], [cos * up, sin * up, -level], [cos * level, sin * level, up]]
    )


def _to_camera(view: View, axes: Floats, points: Floats) -> Floats:
    result: Floats = (points - np.array([view.x_m, view.y_m, 0.0])) @ axes.T
    return result


def _project(points: Floats, lens: Lens) -> Floats:
    center_x, center_y = lens.center
    return np.stack(
        [
            points[:, 0] / points[:, 2] * lens.focal_px + center_x,
            points[:, 1] / points[:, 2] * lens.focal_px + center_y,
        ],
        axis=1,
    )


def _clip_near(points: Floats) -> Floats:
    """カメラより後ろへ続く面を、すぐ前で切る。"""
    result = []
    for start, end in zip(points, np.roll(points, -1, axis=0), strict=True):
        if start[2] >= NEAR_M:
            result.append(start)
        if (start[2] >= NEAR_M) != (end[2] >= NEAR_M):
            result.append(start + (end - start) * (NEAR_M - start[2]) / (end[2] - start[2]))
    return np.array(result)


def _draw_walls(image: Image, view: View, axes: Floats, lens: Lens) -> None:
    strips = []
    for number, wall in enumerate(view.walls):
        length = math.hypot(wall.x2_m - wall.x1_m, wall.y2_m - wall.y1_m)
        count = max(1, math.ceil(length / STRIP_M))
        for index in range(count):
            ends = [
                (
                    wall.x1_m + (wall.x2_m - wall.x1_m) * share,
                    wall.y1_m + (wall.y2_m - wall.y1_m) * share,
                )
                for share in (index / count, (index + 1) / count)
            ]
            middle = [(a + b) / 2 for a, b in zip(*ends, strict=True)]
            distance = math.hypot(middle[0] - view.x_m, middle[1] - view.y_m)
            shade = 150 + number * 23 % 60 + index % 2 * 4
            strips.append((distance, ends, shade))
    # 短い帯に分けて遠い順に塗ると、手前の物が奥を隠す
    for _, (start, end), shade in sorted(strips, key=lambda strip: -strip[0]):
        bottom, top = -CAMERA_HEIGHT_M, WALL_HEIGHT_M - CAMERA_HEIGHT_M
        corners = np.array([[*start, bottom], [*end, bottom], [*end, top], [*start, top]])
        visible = _clip_near(_to_camera(view, axes, corners))
        if len(visible) >= 3:
            pixels = np.clip(_project(visible, lens), -30000, 30000).round().astype(np.int32)
            cv2.fillConvexPoly(image, pixels, (shade - 6, shade, shade + 4))


@cache
def _plate(marker_id: int) -> Image:
    dictionary = cv2.aruco.getPredefinedDictionary(cv2.aruco.DICT_4X4_50)
    marker = cv2.aruco.generateImageMarker(dictionary, marker_id, MODULES * MODULE_PX)
    plate = np.full((PLATE_PX, PLATE_PX), 235, np.uint8)
    inner = slice(MODULE_PX, PLATE_PX - MODULE_PX)
    plate[inner, inner] = np.where(marker > 0, 235, 25)
    return plate


def _draw_marker(image: Image, view: View, axes: Floats, marker: Marker, lens: Lens) -> None:
    normal = np.array([math.cos(marker.facing_rad), math.sin(marker.facing_rad), 0.0])
    middle = np.array([marker.x_m, marker.y_m, marker.height_m])
    if (np.array([view.x_m, view.y_m, 0.0]) - middle) @ normal <= 0:
        return  # 裏側からは見えない
    # 正面から見た人の、右と下
    right = np.array([-normal[1], normal[0], 0.0]) * PLATE_M / 2
    down = np.array([0.0, 0.0, -PLATE_M / 2])
    corners = np.array(
        [middle - right - down, middle + right - down, middle + right + down, middle - right + down]
    )
    points = _to_camera(view, axes, corners)
    if points[:, 2].min() < NEAR_M:
        return
    pixels = _project(points, lens)
    low = np.floor(pixels.min(axis=0)).astype(int) - 1
    high = np.ceil(pixels.max(axis=0)).astype(int) + 2
    low, high = np.maximum(low, 0), np.minimum(high, (lens.width, lens.height))
    if (high <= low).any():
        return
    seen = np.zeros((PLATE_PX, PLATE_PX), np.uint8)
    for index in range(OCCLUSION_SLICES):
        point = middle + right * (2 * (index + 0.5) / OCCLUSION_SLICES - 1)
        if _is_visible(view, point):
            width = PLATE_PX // OCCLUSION_SLICES
            seen[:, index * width : (index + 1) * width] = 255
    if not seen.any():
        return
    # 画素の中心が整数になる座標で、4倍の細かさの画像へ写す
    edge = PLATE_PX - 0.5
    source = np.array([[-0.5, -0.5], [edge, -0.5], [edge, edge], [-0.5, edge]], np.float32)
    target = ((pixels - low + 0.5) * SUPERSAMPLE - 0.5).astype(np.float32)
    matrix = cv2.getPerspectiveTransform(source, target)
    size = tuple(int(side) for side in (high - low) * SUPERSAMPLE)
    small = tuple(int(side) for side in high - low)
    layers = []
    for layer in (cv2.bitwise_and(_plate(marker.marker_id), seen), seen):
        large = cv2.warpPerspective(layer, matrix, size, flags=cv2.INTER_LINEAR)
        layers.append(cv2.resize(large, small, interpolation=cv2.INTER_AREA).astype(np.float64))
    plate, mask = (layer[:, :, None] for layer in layers)
    region: Any = np.s_[low[1] : high[1], low[0] : high[0]]
    image[region] = (image[region] * (1 - mask / 255) + plate).round().clip(0, 255)


def _is_visible(view: View, point: Floats) -> bool:
    dx, dy = point[0] - view.x_m, point[1] - view.y_m
    distance = math.hypot(dx, dy)
    cos, sin = dx / distance, dy / distance
    # マーカーを貼った壁そのものは、隠す物に数えない
    return all(wall.hit(view.x_m, view.y_m, cos, sin) > distance - 0.01 for wall in view.walls)


def _prepare() -> None:
    # 描くのに全部のコアを使うと、開発機や CI で、部屋の計算と motiond が遅れる
    cv2.setNumThreads(1)
    os.nice(10)
    _noise()


def _render_bytes(view: View, color: bool, lens: Lens) -> bytes:
    image = render(view, lens)
    return (image if color else cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)).tobytes()


class CameraServer:
    """頼まれるたびに、その瞬間の1枚を返す。

    描くのは別のプロセスにする。同じプロセスで描くと、部屋の計算が遅れ、motiond には
    センサーの故障に見える。
    """

    def __init__(
        self, socket: Path, view: Callable[[], View], works: asyncio.Event | None = None
    ) -> None:
        """works が下りている間は、頼まれても答えない。"""
        self._socket = socket
        self._works = works
        self._view = view
        self.ready = False

    async def run(self) -> None:
        with ProcessPoolExecutor(1, mp_context=get_context("spawn")) as pool:
            loop = asyncio.get_running_loop()
            await loop.run_in_executor(pool, _prepare)
            # 最初の1枚は遅く、本体の待ち時間を超えることがある
            await loop.run_in_executor(pool, _render_bytes, self._view(), True, FULL)

            async def serve(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
                await self._serve(pool, reader, writer)

            self._socket.unlink(missing_ok=True)
            async with await asyncio.start_unix_server(serve, self._socket) as server:
                self.ready = True
                await server.serve_forever()

    async def _serve(
        self,
        pool: ProcessPoolExecutor,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        try:
            while (request := await read_message(reader)) is not None:
                if self._works is not None:
                    await self._works.wait()
                view, color = self._view(), request.get("color") is True
                lens = SMALL if request.get("video") is True else FULL
                loop = asyncio.get_running_loop()
                pixels = await loop.run_in_executor(pool, _render_bytes, view, color, lens)
                channels = 3 if color else 1
                shape = {"width": lens.width, "height": lens.height, "channels": channels}
                writer.write(encode({"at_ns": view.at_ns, **shape}))
                writer.write(pixels)
                await writer.drain()
        except (FramingError, OSError) as error:
            logger.warning("camera.broken", extra={"detail": repr(error)})
        finally:
            writer.close()
