import asyncio
import socket
import tempfile
from collections.abc import Iterator
from pathlib import Path

import pytest
from robot_base_common import service


@pytest.fixture
def receiver(monkeypatch: pytest.MonkeyPatch) -> Iterator[socket.socket]:
    # macOS では、UNIX ソケットのパスが短くないと開けない
    with (
        tempfile.TemporaryDirectory(dir="/tmp") as folder,
        socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sock,
    ):
        sock.bind(f"{folder}/n")
        sock.setblocking(False)
        monkeypatch.setenv("NOTIFY_SOCKET", f"{folder}/n")
        yield sock


def count(receiver: socket.socket) -> int:
    found = 0
    while True:
        try:
            assert receiver.recv(64) == b"READY=1\nWATCHDOG=1"
        except BlockingIOError:
            return found
        found += 1


def test_without_systemd_nothing_happens(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    monkeypatch.delenv("NOTIFY_SOCKET", raising=False)
    service.notify("READY=1")
    # 受け手がいなくても、受付を止めない
    monkeypatch.setenv("NOTIFY_SOCKET", str(tmp_path / "x"))
    service.notify("READY=1")


async def test_keeps_sending_only_while_the_loop_runs(
    receiver: socket.socket, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(service, "INTERVAL_S", 0.01)
    task = asyncio.create_task(service.keep_alive())
    await asyncio.sleep(0.1)
    assert count(receiver) >= 3
    task.cancel()
    await asyncio.sleep(0.05)
    assert count(receiver) == 0
