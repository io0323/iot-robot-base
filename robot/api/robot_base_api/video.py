"""映像の配信。端末ごとに最新の1枚だけを持ち、遅い端末がほかを待たせないようにする。"""

import asyncio
import contextlib
import json
import logging
from collections.abc import Iterator
from pathlib import Path

from robot_base_common.constants import Ipc, Protocol, Video
from robot_base_common.framing import FramingError, parse_object
from robot_base_common.messages import Ping, parse_client
from robot_base_common.video import read_packed
from starlette.websockets import WebSocket

from .session import WS_GOING_AWAY, Closed, receive_text

logger = logging.getLogger(__name__)


class Viewer:
    """1台の端末に送るもの。古い画像も、古い応答も溜めない。"""

    def __init__(self) -> None:
        self._frame: bytes | None = None
        self._pong: str | None = None
        self._ready = asyncio.Event()
        self._lost = False
        # 1枚でも渡したか
        self.started = False

    def put(self, frame: bytes) -> None:
        self._frame = frame
        self.started = True
        self._ready.set()

    def answer(self, pong: str) -> None:
        self._pong = pong
        self._ready.set()

    def end(self) -> None:
        self._lost = True
        self._ready.set()

    async def get(self) -> bytes | str:
        while True:
            if self._lost:
                raise Closed(WS_GOING_AWAY)
            if self._pong is not None:
                pong, self._pong = self._pong, None
                return pong
            if self._frame is not None:
                frame, self._frame = self._frame, None
                return frame
            self._ready.clear()
            await self._ready.wait()


class VideoHub:
    """見ている端末がいる間だけ、video.sock につなぐ。

    behavior は、つながっている間だけ画像を作る。
    """

    def __init__(self, path: Path) -> None:
        self._path = path
        self._viewers: set[Viewer] = set()
        self._relaying: asyncio.Task[None] | None = None

    @contextlib.contextmanager
    def watching(self) -> Iterator[Viewer]:
        viewer = Viewer()
        self._viewers.add(viewer)
        if self._relaying is None:
            self._relaying = asyncio.create_task(self._relay())
        try:
            yield viewer
        finally:
            self._viewers.discard(viewer)
            if not self._viewers and self._relaying is not None:
                self._relaying.cancel()
                self._relaying = None

    async def _relay(self) -> None:
        while True:
            try:
                reader, writer = await asyncio.open_unix_connection(self._path)
            except OSError:
                await asyncio.sleep(Ipc.RECONNECT_INTERVAL_MS / 1000)
                continue
            try:
                while (frame := await read_packed(reader)) is not None:
                    for viewer in self._viewers:
                        viewer.put(frame)
            except (FramingError, OSError) as error:
                logger.warning("video.broken", extra={"detail": str(error)})
            finally:
                writer.transport.abort()
            # behavior が起動し直すと、連番が最初に戻る。端末にもつなぎ直させ、
            # 「連番が戻ったら古い画像」という端末の判定を、1つの接続の中だけで済ませる
            for viewer in self._viewers:
                if viewer.started:
                    viewer.end()
            await asyncio.sleep(Ipc.RECONNECT_INTERVAL_MS / 1000)


async def run_video(websocket: WebSocket, hub: VideoHub) -> None:
    """操縦権には触れない。ここの ping は、操縦している端末が生きている証拠にしない（OQ-23）。"""
    with hub.watching() as viewer:
        async with asyncio.TaskGroup() as group:
            group.create_task(_send(websocket, viewer))
            while True:
                try:
                    message = parse_client(parse_object(await receive_text(websocket)))
                except ValueError:
                    continue
                if isinstance(message, Ping):
                    pong = {"v": Protocol.VERSION, "type": "pong", "t": message.t}
                    viewer.answer(json.dumps(pong))


async def _send(websocket: WebSocket, viewer: Viewer) -> None:
    while True:
        message = await viewer.get()
        try:
            async with asyncio.timeout(Video.SEND_TIMEOUT_MS / 1000):
                if isinstance(message, str):
                    await websocket.send_text(message)
                else:
                    await websocket.send_bytes(message)
        except TimeoutError as error:
            logger.warning("video.stalled")
            raise Closed(WS_GOING_AWAY) from error
