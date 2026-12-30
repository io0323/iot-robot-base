"""配信用の映像。見ている相手がいる間だけ、専用のスレッドで作る。"""

import asyncio
import contextlib
import logging
import socket
import threading
import time
from pathlib import Path
from typing import Protocol

import cv2
from robot_base_common.constants import Video
from robot_base_common.ipc import SOCKET_MODE
from robot_base_common.video import VideoFrame, pack, with_length

from .camera import CameraError, Frame, encode_jpeg

logger = logging.getLogger(__name__)

PERIOD_S = 1 / Video.FPS
JPEG_QUALITY = 80
# 使えないカメラを、続けて呼ばない
RETRY_S = 0.5


class VideoSource(Protocol):
    def video(self) -> Frame | None:
        """配信用の今の1枚。認識と撮影が使っている間は None。"""
        ...


class _Viewer:
    """つないだ相手。送るのが間に合わなければ、最新の1枚だけを残す。"""

    def __init__(self, writer: asyncio.StreamWriter) -> None:
        self._writer = writer
        self._latest: bytes | None = None
        self._ready = asyncio.Event()

    def put(self, data: bytes) -> None:
        self._latest = data
        self._ready.set()

    async def send(self) -> None:
        # 前の1枚が出ていくまで、次を渡さない
        self._writer.transport.set_write_buffer_limits(high=0)
        while True:
            await self._ready.wait()
            self._ready.clear()
            data, self._latest = self._latest, None
            if data is not None:
                self._writer.write(with_length(data))
                await self._writer.drain()


class VideoServer:
    """video.sock。つながっている相手がいることを、見ている端末がいる印にする。"""

    def __init__(self, path: Path, source: VideoSource) -> None:
        self._path = path
        self._source = source
        self._viewers: set[_Viewer] = set()
        self._wanted = threading.Event()
        self._ended = threading.Event()
        self._sequence = 0
        self._failing = False

    async def run(self) -> None:
        loop = asyncio.get_running_loop()
        try:
            self._path.unlink(missing_ok=True)
            server = await asyncio.start_unix_server(self._serve, self._path)
            self._path.chmod(SOCKET_MODE)
        except OSError as error:
            # 映像がなくても、操縦とアクションは使えるようにする
            logger.error("video.unavailable", extra={"detail": repr(error)})
            return
        # 固まったカメラを待って、プロセスが終われなくなるのを防ぐ
        threading.Thread(target=self._work, args=(loop,), name="video", daemon=True).start()
        try:
            await asyncio.Event().wait()
        finally:
            self._ended.set()
            self._wanted.set()
            server.close()
            server.abort_clients()

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        # OS が古い画像を何枚も溜めないようにする
        writer.get_extra_info("socket").setsockopt(
            socket.SOL_SOCKET, socket.SO_SNDBUF, Video.SEND_BUFFER_BYTES
        )
        viewer = _Viewer(writer)
        self._viewers.add(viewer)
        self._wanted.set()
        logger.info("video.opened", extra={"viewers": len(self._viewers)})
        sending = asyncio.create_task(viewer.send())
        # 相手は何も送らない。閉じられたことを知るためだけに読む
        closed = asyncio.create_task(reader.read(1))
        try:
            await asyncio.wait((sending, closed), return_when=asyncio.FIRST_COMPLETED)
        finally:
            self._viewers.discard(viewer)
            if not self._viewers:
                self._wanted.clear()
            for task in (sending, closed):
                task.cancel()
            await asyncio.gather(sending, closed, return_exceptions=True)
            writer.transport.abort()
            logger.info(
                "video.closed", extra={"viewers": len(self._viewers), "seq": self._sequence}
            )

    def _deliver(self, data: bytes) -> None:
        for viewer in self._viewers:
            viewer.put(data)

    # --- 専用のスレッド ---

    def _work(self, loop: asyncio.AbstractEventLoop) -> None:
        next_at = time.monotonic()
        while True:
            self._wanted.wait()
            if self._ended.is_set():
                return
            data = self._take()
            if data is not None:
                # ループが先に終わっていたら、渡す相手はいない
                with contextlib.suppress(RuntimeError):
                    loop.call_soon_threadsafe(self._deliver, data)
            # 遅れた分を、続けて作って取り戻さない
            next_at = max(next_at + PERIOD_S, time.monotonic())
            self._ended.wait(next_at - time.monotonic())

    def _take(self) -> bytes | None:
        try:
            frame = self._source.video()
            if frame is None:
                return None
            if frame.image.shape != (Video.HEIGHT_PX, Video.WIDTH_PX, 3):
                raise CameraError(f"the image is {frame.image.shape}")
            jpeg = encode_jpeg(frame.image, JPEG_QUALITY)
            age_ns = time.monotonic_ns() - frame.at_ns
            captured_at_ms = (time.time_ns() - age_ns) // 1_000_000
            data = pack(VideoFrame(self._sequence + 1, captured_at_ms, jpeg))
        except (CameraError, cv2.error, ValueError) as error:
            # 1秒に15回も同じことを書かない
            if not self._failing:
                logger.warning("video.failed", extra={"detail": repr(error)})
            self._failing = True
            self._ended.wait(RETRY_S)
            return None
        if self._failing:
            logger.info("video.recovered")
        self._failing = False
        self._sequence += 1
        return data
