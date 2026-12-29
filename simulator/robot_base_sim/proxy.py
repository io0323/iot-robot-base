"""アプリと robot-api の間に入る中継。本体のコードに手を入れずに、通信断を起こす。"""

import asyncio
import contextlib
import time
from collections.abc import Callable

CHUNK_BYTES = 65536


class Proxy:
    def __init__(self, target_host: str, target_port: int) -> None:
        self._target = (target_host, target_port)
        self._writers: set[asyncio.StreamWriter] = set()
        # アプリから本体への通信が、最後に通った時刻。停止までの時間を測る基準にする
        self.last_from_app_ns: int | None = None

    async def run(self, host: str, port: int) -> None:
        server = await asyncio.start_server(self._serve, host, port)
        try:
            await asyncio.Event().wait()
        finally:
            server.close()
            self.drop()

    def drop(self) -> int:
        """今ある接続をすべて切る。新しい接続は受け付ける。"""
        dropped = len(self._writers)
        for writer in self._writers:
            writer.transport.abort()
        return dropped

    def _passed(self) -> None:
        self.last_from_app_ns = time.monotonic_ns()

    async def _serve(
        self, app_reader: asyncio.StreamReader, app_writer: asyncio.StreamWriter
    ) -> None:
        self._writers.add(app_writer)
        robot_writer: asyncio.StreamWriter | None = None
        try:
            robot_reader, robot_writer = await asyncio.open_connection(*self._target)
            self._writers.add(robot_writer)
            # 片方が閉じたら、もう片方も閉じる
            _, pending = await asyncio.wait(
                [
                    asyncio.create_task(_copy(app_reader, robot_writer, self._passed)),
                    asyncio.create_task(_copy(robot_reader, app_writer)),
                ],
                return_when=asyncio.FIRST_COMPLETED,
            )
            for task in pending:
                task.cancel()
        except OSError:
            pass  # robot-api が起動していない。下で接続を閉じて知らせる
        finally:
            for writer in (app_writer, robot_writer):
                if writer is not None:
                    self._writers.discard(writer)
                    writer.close()


async def _copy(
    reader: asyncio.StreamReader,
    writer: asyncio.StreamWriter,
    passed: Callable[[], None] = lambda: None,
) -> None:
    with contextlib.suppress(OSError):
        while data := await reader.read(CHUNK_BYTES):
            passed()
            writer.write(data)
            await writer.drain()
