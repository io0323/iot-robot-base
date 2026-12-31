"""配信用の映像。見ている相手がいる間だけ作り、認識と撮影を先にする。"""

import asyncio
import contextlib
import tempfile
import threading
import time
from collections.abc import AsyncIterator, Iterator
from itertools import pairwise
from pathlib import Path

import cv2
import numpy as np
import pytest
from robot_base_behavior.camera import CameraError, Frame, MissingCamera, SharedCamera
from robot_base_behavior.video import VideoServer
from robot_base_common.constants import Video
from robot_base_common.video import VideoFrame, read_packed, unpack

NOISE = np.random.default_rng(1).integers(0, 255, (480, 640, 3), np.uint8)


class FakeDevice:
    """毎回違う、縮みにくい画像を返す。"""

    def __init__(self) -> None:
        self.shots = 0
        self.fail = False
        self.shape = (480, 640, 3)
        self.urgent = threading.Event()
        self.urgent.set()

    def capture(self, color: bool = False) -> Frame:
        self.urgent.wait()
        return Frame(time.monotonic_ns(), NOISE)

    def video(self) -> Frame:
        self.shots += 1
        if self.fail:
            raise CameraError("broken")
        image = np.roll(NOISE, self.shots, axis=1)[: self.shape[0], : self.shape[1]]
        return Frame(time.monotonic_ns(), image)


@pytest.fixture
def path() -> Iterator[Path]:
    # ソケットのパスには長さの上限がある
    with tempfile.TemporaryDirectory(dir="/tmp") as folder:
        yield Path(folder) / "v.sock"


@contextlib.asynccontextmanager
async def serving(path: Path, device: FakeDevice | MissingCamera) -> AsyncIterator[SharedCamera]:
    camera = SharedCamera(device)
    task = asyncio.create_task(VideoServer(path, camera).run())
    while not path.exists():  # noqa: ASYNC240
        await asyncio.sleep(0.005)
    try:
        yield camera
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)


async def read(reader: asyncio.StreamReader) -> VideoFrame:
    async with asyncio.timeout(2):
        data = await read_packed(reader)
    assert data is not None
    return unpack(data)


async def test_makes_pictures_only_while_someone_watches(path: Path) -> None:
    device = FakeDevice()
    async with serving(path, device):
        await asyncio.sleep(0.3)
        assert device.shots == 0
        started = time.monotonic()
        reader, writer = await asyncio.open_unix_connection(path)
        frames = [await read(reader) for _ in range(31)]
        # 遅れたら古い画像を捨てるので、下限と連番は見ない。15 fps が出ることは P4c-04 で確かめる
        made = device.shots
        assert (made - 1) / (time.monotonic() - started) <= 17
        assert all(before.seq < after.seq for before, after in pairwise(frames))
        ages = [time.time() * 1000 - frames[-1].captured_at_ms]
        assert 0 <= ages[0] < 200
        image = cv2.imdecode(np.frombuffer(frames[0].jpeg, np.uint8), cv2.IMREAD_COLOR)
        assert image is not None and image.shape == (Video.HEIGHT_PX, Video.WIDTH_PX, 3)
        writer.close()
        await asyncio.sleep(0.2)
        shots = device.shots
        await asyncio.sleep(0.4)
        assert device.shots == shots
        # 見る相手が戻れば、続きの番号で作る
        reader, writer = await asyncio.open_unix_connection(path)
        assert (await read(reader)).seq > frames[-1].seq
        writer.close()


async def test_a_slow_reader_gets_the_latest_and_does_not_delay_others(path: Path) -> None:
    async with serving(path, FakeDevice()):
        slow, slow_writer = await asyncio.open_unix_connection(path, limit=1024)
        slow_writer.transport.pause_reading()  # type: ignore[attr-defined]
        fast, fast_writer = await asyncio.open_unix_connection(path)
        frames = [await read(fast) for _ in range(30)]
        assert [frame.seq for frame in frames] == list(range(frames[0].seq, frames[0].seq + 30))
        slow_writer.transport.resume_reading()  # type: ignore[attr-defined]
        received = [(await read(slow)).seq for _ in range(6)]
        # 溜まっていたのは、OS の中の数枚だけ。残りは捨てて、今のものへ飛ぶ
        assert received[-1] >= frames[-1].seq
        assert received == sorted(set(received))
        for writer in (slow_writer, fast_writer):
            writer.close()


async def test_a_broken_camera_recovers_without_reconnecting(
    path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    device = FakeDevice()
    device.fail = True
    async with serving(path, device):
        reader, writer = await asyncio.open_unix_connection(path)
        await asyncio.sleep(1.2)
        # 使えないカメラを、15 fps で呼び続けない
        assert device.shots <= 4
        assert [record.message for record in caplog.records].count("video.failed") == 1
        device.fail = False
        assert (await read(reader)).seq == 1
        # 大きさの違う画像は送らない
        device.shape = (240, 320, 3)
        with pytest.raises(TimeoutError):
            while True:
                async with asyncio.timeout(0.4):
                    await read_packed(reader)
        writer.close()


async def test_a_missing_camera_only_stops_the_video(path: Path) -> None:
    async with serving(path, MissingCamera()):
        _, writer = await asyncio.open_unix_connection(path)
        longest = 0.0
        for _ in range(30):
            started = time.monotonic()
            await asyncio.sleep(0.01)
            longest = max(longest, time.monotonic() - started)
        assert longest < 0.1
        writer.close()


async def test_an_unusable_socket_does_not_stop_the_robot(tmp_path: Path) -> None:
    await VideoServer(tmp_path / "gone" / "v.sock", SharedCamera(FakeDevice())).run()


async def test_detection_and_photos_come_first(path: Path) -> None:
    device = FakeDevice()
    async with serving(path, device) as camera:
        reader, writer = await asyncio.open_unix_connection(path)
        await read(reader)
        device.urgent.clear()
        photo = asyncio.create_task(asyncio.to_thread(camera.capture, True))
        await asyncio.sleep(0.15)
        shots = device.shots
        await asyncio.sleep(0.3)
        assert device.shots == shots
        device.urgent.set()
        await photo
        await asyncio.sleep(0.3)
        assert device.shots > shots
        writer.close()
