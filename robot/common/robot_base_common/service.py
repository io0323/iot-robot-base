"""systemd への、起動の通知と監視の合図。systemd から起動していなければ、何もしない。"""

import asyncio
import contextlib
import os
import socket

# 監視の時間（10秒）に、十分間に合う間隔
INTERVAL_S = 2.0


def notify(state: str) -> None:
    path = os.environ.get("NOTIFY_SOCKET")
    if not path:
        return
    address = "\0" + path[1:] if path.startswith("@") else path
    with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sender:
        sender.setblocking(False)
        # 送れなければ、systemd が再起動する
        with contextlib.suppress(OSError):
            sender.sendto(state.encode(), address)


async def keep_alive() -> None:
    """受付と同じイベントループで送る。ループが固まれば届かなくなり、再起動される。"""
    while True:
        notify("READY=1\nWATCHDOG=1")
        await asyncio.sleep(INTERVAL_S)
