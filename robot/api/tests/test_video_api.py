"""映像の配信。遅い端末が、ほかの端末の映像、操縦、緊急停止を待たせないことを確かめる。"""

import asyncio
import contextlib
import itertools
import json
import logging
import socket
import time
from collections.abc import AsyncIterator

import pytest
from harness import Robot, ask, receive, send
from robot_base_common.constants import Protocol, Video
from robot_base_common.video import VideoFrame, pack, unpack, with_length
from websockets.asyncio.client import ClientConnection
from websockets.exceptions import ConnectionClosed

BODY = b"\xff\xd8" + b"picture-body" * 5000


class Camera:
    """behavior の代わり。つながっている間だけ、連番の画像を送る。"""

    def __init__(self, robot: Robot) -> None:
        self._path = robot.backend.directory / "video.sock"
        self._server: asyncio.Server | None = None
        self.connections = 0
        self.seq = 0
        self.body = BODY

    async def start(self) -> None:
        self._server = await asyncio.start_unix_server(self._serve, self._path)

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()
            self._server.abort_clients()
            self._server = None
        await asyncio.sleep(0.02)

    async def _serve(self, _: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.connections += 1
        try:
            while not writer.is_closing():
                self.seq += 1
                now_ms = time.time_ns() // 1_000_000
                writer.write(with_length(pack(VideoFrame(self.seq, now_ms, self.body))))
                await writer.drain()
                await asyncio.sleep(1 / Video.FPS)
        except OSError:
            pass
        finally:
            self.connections -= 1
            writer.close()


@pytest.fixture
async def camera(robot: Robot) -> AsyncIterator[Camera]:
    camera = Camera(robot)
    await camera.start()
    yield camera
    await camera.stop()


async def frame(connection: ClientConnection, timeout_s: float = 2) -> VideoFrame:
    async with asyncio.timeout(timeout_s):
        while True:
            message = await connection.recv()
            if isinstance(message, bytes):
                return unpack(message)


def stall(connection: ClientConnection) -> None:
    """受信をやめる。OS の受信の溜めも小さくし、すぐに詰まらせる。"""
    raw = connection.transport.get_extra_info("socket")
    raw.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
    connection.transport.pause_reading()


def resume(connection: ClientConnection) -> None:
    """通信が戻った端末。溜めが小さいままだと、Linux では1枚に何秒もかかり、遅いままになる。"""
    raw = connection.transport.get_extra_info("socket")
    raw.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
    connection.transport.resume_reading()


async def test_pictures_are_passed_only_while_someone_watches(robot: Robot, camera: Camera) -> None:
    await asyncio.sleep(0.3)
    assert camera.connections == 0
    async with robot.connect("/v1/video") as first, robot.connect("/v1/video") as second:
        for connection in (first, second):
            assert (await frame(connection)).jpeg == BODY
        assert camera.connections == 1  # 端末の数だけ作らせない
        await send(first, {"type": "ping", "t": 5})
        async with asyncio.timeout(1):
            while isinstance(message := await first.recv(), bytes):
                pass
        assert json.loads(message) == {"v": 1, "type": "pong", "t": 5.0}
    await asyncio.sleep(0.1)
    assert camera.connections == 0


async def test_a_new_viewer_does_not_get_an_old_picture(robot: Robot, camera: Camera) -> None:
    async with robot.connect("/v1/video") as first:
        last = (await frame(first)).seq
    await asyncio.sleep(0.1)
    async with robot.connect("/v1/video") as again:
        assert (await frame(again)).seq > last


async def test_e10_a_slow_viewer_delays_nobody(robot: Robot, camera: Camera) -> None:
    async with (
        robot.connect("/v1/video") as slow,
        robot.connect("/v1/video") as fast,
        robot.connect() as pilot,
    ):
        await frame(slow)
        stall(slow)
        await ask(pilot, "control.acquire")
        begin = (await frame(fast)).seq
        worst_s = 0.0
        for number in range(20):
            started = time.monotonic()
            await send(pilot, {"type": "ping", "t": number})
            await receive(pilot, "pong", t=float(number))
            worst_s = max(worst_s, time.monotonic() - started)
            await asyncio.sleep(0.05)
        assert worst_s < 0.15
        started = time.monotonic()
        assert await ask(pilot, "safety.estop") == "OK"
        assert time.monotonic() - started < 0.15
        numbers = [(await frame(fast)).seq for _ in range(15)]
        assert numbers[0] >= begin and numbers[-1] >= camera.seq - 2
        slow.transport.abort()  # 読まないので、正常には閉じられない


async def test_a_viewer_that_falls_behind_jumps_to_the_latest(robot: Robot, camera: Camera) -> None:
    # 本物の画像に近い大きさ。OS の中に残るのは、送受信の溜めの分だけ
    async with robot.connect("/v1/video") as slow:
        await frame(slow)
        stall(slow)
        await asyncio.sleep(2)
        resumed = camera.seq
        # この1枚が robot-api に届いてから読み始める。届く途中だと、1つ前が最新になる
        await asyncio.sleep(0.1)
        resume(slow)
        numbers = [(await frame(slow)).seq for _ in range(12)]
        skipped = max(after - before for before, after in itertools.pairwise(numbers))
        assert skipped > 10
        assert numbers[-1] >= resumed


async def test_a_connection_that_never_drains_is_closed(robot: Robot, camera: Camera) -> None:
    async with robot.connect("/v1/video") as stuck, robot.connect("/v1/video") as fast:
        await frame(stuck)
        stall(stuck)
        deadline = time.monotonic() + Video.SEND_TIMEOUT_MS / 1000 + 3
        while time.monotonic() < deadline:
            # ping は送り続けていて、生きてはいる
            with contextlib.suppress(ConnectionClosed):
                await send(stuck, {"type": "ping", "t": 0})
            await send(fast, {"type": "ping", "t": 0})
            await frame(fast)
        # stuck の分が空いていて、fast のほかに上限まで入れる
        others = [await robot.connect("/v1/video") for _ in range(Protocol.WS_MAX_CLIENTS - 1)]
        for other in others:
            assert (await frame(other)).jpeg == BODY
        async with robot.connect("/v1/video") as extra:
            with pytest.raises(ConnectionClosed):
                await extra.recv()
            assert extra.close_code == Protocol.WS_CLOSE_TOO_MANY_CLIENTS
        for other in others:
            await other.close()


async def test_viewers_reconnect_when_behavior_restarts(robot: Robot, camera: Camera) -> None:
    async with robot.connect() as pilot, robot.connect("/v1/video") as viewer:
        await ask(pilot, "control.acquire")
        assert (await frame(viewer)).seq > 0
        await camera.stop()
        # 連番が最初に戻るので、同じ接続では続けない
        with pytest.raises(ConnectionClosed):
            async with asyncio.timeout(1):
                while True:
                    await viewer.recv()
        assert viewer.close_code == 1001
        # 操縦権は残る
        assert await ask(pilot, "mode.start", mode="MANUAL") == "OK"
        # behavior がいない間につないでも、戻れば届く
        async with robot.connect("/v1/video") as waiting:
            await asyncio.sleep(0.3)
            camera.seq = 0
            await camera.start()
            assert (await frame(waiting)).seq < 5


async def test_p4c_11_watching_does_not_prove_that_the_pilot_is_there(
    robot: Robot, camera: Camera
) -> None:
    """OQ-23。同じ端末の映像の ping は、操作用の接続が生きている証拠にならない。"""
    async with robot.connect() as pilot, robot.connect("/v1/video") as viewer:
        await ask(pilot, "control.acquire")
        await ask(pilot, "mode.start", mode="ACTION", action_id="nod")
        started = time.monotonic()
        while time.monotonic() - started < 2.5:
            await send(viewer, {"type": "ping", "t": 0})
            await frame(viewer)
        kinds = [message["type"] for message in robot.backend.to_behavior]
        assert kinds == ["mode.start", "controller.lost"]


async def test_the_picture_never_appears_in_the_log(
    robot: Robot, camera: Camera, caplog: pytest.LogCaptureFixture
) -> None:
    # 本体のログの細かさ（jsonlog.configure）と同じ
    with caplog.at_level(logging.INFO):
        async with robot.connect("/v1/video") as viewer:
            await frame(viewer)
            camera.body = b"broken-picture"  # 途中から形式が壊れる
            with pytest.raises((ConnectionClosed, TimeoutError)):
                while True:
                    await frame(viewer, 1)
    server = [r for r in caplog.records if not r.name.startswith("websockets.client")]
    text = " ".join(str(vars(record)) for record in server)
    assert "video.broken" in text
    assert "picture-body" not in text and "broken-picture" not in text
    assert not list(robot.data_dir.rglob("*.jpg"))
