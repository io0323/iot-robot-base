"""uvicorn の設定。試験でも同じものを使う。"""

import asyncio
import socket
from typing import Any

from robot_base_common.constants import Protocol, Video
from uvicorn._types import ASGISendEvent
from uvicorn.protocols.websockets.websockets_sansio_impl import WebSocketsSansIOProtocol
from websockets.http11 import Request

VIDEO_PATH = "/v1/video"
# 閉じる知らせが届くのを待つ時間。読まない相手のために、接続を残し続けない
CLOSE_WAIT_S = 1.0


class BoundedWebSocket(WebSocketsSansIOProtocol):
    """映像の接続で、送り終えていない古い画像を溜めない。

    何もしなければ、OS が数 MB まで溜め、遅い端末には何秒も前の映像が届く。
    """

    _bounded = False

    def handle_connect(self, event: Request) -> None:
        if event.path.partition("?")[0] == VIDEO_PATH:
            self._bounded = True
            self.transport.set_write_buffer_limits(high=0)
            self.transport.get_extra_info("socket").setsockopt(
                socket.SOL_SOCKET, socket.SO_SNDBUF, Video.SEND_BUFFER_BYTES
            )
        super().handle_connect(event)

    async def send(self, message: ASGISendEvent) -> None:
        await super().send(message)
        if self._bounded:
            # OS に渡るまで待つ。先に戻ると、待つ間に古くなる1枚を、次に送るものとして選んでしまう
            await self.writable.wait()

    async def run_asgi(self) -> None:
        try:
            await super().run_asgi()
        finally:
            if self.transport.get_write_buffer_size() > 0:
                asyncio.get_running_loop().call_later(CLOSE_WAIT_S, self.transport.abort)


OPTIONS: dict[str, Any] = {
    "ws": BoundedWebSocket,
    # JPEG は縮まない。圧縮すると、緊急停止と同じループの時間を使うだけになる
    "ws_per_message_deflate": False,
    # 上限ちょうどにすると、4413 ではなくライブラリの 1009 で閉じてしまう
    "ws_max_size": Protocol.IPC_MAX_MESSAGE_BYTES,
    "log_config": None,
    "access_log": False,
}
