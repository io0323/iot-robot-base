"""HTTP と WebSocket の受付。"""

import asyncio
import contextlib
import logging
from collections.abc import AsyncIterator, Awaitable, Callable

from fastapi import FastAPI, Request, WebSocket
from fastapi.responses import JSONResponse
from robot_base_common.constants import Protocol
from robot_base_common.messages import ErrorCode
from starlette.websockets import WebSocketDisconnect

from .auth import Authenticator
from .gateway import Gateway
from .idempotency import IdempotencyStore
from .session import Closed, ControlSession, run_video
from .settings import DISPLAY_NAME, VERSION, Settings

logger = logging.getLogger(__name__)

# 後のフェーズで作る API。成功したように見せず、今はできないと返す
_LATER: list[tuple[str, list[str]]] = [
    ("/v1/route", ["GET", "PUT"]),
    ("/v1/runs", ["GET", "DELETE"]),
    ("/v1/runs/{id}", ["GET"]),
    ("/v1/photos/{id}", ["GET"]),
    ("/v1/actions", ["GET"]),
    ("/v1/actions/{id}", ["PUT", "DELETE"]),
    ("/v1/clients/self", ["DELETE"]),
]


def _error(status: int, code: ErrorCode, message: str) -> JSONResponse:
    return JSONResponse({"code": code, "message": message}, status_code=status)


def create_app(settings: Settings) -> FastAPI:
    gateway = Gateway(settings.runtime_dir, settings.max_linear_mps)
    auth = Authenticator(settings.dev_token)
    results = IdempotencyStore()
    connected = {"control": 0, "video": 0}

    @contextlib.asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        task = asyncio.create_task(gateway.run())
        yield
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task

    # 同じ LAN に API の一覧を公開しない
    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(404)
    async def not_found(_request: Request, _error_: Exception) -> JSONResponse:
        return _error(404, "NOT_FOUND", "no such path")

    @app.get("/v1/info")
    async def info() -> dict[str, object]:
        return {
            "robot_id": settings.robot_id,
            "name": DISPLAY_NAME,
            "version": VERSION,
            "protocol": Protocol.VERSION,
            "pairing_open": False,
        }

    @app.post("/v1/pair")
    async def pair() -> JSONResponse:
        return _error(409, "INVALID_STATE", "pairing is not implemented yet")

    async def later(request: Request) -> JSONResponse:
        if auth.client_id(request.headers.get("authorization")) is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        return _error(409, "INVALID_STATE", "not implemented yet")

    for path, methods in _LATER:
        app.add_api_route(path, later, methods=methods)

    async def serve(
        websocket: WebSocket, kind: str, session: Callable[[str], Awaitable[None]]
    ) -> None:
        if connected[kind] >= Protocol.WS_MAX_CLIENTS:
            # 閉じるコードが仕様にないため、接続を確立する前に断る
            logger.warning("ws.too_many", extra={"kind": kind})
            await websocket.close()
            return
        connected[kind] += 1
        code: int | None = None
        try:
            # 理由のコードを届けるには、一度接続を確立する必要がある
            await websocket.accept()
            client_id = auth.client_id(websocket.headers.get("authorization"))
            if client_id is None:
                raise Closed(Protocol.WS_CLOSE_UNAUTHORIZED)
            if websocket.headers.get("x-protocol-version") != str(Protocol.VERSION):
                raise Closed(Protocol.WS_CLOSE_VERSION_MISMATCH)
            logger.info("ws.opened", extra={"kind": kind, "client_id": client_id})
            try:
                await session(client_id)
            except* Closed as group:
                error = group.exceptions[0]
                while isinstance(error, BaseExceptionGroup):
                    error = error.exceptions[0]
                code = error.code
            except* (WebSocketDisconnect, RuntimeError, OSError) as group:
                # 切れた後の送信は、サーバーの実装により RuntimeError になる
                logger.info("ws.disconnected", extra={"kind": kind, "detail": repr(group)})
        except Closed as error:
            code = error.code
        except WebSocketDisconnect:
            logger.info("ws.disconnected", extra={"kind": kind})
        finally:
            connected[kind] -= 1
        if code is not None:
            logger.info("ws.closing", extra={"kind": kind, "code": code})
            with contextlib.suppress(RuntimeError, WebSocketDisconnect):
                await websocket.close(code)

    @app.websocket("/v1/control")
    async def control(websocket: WebSocket) -> None:
        await serve(
            websocket,
            "control",
            lambda client_id: ControlSession(websocket, client_id, gateway, results).run(),
        )

    @app.websocket("/v1/video")
    async def video(websocket: WebSocket) -> None:
        await serve(websocket, "video", lambda _client_id: run_video(websocket))

    return app
