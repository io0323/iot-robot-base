import json
import threading
import time
from collections.abc import Callable
from pathlib import Path

import numpy as np
import pytest
from robot_base_behavior import picamera
from robot_base_behavior.__main__ import calibrate
from robot_base_behavior.camera import CameraError, SharedCamera
from robot_base_behavior.devices import CameraSettings, load
from robot_base_behavior.picamera import (
    SIZES,
    PiCamera,
    Picamera2Source,
    Shot,
    Stream,
    cap_exposure,
    to_monotonic,
)

ROOT = Path(__file__).resolve().parents[3]


class FakeSource:
    def __init__(self) -> None:
        self.shots = 0
        self.asked: list[frozenset[Stream]] = []
        self.closed = False
        self.fail: Exception | None = None
        self.hang = threading.Event()
        self.hang.set()
        self.bad_shape = False

    def take(self, streams: frozenset[Stream]) -> Shot:
        self.hang.wait(10)
        if self.fail is not None:
            raise self.fail
        self.shots += 1
        self.asked.append(streams)
        images = {}
        for name in streams:
            width, height = SIZES[name]
            image = np.full((height * 3 // 2, width), 128, np.uint8)
            image[:height] = self.shots
            images[name] = image[:-2] if self.bad_shape else image
        return Shot(self.shots, images)

    def close(self) -> None:
        self.closed = True


def wait_until(condition: Callable[[], bool]) -> None:
    deadline = time.monotonic() + 5
    while not condition():
        assert time.monotonic() < deadline
        time.sleep(0.005)


def test_gives_each_frame_once_in_both_sizes() -> None:
    source = FakeSource()
    camera = PiCamera(lambda: source)
    first, second = camera.capture(), camera.capture()
    assert first.image.shape == (960, 1280)
    assert first.at_ns < second.at_ns
    assert camera.capture(color=True).image.shape == (960, 1280, 3)
    assert camera.video().image.shape == (480, 640, 3)


def test_takes_nothing_while_nobody_asks() -> None:
    source = FakeSource()
    camera = PiCamera(lambda: source)
    camera.capture()
    time.sleep(0.1)
    assert source.shots == 1
    assert source.asked == [frozenset({"main"})]


def test_a_missing_camera_is_opened_later() -> None:
    sources: list[FakeSource] = []

    def open_source() -> FakeSource:
        if not sources:
            sources.append(FakeSource())
            raise CameraError("no camera")
        return sources[0]

    camera = PiCamera(open_source, reopen_s=0.2)
    wait_until(lambda: bool(sources))
    began = time.monotonic()
    with pytest.raises(CameraError, match="no camera"):
        camera.capture()
    assert time.monotonic() - began < 0.2  # 開けないと分かっていれば待たない
    time.sleep(0.4)
    assert camera.capture().image.shape == (960, 1280)


@pytest.mark.parametrize("error", [TimeoutError(), RuntimeError("unplugged")])
def test_an_unplugged_camera_is_closed_and_opened_again(error: Exception) -> None:
    sources = [FakeSource(), FakeSource()]
    remaining = iter(sources)
    camera = PiCamera(lambda: next(remaining), reopen_s=0.2)
    camera.capture()
    sources[0].fail = error
    with pytest.raises(CameraError):
        camera.capture()
    wait_until(lambda: sources[0].closed)
    time.sleep(0.4)
    assert camera.capture().image.shape == (960, 1280)


def test_a_stuck_camera_does_not_hold_the_caller() -> None:
    source = FakeSource()
    camera = SharedCamera(PiCamera(lambda: source, timeout_s=0.2))
    source.hang.clear()
    for take in (camera.capture, camera.video):
        began = time.monotonic()
        with pytest.raises(CameraError, match="does not answer"):
            take()
        assert time.monotonic() - began < 1
    source.hang.set()
    assert camera.capture().image.shape == (960, 1280)


def test_an_unexpected_size_is_an_error() -> None:
    source = FakeSource()
    source.bad_shape = True
    with pytest.raises(CameraError):
        PiCamera(lambda: source).capture()


def test_time_is_moved_to_the_clock_of_the_head() -> None:
    now = 10_000_000_000
    # 休止していなければ、2つの時計は同じ
    assert to_monotonic(now - 40_000_000, now, now) == now - 40_000_000
    # 5秒休止した後
    assert to_monotonic(now + 5_000_000_000 - 40_000_000, now + 5_000_000_000, now) == (
        now - 40_000_000
    )


@pytest.mark.parametrize("sensor_ns", [10_000_000_001, 7_000_000_000, 0])
def test_an_impossible_time_is_refused(sensor_ns: int) -> None:
    with pytest.raises(CameraError):
        to_monotonic(sensor_ns, 10_000_000_000, 10_000_000_000)


def test_exposure_is_capped_in_every_mode() -> None:
    mode = {"shutter": [100, 15000, 66666], "gain": [1.0, 2.0, 16.0]}
    for agc in ({"exposure_modes": {"normal": dict(mode)}},):
        for tuning in (
            {"algorithms": [{"rpi.black_level": {}}, {"rpi.agc": agc}]},
            {"algorithms": [{"rpi.agc": {"channels": [agc, agc]}}]},
        ):
            cap_exposure(tuning, 10_000)
            assert agc["exposure_modes"]["normal"] == {
                "shutter": [100, 10_000, 10_000],
                "gain": [1.0, 2.0, 16.0],
            }


def test_exposure_that_cannot_be_capped_is_refused() -> None:
    with pytest.raises(CameraError):
        cap_exposure({"algorithms": [{"rpi.awb": {}}]}, 10_000)


def test_without_the_packages_there_is_no_camera() -> None:
    settings = CameraSettings(exposure_max_us=10_000, lens_position=0.67, rotate_180=False)
    with pytest.raises(ImportError):
        Picamera2Source(settings)


def test_the_delivered_settings_are_valid(tmp_path: Path) -> None:
    devices = load(ROOT / "robot/deploy/robot.toml")
    assert devices.camera and devices.eyes and devices.sound


@pytest.mark.parametrize(
    "text",
    [
        "",
        "not toml",
        "[camera]\nexposure_max_us = 50000\nlens_position = 1.0\nrotate_180 = false",
        "[camera]\nexposure_max_us = 10000\nlens_position = 1.0",
        "[eyes]\nbrightness = 0.9",
        '[sound]\ndevice = "x"\nvolume = 2.0',
    ],
)
def test_wrong_settings_only_disable_the_part(text: str, tmp_path: Path) -> None:
    path = tmp_path / "robot.toml"
    path.write_text(text)
    devices = load(path)
    assert (devices.camera, devices.eyes, devices.sound) == (None, None, None)
    assert load(tmp_path / "missing").camera is None


def test_a_calibration_at_another_focus_is_not_used(tmp_path: Path) -> None:
    simulated = ROOT / "simulator/robot_base_sim/camera.json"
    assert calibrate(simulated, None) is not None
    # シミュレーターの値を、実機の校正値として使わない
    assert calibrate(simulated, 0.67) is None
    path = tmp_path / "camera.json"
    path.write_text(json.dumps(json.loads(simulated.read_text()) | {"lens_position": 0.67}))
    assert calibrate(path, 0.67) is not None
    assert calibrate(path, 1.0) is None


def test_the_sensor_keeps_the_whole_height() -> None:
    width, height = picamera.SENSOR_SIZE
    assert width / height == 16 / 9
    assert picamera.WIDTH_PX / picamera.HEIGHT_PX == 4 / 3
