import asyncio
import json
import math
import tempfile
import threading
import time
from collections.abc import Iterator
from dataclasses import replace
from pathlib import Path

import cv2
import numpy as np
import pytest
from robot_base_behavior.camera import (
    CameraError,
    Frame,
    Image,
    MissingCamera,
    SimCamera,
    encode_jpeg,
    load_calibration,
)
from robot_base_behavior.vision import (
    Bearing,
    HeadHistory,
    MarkerDetector,
    Recognizer,
    Sighting,
    Vision,
)
from robot_base_sim import camera as sim_camera
from robot_base_sim.camera import CameraServer, View, render
from robot_base_sim.scene import Marker, Segment, box

CALIBRATION = Path(sim_camera.__file__).with_name("camera.json")
WALLS = box(0.0, 0.0, 8.0, 8.0)


def view(*markers: Marker, pan_deg: float = 0, tilt_deg: float = 0, heading_deg: float = 0) -> View:
    return View(
        at_ns=1,
        x_m=0.0,
        y_m=0.0,
        heading_rad=math.radians(heading_deg),
        pan_rad=math.radians(pan_deg),
        tilt_rad=math.radians(tilt_deg),
        walls=WALLS,
        markers=markers,
    )


def facing(marker_id: int, bearing_deg: float, distance_m: float, turned_deg: float = 0) -> Marker:
    """原点のほうを向いたマーカー。turned_deg だけ斜めにする。"""
    angle = math.radians(bearing_deg)
    x_m, y_m = distance_m * math.cos(angle), distance_m * math.sin(angle)
    return Marker(marker_id, x_m, y_m, angle + math.pi + math.radians(turned_deg), 0.05)


@pytest.fixture(scope="module")
def detector() -> MarkerDetector:
    return MarkerDetector(load_calibration(CALIBRATION))


def look(
    detector: MarkerDetector, seen: View, wanted: tuple[int, ...] = (1, 2)
) -> dict[int, Bearing]:
    gray = cv2.cvtColor(render(seen), cv2.COLOR_BGR2GRAY).astype(np.uint8)
    return detector.detect(gray, wanted, seen.pan_rad, seen.tilt_rad)


@pytest.mark.parametrize("turned_deg", [0, 45, -60])
@pytest.mark.parametrize("distance_m", [0.5, 1.5, 3.0])
def test_position_from_the_body(
    detector: MarkerDetector, distance_m: float, turned_deg: float
) -> None:
    # 首を左へ、上へ向けていても、車体から見た値になる
    seen = view(facing(1, 20, distance_m, turned_deg), pan_deg=30, tilt_deg=4)
    found = look(detector, seen)[1]
    assert math.degrees(found.bearing_rad) == pytest.approx(20, abs=0.1)
    # 0.5 m では、到着の範囲（±5 cm）に比べて十分に小さい
    assert found.distance_m == pytest.approx(distance_m, abs=0.005 if distance_m == 0.5 else 0.07)


def test_ignores_other_and_small_markers(detector: MarkerDetector) -> None:
    assert set(look(detector, view(facing(1, 10, 2), facing(9, -10, 2)))) == {1}
    # 1200 ピクセル x 0.1 m / 20 ピクセル = 6 m より遠い
    assert look(detector, view(facing(1, 0, 3.9)))
    far = View(1, -3.4, 0.0, 0.0, 0.0, 0.0, WALLS, (facing(1, 0, 3.0),))
    assert look(detector, far) == {}
    # 同じ番号が2枚あれば、近い方
    twice = look(detector, view(facing(1, 12, 1.5), facing(1, -12, 2.5)))
    assert twice[1].distance_m == pytest.approx(1.5, abs=0.05)


def test_refuses_an_image_of_another_size(detector: MarkerDetector) -> None:
    with pytest.raises(CameraError):
        detector.detect(np.zeros((480, 640), np.uint8), {1}, 0, 0)


def test_hidden_markers_are_not_seen(detector: MarkerDetector) -> None:
    marker = facing(1, 0, 2.0)
    behind = Marker(1, 2.0, 0.0, 0.0, 0.0)
    assert look(detector, view(behind)) == {}
    seen = view(marker)
    blocked = replace(seen, walls=(*WALLS, Segment(1.0, -0.2, 1.0, 0.2)))
    assert look(detector, blocked) == {}


def test_head_angle_nearest_to_the_shot() -> None:
    heads = HeadHistory()
    assert heads.at(5) is None
    heads.add(100, 0.0, 0.0)
    heads.add(200, 45.0, -10.0)
    assert heads.at(140) == (0.0, 0.0)
    assert heads.at(160) == pytest.approx((math.radians(45), math.radians(-10)))


def test_an_unknown_head_angle_is_never_used() -> None:
    heads = HeadHistory()
    heads.add(100, 30.0, 0.0)
    heads.add(150, None, None)
    # 分からなくなった後は、前の角度で方位を作らない
    assert heads.at(120) is None
    assert heads.at(160) is None
    heads.add(200, 0.0, 0.0)
    # 分かる前に撮った画像では、首が動いている途中かもしれない
    assert heads.at(199) is None
    assert heads.at(201) == (0.0, 0.0)


def test_found_when_seen_twice_in_three() -> None:
    recognizer = Recognizer()
    seen, empty = Sighting(0, {1: Bearing(0, 1)}), Sighting(0, {})
    assert recognizer.add(seen) == frozenset()
    assert recognizer.add(empty) == frozenset()
    assert recognizer.add(seen) == {1}
    # 今の1枚に写っていなければ、方位が分からない
    assert recognizer.add(empty) == frozenset()
    recognizer.add(empty)
    assert recognizer.add(seen) == frozenset()
    recognizer.clear()
    assert recognizer.add(seen) == frozenset()


class FakeCamera:
    def __init__(self) -> None:
        self.shots = 0
        self.fail = False
        self.wait = threading.Event()
        self.wait.set()
        self.image = cv2.cvtColor(render(view(facing(1, 0, 1))), cv2.COLOR_BGR2GRAY)

    def capture(self, color: bool = False) -> Frame:
        self.shots += 1
        self.wait.wait()
        if self.fail:
            raise CameraError("broken")
        return Frame(time.monotonic_ns(), self.image.astype(np.uint8))


async def test_watches_ten_times_a_second_without_stopping_the_loop(
    detector: MarkerDetector,
) -> None:
    camera, heads = FakeCamera(), HeadHistory()
    received: list[Sighting] = []
    vision = Vision(camera, detector, heads)
    with vision.watching({1}, received.append):
        await asyncio.sleep(0.25)
        # 首の角度が分からない間は、方位を作らない
        assert camera.shots >= 2
        assert not received
        heads.add(time.monotonic_ns(), 0.0, 0.0)
        begin = camera.shots
        longest = 0.0
        for _ in range(100):
            started = time.monotonic()
            await asyncio.sleep(0.01)
            longest = max(longest, time.monotonic() - started)
        assert 7 <= camera.shots - begin <= 13
        assert longest < 0.1
        assert set(received[-1].markers) == {1}
        # 取り出せない間は何も届かず、直れば戻る
        camera.fail = True
        await asyncio.sleep(0.2)
        count = len(received)
        await asyncio.sleep(0.3)
        assert len(received) == count
        camera.fail = False
        await asyncio.sleep(0.4)
        assert len(received) > count
        # 終える前に取り出しを始めた1枚は、終えた後に届けない
        camera.wait.clear()
        await asyncio.sleep(0.2)
        count = len(received)
    camera.wait.set()
    await asyncio.sleep(0.3)
    shots = camera.shots
    assert len(received) == count
    await asyncio.sleep(0.3)
    assert camera.shots == shots


@pytest.fixture
def short_path() -> Iterator[Path]:
    # ソケットのパスには長さの上限がある
    with tempfile.TemporaryDirectory(dir="/tmp") as folder:
        yield Path(folder) / "c.sock"


async def test_pictures_come_from_the_room(short_path: Path) -> None:
    path = short_path
    works = asyncio.Event()
    works.set()
    with pytest.raises(CameraError):
        SimCamera(path).capture()
    server = asyncio.create_task(CameraServer(path, lambda: view(facing(1, 0, 1)), works).run())
    try:
        async with asyncio.timeout(30):
            while not path.exists():
                await asyncio.sleep(0.05)
        gray = await asyncio.to_thread(SimCamera(path).capture)
        color = await asyncio.to_thread(SimCamera(path).capture, True)
        small = await asyncio.to_thread(SimCamera(path).video)
        # 止まったカメラは、答えないだけ。待ち続けずに諦める
        works.clear()
        with pytest.raises(CameraError):
            await asyncio.to_thread(SimCamera(path).video)
        works.set()
        await asyncio.to_thread(SimCamera(path).video)
    finally:
        server.cancel()
        await asyncio.gather(server, return_exceptions=True)
    assert (gray.at_ns, gray.image.shape, color.image.shape) == (1, (960, 1280), (960, 1280, 3))
    # 小さく描いても、写る範囲は同じ
    assert small.image.shape == (480, 640, 3)
    shrunk = cv2.resize(color.image, (640, 480), interpolation=cv2.INTER_AREA)
    assert float(np.abs(shrunk.astype(int) - small.image.astype(int)).mean()) < 3
    data = encode_jpeg(color.image)
    assert data[:2] == b"\xff\xd8"
    decoded: Image = cv2.imdecode(np.frombuffer(data, np.uint8), cv2.IMREAD_COLOR).astype(np.uint8)
    assert decoded.shape == color.image.shape


async def test_a_broken_reply_is_an_error(short_path: Path) -> None:
    replies = [b"", b"\0\0\0\2{}", b"\0\0\0\2[]", b"\0\0\0\1{"]

    async def answer(_: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        writer.write(replies.pop(0))
        writer.close()

    path = short_path
    async with await asyncio.start_unix_server(answer, path):
        for _ in range(len(replies)):
            with pytest.raises(CameraError):
                await asyncio.to_thread(SimCamera(path).capture)


def test_calibration_is_required(tmp_path: Path) -> None:
    path = tmp_path / "camera.json"
    good = json.loads(CALIBRATION.read_text())
    for text in (None, "{", "{}", json.dumps(good | {"fx": 0}), json.dumps(good | {"fx": "1"})):
        if text is not None:
            path.write_text(text)
        with pytest.raises(CameraError):
            load_calibration(path)
    with pytest.raises(CameraError):
        MissingCamera().capture()
