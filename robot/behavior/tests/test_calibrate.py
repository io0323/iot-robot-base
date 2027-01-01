import json
from pathlib import Path
from typing import Any

import cv2
import numpy as np
import pytest
from robot_base_behavior.calibrate import COLUMNS, ROWS, CalibrationError, calibrate, main
from robot_base_behavior.camera import Image

MATRIX = np.array([[1210.0, 0, 655.0], [0, 1205.0, 470.0], [0, 0, 1]])
DISTORTION = np.array([0.05, -0.08, 0.0, 0.0, 0.0])
CONFIG = Path(__file__).resolve().parents[2] / "deploy/robot.toml"
SQUARE_M = 0.024
SCALE = 40  # 模様の絵の、1マスのピクセル数


def board() -> Image:
    image = np.full(((ROWS + 3) * SCALE, (COLUMNS + 3) * SCALE), 255, np.uint8)
    for row in range(ROWS + 1):
        for column in range(COLUMNS + 1):
            if (row + column) % 2 == 0:
                y, x = (row + 1) * SCALE, (column + 1) * SCALE
                image[y : y + SCALE, x : x + SCALE] = 0
    return image


def views(offset: float = 1.0) -> list[Image]:
    """場所と傾きを変えて撮った、ゆがみのある画像。offset が小さいと、真ん中だけに写る。"""
    flat = board()
    grid = np.stack(np.meshgrid(np.arange(1280), np.arange(960)), axis=-1).astype(np.float32)
    ideal = cv2.undistortPoints(grid.reshape(-1, 1, 2), MATRIX, DISTORTION, P=MATRIX)
    ideal_map = np.asarray(ideal, np.float32).reshape(960, 1280, 2)
    images = []
    for index in range(24):
        x = (index % 4 - 1.5) / 1.5 * 0.10 * offset
        y = (index // 4 % 3 - 1) * 0.075 * offset
        angles = np.array([0.35 * np.sin(index), 0.35 * np.cos(1.7 * index), 0.1 * (index % 3)])
        rotation, _ = cv2.Rodrigues(angles)
        center = np.array([(COLUMNS + 3) / 2, (ROWS + 3) / 2]) * SQUARE_M
        to_board = np.array(
            [[SQUARE_M / SCALE, 0, -center[0]], [0, SQUARE_M / SCALE, -center[1]], [0, 0, 1]]
        )
        pose = np.column_stack((rotation[:, 0], rotation[:, 1], [x, y, 0.5]))
        plain = cv2.warpPerspective(
            flat, MATRIX @ pose @ to_board, (1280, 960), borderValue=(255.0,)
        )
        bent = cv2.remap(plain, ideal_map, np.empty(0), cv2.INTER_LINEAR, borderValue=(255.0,))
        images.append(np.asarray(bent, np.uint8))
    return images


@pytest.fixture(scope="module")
def images() -> list[Image]:
    return views()


def test_finds_the_values_of_the_camera(images: list[Image]) -> None:
    result = calibrate(images, 24, 0.67)
    values = result.values
    assert result.error_px < 0.2
    assert values["fx"] == pytest.approx(MATRIX[0, 0], rel=0.01)
    assert values["fy"] == pytest.approx(MATRIX[1, 1], rel=0.01)
    assert values["cx"] == pytest.approx(MATRIX[0, 2], abs=10)
    assert values["cy"] == pytest.approx(MATRIX[1, 2], abs=10)
    assert values["lens_position"] == 0.67


def test_refuses_too_few_images(images: list[Image]) -> None:
    blank = np.zeros((960, 1280), np.uint8)
    with pytest.raises(CalibrationError, match="19 枚"):
        calibrate([*images[:19], blank, blank], 24, 0.67)


def test_refuses_a_board_only_in_the_middle() -> None:
    with pytest.raises(CalibrationError, match="画面の"):
        calibrate(views(offset=0.1), 24, 0.67)


def test_refuses_a_large_error(images: list[Image], monkeypatch: pytest.MonkeyPatch) -> None:
    def rough(image: Image) -> Any:
        found, corners = cv2.findChessboardCorners(image, (COLUMNS, ROWS))
        assert found
        random = np.random.default_rng(1)
        return np.asarray(corners + random.normal(0, 2, corners.shape), np.float32)

    monkeypatch.setattr("robot_base_behavior.calibrate.find_corners", rough)
    with pytest.raises(CalibrationError, match="ピクセル"):
        calibrate(images, 24, 0.67)


def test_refuses_another_size() -> None:
    with pytest.raises(CalibrationError, match="大きさ"):
        calibrate([np.zeros((480, 640), np.uint8)], 24, 0.67)


def test_saves_only_a_good_result(tmp_path: Path, images: list[Image]) -> None:
    shots = tmp_path / "shots"
    shots.mkdir()
    output = tmp_path / "camera.json"
    output.write_text("old")
    command = [str(shots), "--square-mm", "24", "--config", str(CONFIG), "--output", str(output)]
    for index, image in enumerate(images[:5]):
        cv2.imwrite(str(shots / f"{index:03d}.png"), image)
    assert main(command) == 1
    assert output.read_text() == "old"
    for index, image in enumerate(images):
        cv2.imwrite(str(shots / f"{index:03d}.png"), image)
    assert main(command) == 0
    assert json.loads(output.read_text())["width"] == 1280
    assert (tmp_path / "camera.json.bak").read_text() == "old"
    assert main([*command, "--capture", "1"]) == 1  # 前の画像に混ぜない
