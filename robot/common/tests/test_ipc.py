import asyncio
import contextlib
import tempfile
import time
from collections.abc import AsyncIterator, Callable, Iterator
from pathlib import Path

import pytest
from robot_base_common.constants import Protocol
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient, IpcPeer, IpcServer


@pytest.fixture
def path() -> Iterator[Path]:
    # pytest の tmp_path は長く、UNIX ソケットのパスの上限を超えることがある
    with tempfile.TemporaryDirectory(prefix="rb") as directory:
        yield Path(directory) / "test.sock"


@contextlib.asynccontextmanager
async def running(*coroutines: object) -> AsyncIterator[None]:
    tasks = [asyncio.ensure_future(item) for item in coroutines]  # type: ignore[call-overload]
    try:
        yield
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def until(condition: Callable[[], bool], timeout_s: float = 2.0) -> None:
    async with asyncio.timeout(timeout_s):
        while not condition():
            await asyncio.sleep(0.005)


async def echo(peer: IpcPeer, message: Message) -> None:
    peer.send(message)


async def test_reconnects_after_the_server_restarts(path: Path) -> None:
    received: list[Message] = []
    disconnects: list[float] = []
    client = IpcClient(
        path, received.append, on_disconnect=lambda: disconnects.append(time.monotonic())
    )
    async with running(client.run()):
        assert client.send({"type": "lost"}) is False
        async with running(IpcServer(path, echo).run()):
            await until(lambda: client.connected)
            assert client.send({"n": 1})
            await until(lambda: received == [{"n": 1}])
        await until(lambda: len(disconnects) == 1)
        async with running(IpcServer(path, echo).run()):
            await until(lambda: client.connected)
            assert time.monotonic() - disconnects[0] >= 0.19
            client.send({"n": 2})
            await until(lambda: received[-1] == {"n": 2})


async def test_send_never_blocks_when_the_peer_is_stuck(path: Path) -> None:
    blocker = asyncio.Event()

    async def stuck(_peer: IpcPeer, _message: Message) -> None:
        await blocker.wait()

    client = IpcClient(path, lambda _message: None)
    async with running(IpcServer(path, stuck).run(), client.run()):
        await until(lambda: client.connected)
        big = {"a": "x" * (Protocol.IPC_MAX_MESSAGE_BYTES // 4)}
        assert [client.send(big) for _ in range(8)][-1] is False
        blocker.set()
