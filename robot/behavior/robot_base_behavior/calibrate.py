"""カメラの校正。格子模様の画像から camera.json を作る。

例：python -m robot_base_behavior.calibrate --square-mm 24 --capture shots
"""

import argparse
import json
import os
import sys
import time
import tomllib
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import cv2
import numpy as np

from . import devices
from .camera import CameraError, Image
from .picamera import HEIGHT_PX, WIDTH_PX, PiCamera, Picamera2Source

# 格子の、内側の角の数
COLUMNS, ROWS = 9, 6
MIN_IMAGES = 20
MAX_ERROR_PX = 0.5
# 角が画面の真ん中だけに集まると、誤差が小さくても端のゆがみが合わない
MIN_COVERAGE = 0.7
CAPTURE_INTERVAL_S = 2.0


class CalibrationError(Exception):
    pass


@dataclass(frozen=True)
class Result:
    used: int
    error_px: float
    coverage: float
    values: dict[str, Any]


def find_corners(image: Image) -> Any | None:
    found, corners = cv2.findChessboardCorners(image, (COLUMNS, ROWS))
    if not found:
        return None
    criteria = (cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 50, 0.001)
    return cv2.cornerSubPix(image, corners, (7, 7), (-1, -1), criteria)


def calibrate(images: Sequence[Image], square_mm: float, lens_position: float) -> Result:
    """使えない結果は返さず、CalibrationError にする。"""
    if any(image.shape != (HEIGHT_PX, WIDTH_PX) for image in images):
        raise CalibrationError(f"画像の大きさが {WIDTH_PX}×{HEIGHT_PX} でない")
    seen = [corners for image in images if (corners := find_corners(image)) is not None]
    if len(seen) < MIN_IMAGES:
        raise CalibrationError(
            f"格子模様が見つかった画像が {len(seen)} 枚しかない（{MIN_IMAGES} 枚以上が要る）"
        )
    board = np.zeros((COLUMNS * ROWS, 3), np.float32)
    board[:, :2] = np.mgrid[0:COLUMNS, 0:ROWS].T.reshape(-1, 2) * square_mm / 1000
    size = (WIDTH_PX, HEIGHT_PX)
    no_start: Any = None
    error_px, matrix, distortion, _, _ = cv2.calibrateCamera(
        [board] * len(seen), seen, size, no_start, no_start
    )
    points = np.concatenate(seen).reshape(-1, 2)
    coverage = float(min((points.max(axis=0) - points.min(axis=0)) / size))
    if not error_px <= MAX_ERROR_PX:
        raise CalibrationError(f"誤差が {error_px:.2f} ピクセル（{MAX_ERROR_PX} 以下が要る）")
    if coverage < MIN_COVERAGE:
        raise CalibrationError(
            f"格子模様が画面の {coverage:.0%} にしか写っていない"
            f"（縦横とも {MIN_COVERAGE:.0%} 以上が要る）"
        )
    return Result(
        len(seen),
        float(error_px),
        coverage,
        {
            "width": WIDTH_PX,
            "height": HEIGHT_PX,
            "fx": float(matrix[0, 0]),
            "fy": float(matrix[1, 1]),
            "cx": float(matrix[0, 2]),
            "cy": float(matrix[1, 2]),
            "distortion": [float(value) for value in distortion.flatten()[:5]],
            "lens_position": lens_position,
        },
    )


def save(values: dict[str, Any], path: Path) -> None:
    """前の値は .bak に残す。書きかけのファイルを残さない。"""
    temporary = path.with_name(path.name + ".new")
    temporary.write_text(json.dumps(values, indent=2) + "\n", encoding="utf-8")
    temporary.chmod(0o644)
    if path.exists():
        path.replace(path.with_name(path.name + ".bak"))
    os.replace(temporary, path)  # noqa: PTH105


def capture(settings: devices.CameraSettings, directory: Path, count: int) -> None:
    camera = PiCamera(lambda: Picamera2Source(settings), timeout_s=10)
    directory.mkdir(parents=True, exist_ok=True)
    for number in range(1, count + 1):
        time.sleep(CAPTURE_INTERVAL_S)
        image = camera.capture().image
        seen = "見えた" if find_corners(image) is not None else "見えない。向きと明るさを変える"
        cv2.imwrite(str(directory / f"{number:03d}.png"), image)
        print(f"{number}/{count} 格子模様は{seen}", flush=True)


def main(arguments: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("images", type=Path, help="画像（PNG）のフォルダ")
    parser.add_argument("--square-mm", type=float, required=True, help="格子の1マスの実測値")
    parser.add_argument("--capture", type=int, metavar="枚数", help="先にカメラで撮る")
    parser.add_argument("--config", type=Path, default=Path("/etc/robot-base/robot.toml"))
    parser.add_argument("--output", type=Path, default=Path("/etc/robot-base/camera.json"))
    options = parser.parse_args(arguments)
    try:
        settings = devices.CameraSettings.model_validate(
            tomllib.loads(options.config.read_text(encoding="utf-8")).get("camera")
        )
        if not options.square_mm > 0:
            raise CalibrationError("1マスの大きさは 0 より大きくする")
        if options.capture:
            if any(options.images.glob("*.png")):
                raise CalibrationError(f"{options.images} に、前の画像がある")
            capture(settings, options.images, options.capture)
        files = sorted(options.images.glob("*.png"))
        images = [cv2.imread(str(file), cv2.IMREAD_GRAYSCALE) for file in files]
        if any(image is None for image in images):
            raise CalibrationError("読めない画像がある")
        loaded = [np.asarray(image, np.uint8) for image in images]
        result = calibrate(loaded, options.square_mm, settings.lens_position)
        save(result.values, options.output)
    except (CalibrationError, CameraError, cv2.error, OSError, ValueError) as error:
        print(f"保存しない：{error}", file=sys.stderr)
        return 1
    print(
        f"{options.output} に保存した。{result.used} 枚、誤差 {result.error_px:.2f} ピクセル、"
        f"写った範囲 {result.coverage:.0%}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
