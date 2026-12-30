"""仮想のカメラで、マーカーの方位と距離の誤差を測って表にする。

使い方：make vision-accuracy
"""

import math
import statistics
import time
from collections.abc import Iterator
from pathlib import Path
from typing import NamedTuple

import cv2
from robot_base_behavior.camera import load_calibration
from robot_base_behavior.vision import MarkerDetector
from robot_base_sim import camera
from robot_base_sim.scene import Marker, box

CALIBRATION = Path(camera.__file__).with_name("camera.json")
DISTANCES_M = (0.5, 0.75, 1.0, 1.5, 2.0, 2.5, 3.0)
OBLIQUE_DEG = (0, 30, 45, 60)
MARKER_ID = 7


class Errors(NamedTuple):
    distance_m: float
    oblique_deg: float
    tried: int
    # 方位の誤差（度）と、距離の誤差（メートル）
    bearing_deg: list[float]
    range_m: list[float]


def view(distance_m: float, oblique_deg: float, offset_deg: float, at_ns: int) -> camera.View:
    """マーカーから斜めに離れて立ち、画面の中心から offset_deg だけ外して見る。"""
    angle = math.pi + math.radians(oblique_deg)
    x_m, y_m = 1.95 + distance_m * math.cos(angle), distance_m * math.sin(angle)
    pan, tilt = math.radians(-offset_deg / 2), math.radians(3)
    return camera.View(
        at_ns=at_ns,
        x_m=x_m,
        y_m=y_m,
        heading_rad=math.radians(oblique_deg - offset_deg) - pan,
        pan_rad=pan,
        tilt_rad=tilt,
        walls=box(0.0, 0.0, 4.0, 8.0),
        markers=(Marker(MARKER_ID, 1.95, 0.0, math.pi, 0.05),),
    )


def measure() -> Iterator[Errors]:
    detector = MarkerDetector(load_calibration(CALIBRATION))
    for oblique_deg in OBLIQUE_DEG:
        for distance_m in DISTANCES_M:
            bearings, ranges = [], []
            offsets = [-20 + 40 * index / 20 for index in range(21)]
            for index, offset_deg in enumerate(offsets):
                seen = view(distance_m, oblique_deg, offset_deg, index * 7000)
                gray = cv2.cvtColor(camera.render(seen), cv2.COLOR_BGR2GRAY).astype("uint8")
                found = detector.detect(gray, {MARKER_ID}, seen.pan_rad, seen.tilt_rad)
                if MARKER_ID in found:
                    true_rad = math.radians(offset_deg) + seen.pan_rad
                    bearing = found[MARKER_ID]
                    bearings.append(math.degrees(bearing.bearing_rad - true_rad))
                    ranges.append(bearing.distance_m - distance_m)
            yield Errors(distance_m, oblique_deg, len(offsets), bearings, ranges)


def main() -> None:
    print("| 斜め | 距離 | 見つけた回数 | 方位の誤差（最大） | 距離の誤差（平均、最大） |")
    print("| --- | --- | --- | --- | --- |")
    started = time.monotonic()
    count = 0
    for result in measure():
        count += result.tried
        row = f"| {result.oblique_deg}度 | {result.distance_m} m "
        row += f"| {len(result.range_m)}/{result.tried} "
        if result.range_m:
            row += f"| {max(map(abs, result.bearing_deg)):.2f}度 "
            row += f"| {statistics.mean(result.range_m) * 100:+.1f} cm、"
            row += f"{max(map(abs, result.range_m)) * 100:.1f} cm |"
        else:
            row += "| — | — |"
        print(row)
    print(f"1枚あたり {(time.monotonic() - started) / count * 1000:.0f} ms（描画と検出）")


if __name__ == "__main__":
    main()
