"""UNIX ドメインソケットの、つなぎ直す側と待ち受ける側。"""

import asyncio
import contextlib
import logging
from collections.abc import Awaitable, Callable
from pathlib import Path

from .constants import Ipc, Protocol
from .framing import FramingError, Message, encode, read_message

logger = logging.getLogger(__name__)

SOCKET_MODE = 0o660


def _try_write(writer: asyncio.StreamWriter, message: Message) -> bool:
    """待たずに書く。相手が固まって溜まった分は捨て、古い指令を後から届けない。"""
    data = encode(message)
    if writer.is_closing():
        return False
    if writer.transport.get_write_buffer_size() + len(data) > Protocol.IPC_MAX_MESSAGE_BYTES:
        return False
    writer.write(data)
    return True


async def _close(writer: asyncio.StreamWriter) -> None:
    # 固まった相手には送り残しを渡せないので、待たずに破棄する
    writer.transport.abort()
    with contextlib.suppress(OSError):
        await writer.wait_closed()


class IpcClient:
    """切れたら 200 ms ごとにつなぎ直す接続。"""

    def __init__(
        self,
        path: Path,
        on_message: Callable[[Message], None],
        on_connect: Callable[[], None] = lambda: None,
        on_disconnect: Callable[[], None] = lambda: None,
    ) -> None:
        self._path = path
        self._on_message = on_message
        self._on_connect = on_connect
        self._on_disconnect = on_disconnect
        self._writer: asyncio.StreamWriter | None = None

    @property
    def connected(self) -> bool:
        return self._writer is not None and not self._writer.is_closing()

    def send(self, message: Message) -> bool:
        return self._writer is not None and _try_write(self._writer, message)

    async def run(self) -> None:
        while True:
            try:
                reader, writer = await asyncio.open_unix_connection(self._path)
            except OSError:
                await asyncio.sleep(Ipc.RECONNECT_INTERVAL_MS / 1000)
                continue
            self._writer = writer
            logger.info("ipc.connected", extra={"socket": self._path.name})
            try:
                self._on_connect()
                while (message := await read_message(reader)) is not None:
                    self._on_message(message)
            except (FramingError, OSError) as error:
                logger.warning(
                    "ipc.broken", extra={"socket": self._path.name, "detail": str(error)}
                )
            finally:
                self._writer = None
                await _close(writer)
                self._on_disconnect()
            logger.info("ipc.disconnected", extra={"socket": self._path.name})
            await asyncio.sleep(Ipc.RECONNECT_INTERVAL_MS / 1000)


class IpcPeer:
    """待ち受ける側から見た、1つの接続。"""

    def __init__(self, writer: asyncio.StreamWriter) -> None:
        self._writer = writer

    def send(self, message: Message) -> bool:
        return _try_write(self._writer, message)


class IpcServer:
    def __init__(
        self,
        path: Path,
        on_message: Callable[[IpcPeer, Message], Awaitable[None]],
        on_disconnect: Callable[[], None] = lambda: None,
    ) -> None:
        """on_disconnect は、つながっている相手がいなくなったときに呼ぶ。"""
        self._on_disconnect = on_disconnect
        self._path = path
        self._on_message = on_message
        self._peers: set[IpcPeer] = set()

    def broadcast(self, message: Message) -> None:
        for peer in self._peers:
            peer.send(message)

    async def run(self, on_ready: Callable[[], None] = lambda: None) -> None:
        # 前回の異常終了で残ったファイルがあると待ち受けられない
        self._path.unlink(missing_ok=True)
        server = await asyncio.start_unix_server(self._serve, self._path)
        self._path.chmod(SOCKET_MODE)
        on_ready()
        try:
            await asyncio.Event().wait()
        finally:
            # serve_forever は残った接続が閉じるまで待つため、相手しだいで終了できなくなる
            server.close()
            server.abort_clients()

    async def _serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        peer = IpcPeer(writer)
        self._peers.add(peer)
        try:
            while (message := await read_message(reader)) is not None:
                await self._on_message(peer, message)
        except (FramingError, OSError) as error:
            logger.warning("ipc.broken", extra={"socket": self._path.name, "detail": str(error)})
        finally:
            self._peers.discard(peer)
            if not self._peers:
                self._on_disconnect()
            await _close(writer)
