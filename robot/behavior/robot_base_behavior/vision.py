"""マーカーの検出と、方位と距離の計算。"""

import asyncio
import contextlib
import itertools
import logging
import math
import threading
import time
from collections import deque
from collections.abc import Callable, Collection, Iterator, Mapping
from dataclasses import dataclass
from typing import Any

import cv2
import numpy as np
from robot_base_common.constants import Patrol

from .camera import Calibration, Camera, CameraError, Image

logger = logging.getLogger(__name__)

PERIOD_S = 0.1
MIN_SIDE_PX = 20.0
HEAD_HISTORY = 100
FOUND_IN = 3
FOUND_COUNT = 2


@dataclass(frozen=True)
class Bearing:
    """車体の中心から見た、マーカーの方位（左が正）と、床の上での距離。"""

    bearing_rad: float
    distance_m: float


@dataclass(frozen=True)
class Sighting:
    """1枚を調べた結果。1つも見えなければ、markers は空。"""

    at_ns: int
    markers: Mapping[int, Bearing]


class HeadHistory:
    """首の角度の記録。撮影した時刻に最も近いものを選ぶ。"""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._angles: deque[tuple[int, float, float]] = deque(maxlen=HEAD_HISTORY)

    def add(self, at_ns: int, pan_deg: float | None, tilt_deg: float | None) -> None:
        with self._lock:
            if pan_deg is None or tilt_deg is None:
                # 分からなくなる前の角度を、後の画像に使わない
                self._angles.clear()
            else:
                self._angles.append((at_ns, math.radians(pan_deg), math.radians(tilt_deg)))

    def at(self, at_ns: int) -> tuple[float, float] | None:
        with self._lock:
            # 角度が分かる前に撮った画像は、首が動いている途中かもしれない
            if not self._angles or at_ns < self._angles[0][0]:
                return None
            _, pan_rad, tilt_rad = min(self._angles, key=lambda angle: abs(angle[0] - at_ns))
        return pan_rad, tilt_rad


class MarkerDetector:
    def __init__(self, calibration: Calibration) -> None:
        self._size = (calibration.height, calibration.width)
        self._matrix = np.array(
            [
                [calibration.fx, 0.0, calibration.cx],
                [0.0, calibration.fy, calibration.cy],
                [0.0, 0.0, 1.0],
            ]
        )
        self._distortion = np.array(calibration.distortion)
        parameters = cv2.aruco.DetectorParameters()
        # 3 m 先では1辺が 40 ピクセルしかない。角を1ピクセルより細かく求める
        parameters.cornerRefinementMethod = cv2.aruco.CORNER_REFINE_SUBPIX
        dictionary = cv2.aruco.getPredefinedDictionary(cv2.aruco.DICT_4X4_50)
        self._detector = cv2.aruco.ArucoDetector(dictionary, parameters)
        half = Patrol.MARKER_SIDE_M / 2
        self._corners = np.array(
            [[-half, half, 0.0], [half, half, 0.0], [half, -half, 0.0], [-half, -half, 0.0]]
        )

    def detect(
        self, image: Image, wanted: Collection[int], pan_rad: float, tilt_rad: float
    ) -> dict[int, Bearing]:
        if image.shape != self._size:
            raise CameraError(f"the image is {image.shape}, calibrated for {self._size}")
        found: dict[int, Bearing] = {}
        corners, ids, _ = self._detector.detectMarkers(image)
        if ids is None:
            return found
        for points, marker_id in zip(corners, map(int, ids.flatten()), strict=True):
            square = points.reshape(4, 2)
            sides = np.linalg.norm(square - np.roll(square, 1, axis=0), axis=1)
            # 斜めから見ると横だけが縮むので、長い方で比べる
            if marker_id not in wanted or sides.max() < MIN_SIDE_PX:
                continue
            ok, _, position = cv2.solvePnP(
                self._corners,
                square.astype(np.float64),
                self._matrix,
                self._distortion,
                flags=cv2.SOLVEPNP_IPPE_SQUARE,
            )
            if not ok:
                continue
            bearing = _to_body(position.flatten(), pan_rad, tilt_rad)
            nearest = found.get(marker_id)
            # 同じ番号が2枚写ったら、近い方を使う
            if nearest is None or bearing.distance_m < nearest.distance_m:
                found[marker_id] = bearing
        return found


def _to_body(position: Any, pan_rad: float, tilt_rad: float) -> Bearing:
    """カメラの座標（右、下、前）から、車体の方位と床の上の距離へ。"""
    x_m, y_m, z_m = (float(value) for value in position)
    forward_m = z_m * math.cos(tilt_rad) + y_m * math.sin(tilt_rad)
    angle = math.atan2(-x_m, forward_m) + pan_rad
    return Bearing(math.remainder(angle, math.tau), math.hypot(x_m, forward_m))


class Recognizer:
    """同じ番号が3回中2回見つかったら「発見」とする。"""

    def __init__(self) -> None:
        self._recent: deque[frozenset[int]] = deque(maxlen=FOUND_IN)

    def add(self, sighting: Sighting) -> frozenset[int]:
        self._recent.append(frozenset(sighting.markers))
        return frozenset(
            marker_id
            for marker_id in sighting.markers
            if sum(marker_id in seen for seen in self._recent) >= FOUND_COUNT
        )

    def clear(self) -> None:
        self._recent.clear()


def _report_period(starts: list[float]) -> None:
    """ほかの処理が検出を遅らせていないかを、後から確かめられるようにする。"""
    if len(starts) < 2:
        return
    longest_s = max(after - before for before, after in itertools.pairwise(starts))
    mean_s = (starts[-1] - starts[0]) / (len(starts) - 1)
    logger.info(
        "vision.timing",
        extra={"count": len(starts), "mean_ms": mean_s * 1000, "max_ms": longest_s * 1000},
    )


class Vision:
    """巡回の間だけ、専用のスレッドで毎秒10回調べる。結果は本体のループへ渡す。"""

    def __init__(self, camera: Camera, detector: MarkerDetector, heads: HeadHistory) -> None:
        self._camera = camera
        self._detector = detector
        self._heads = heads

    @contextlib.contextmanager
    def watching(
        self, wanted: Collection[int], on_sighting: Callable[[Sighting], None]
    ) -> Iterator[None]:
        loop = asyncio.get_running_loop()
        ended = threading.Event()

        def deliver(sighting: Sighting) -> None:
            # 終えた後に届いた結果で、次の巡回を動かさない
            if not ended.is_set():
                on_sighting(sighting)

        def work() -> None:
            next_at = time.monotonic()
            starts: list[float] = []
            while not ended.is_set():
                starts.append(time.monotonic())
                sighting = self._look(frozenset(wanted))
                if sighting is not None and not ended.is_set():
                    # ループが先に終わっていたら、渡す相手はいない
                    with contextlib.suppress(RuntimeError):
                        loop.call_soon_threadsafe(deliver, sighting)
                # 遅れた分を、続けて調べて取り戻さない
                next_at = max(next_at + PERIOD_S, time.monotonic())
                ended.wait(next_at - time.monotonic())
            _report_period(starts)

        # 固まったカメラを待って、プロセスが終われなくなるのを防ぐ
        threading.Thread(target=work, name="vision", daemon=True).start()
        try:
            yield
        finally:
            ended.set()

    def _look(self, wanted: frozenset[int]) -> Sighting | None:
        try:
            frame = self._camera.capture()
            angles = self._heads.at(frame.at_ns)
            if angles is None:
                return None
            markers = self._detector.detect(frame.image, wanted, *angles)
        except (CameraError, cv2.error) as error:
            # 見えないのと同じに扱う。続けば、近づくのをやめて探し、時間切れで飛ばす
            logger.warning("vision.failed", extra={"detail": repr(error)})
            return None
        return Sighting(frame.at_ns, markers)
