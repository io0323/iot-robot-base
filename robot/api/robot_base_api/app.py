"""HTTP と WebSocket の受付。"""

import asyncio
import contextlib
import logging
import sqlite3
import time
from collections import defaultdict
from collections.abc import AsyncIterator, Awaitable, Callable

from fastapi import FastAPI, Request, Response, WebSocket
from fastapi.responses import JSONResponse
from pydantic import ValidationError
from robot_base_common.constants import Protocol
from robot_base_common.framing import parse_object
from robot_base_common.messages import ErrorCode, PairRequest, describe
from starlette.websockets import WebSocketDisconnect

from .auth import Authenticator, PairingWindow
from .clients import ClientStore
from .gateway import Gateway
from .idempotency import IdempotencyStore
from .lease import ControlLease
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
]


def _error(status: int, code: ErrorCode, message: str) -> JSONResponse:
    return JSONResponse({"code": code, "message": message}, status_code=status)


async def _read_pair_request(request: Request) -> PairRequest:
    """誤りの説明に、送られてきた秘密の値を含めない。"""
    body = b""
    async for chunk in request.stream():
        body += chunk
        if len(body) > Protocol.WS_MAX_MESSAGE_BYTES:
            raise ValueError("the body is too large")
    try:
        return PairRequest.model_validate(parse_object(body.decode()))
    except ValidationError as error:
        raise ValueError(describe(error)) from None
    except ValueError:
        raise ValueError("not a valid JSON object") from None


async def _until_kicked(kicked: asyncio.Event) -> None:
    await kicked.wait()
    raise Closed(Protocol.WS_CLOSE_UNAUTHORIZED)


def create_app(
    settings: Settings, clients: ClientStore, now: Callable[[], float] = time.monotonic
) -> FastAPI:
    gateway = Gateway(settings.runtime_dir, settings.max_linear_mps)
    auth = Authenticator(clients, settings.dev_token)
    pairing = PairingWindow(settings.pairing_secret, now)
    lease = ControlLease(now)
    results = IdempotencyStore()
    connected = {"control": 0, "video": 0}
    # 登録を解除した端末の接続を閉じるための合図
    kicks: defaultdict[str, set[asyncio.Event]] = defaultdict(set)

    @contextlib.asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        task = asyncio.create_task(gateway.run())
        yield
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task
        clients.close()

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
            "pairing_open": pairing.open,
        }

    @app.post("/v1/pair")
    async def pair(request: Request) -> JSONResponse:
        try:
            body = await _read_pair_request(request)
        except ValueError as error:
            return _error(422, "INVALID_REQUEST", str(error))
        code = pairing.check(body.secret)
        if code is not None:
            logger.warning("pair.refused", extra={"code": code})
            return _error(403, code, "pairing was refused")
        try:
            client_id, token = await clients.add(body.device_name)
        except sqlite3.Error as error:
            logger.error("pair.not_saved", extra={"detail": type(error).__name__})
            return _error(503, "BACKEND_UNAVAILABLE", "the client could not be saved")
        logger.info("pair.accepted", extra={"client_id": client_id})
        return JSONResponse({"client_id": client_id, "token": token})

    @app.delete("/v1/clients/self")
    async def unpair(request: Request) -> Response:
        client_id = auth.client_id(request.headers.get("authorization"))
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        try:
            removed = await clients.remove(client_id)
        except sqlite3.Error as error:
            logger.error("unpair.not_saved", extra={"detail": type(error).__name__})
            return _error(503, "BACKEND_UNAVAILABLE", "the client could not be removed")
        if not removed:
            return _error(409, "INVALID_STATE", "the development token is not a paired client")
        lease.forget(client_id)
        for kicked in kicks.get(client_id, ()):
            kicked.set()
        logger.info("unpair.done", extra={"client_id": client_id})
        return Response(status_code=204)

    async def later(request: Request) -> JSONResponse:
        if auth.client_id(request.headers.get("authorization")) is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        return _error(409, "INVALID_STATE", "not implemented yet")

    for path, methods in _LATER:
        app.add_api_route(path, later, methods=methods)

    async def serve(
        websocket: WebSocket, kind: str, session: Callable[[str], Awaitable[None]]
    ) -> None:
        code: int | None = None
        counted = False
        try:
            # 理由のコードを届けるには、一度接続を確立する必要がある
            await websocket.accept()
            client_id = auth.client_id(websocket.headers.get("authorization"))
            if client_id is None:
                raise Closed(Protocol.WS_CLOSE_UNAUTHORIZED)
            if websocket.headers.get("x-protocol-version") != str(Protocol.VERSION):
                raise Closed(Protocol.WS_CLOSE_VERSION_MISMATCH)
            if connected[kind] >= Protocol.WS_MAX_CLIENTS:
                raise Closed(Protocol.WS_CLOSE_TOO_MANY_CLIENTS)
            connected[kind] += 1
            counted = True
            logger.info("ws.opened", extra={"kind": kind, "client_id": client_id})
            kicked = asyncio.Event()
            kicks[client_id].add(kicked)
            try:
                async with asyncio.TaskGroup() as group:
                    group.create_task(_until_kicked(kicked))
                    await session(client_id)
            except* Closed as closed:
                error = closed.exceptions[0]
                while isinstance(error, BaseExceptionGroup):
                    error = error.exceptions[0]
                code = error.code
            except* (WebSocketDisconnect, RuntimeError, OSError) as broken:
                # 切れた後の送信は、サーバーの実装により RuntimeError になる
                logger.info("ws.disconnected", extra={"kind": kind, "detail": repr(broken)})
            finally:
                kicks[client_id].discard(kicked)
                if not kicks[client_id]:
                    del kicks[client_id]
        except Closed as error:
            code = error.code
        except WebSocketDisconnect:
            logger.info("ws.disconnected", extra={"kind": kind})
        finally:
            connected[kind] -= counted
        if code is not None:
            logger.info("ws.closing", extra={"kind": kind, "code": code})
            with contextlib.suppress(RuntimeError, WebSocketDisconnect):
                await websocket.close(code)

    @app.websocket("/v1/control")
    async def control(websocket: WebSocket) -> None:
        await serve(
            websocket,
            "control",
            lambda client_id: ControlSession(websocket, client_id, gateway, results, lease).run(),
        )

    @app.websocket("/v1/video")
    async def video(websocket: WebSocket) -> None:
        await serve(websocket, "video", lambda _client_id: run_video(websocket))

    return app
