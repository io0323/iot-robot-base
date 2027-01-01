"""HTTP と WebSocket の受付。"""

import asyncio
import contextlib
import json
import logging
import sqlite3
import time
from collections import defaultdict
from collections.abc import AsyncIterator, Awaitable, Callable

from fastapi import FastAPI, Request, Response, WebSocket
from fastapi.responses import FileResponse, JSONResponse
from pydantic import ValidationError
from robot_base_common import photos, service
from robot_base_common.constants import Patrol, Protocol
from robot_base_common.framing import Message, parse_object
from robot_base_common.messages import ErrorCode, PairRequest, Reply, describe
from starlette.websockets import WebSocketDisconnect

from .auth import Authenticator, PairingWindow
from .clients import ClientStore
from .gateway import Gateway
from .idempotency import IdempotencyStore
from .lease import ControlLease
from .server import CLOSE_WAIT_S, VIDEO_PATH
from .session import Closed, ControlSession
from .settings import DISPLAY_NAME, VERSION, Settings
from .video import VideoHub, run_video

logger = logging.getLogger(__name__)

# 31章「エラーコード」の表
_HTTP_STATUS: dict[ErrorCode, int] = {
    "INVALID_REQUEST": 422,
    "UNAUTHORIZED": 401,
    "PAIRING_CLOSED": 403,
    "PAIRING_FAILED": 403,
    "NOT_CONTROLLER": 403,
    "CONTROL_BUSY": 409,
    "INVALID_STATE": 409,
    "REVISION_CONFLICT": 409,
    "SAFETY_NOT_OK": 409,
    "REASON_REMAINS": 409,
    "ROUTE_INCOMPLETE": 409,
    "BATTERY_LOW": 409,
    "ACTION_INVALID": 422,
    "BUILTIN_READONLY": 403,
    "ACTION_LIMIT": 409,
    "ACTIONS_TOO_LARGE": 409,
    "ACTION_IN_USE": 409,
    "NOT_FOUND": 404,
    "BACKEND_UNAVAILABLE": 503,
}


def _error(status: int, code: ErrorCode, message: str, path: str | None = None) -> JSONResponse:
    where = {} if path is None else {"path": path}
    return JSONResponse({"code": code, "message": message, **where}, status_code=status)


def _refused(code: ErrorCode, reply: Reply) -> JSONResponse:
    return _error(_HTTP_STATUS[code], code, reply.message or "the request failed", reply.path)


async def _read_object(request: Request) -> Message:
    """JSON のオブジェクトを読む。大きすぎれば、読み切る前に断る。"""
    body = b""
    async for chunk in request.stream():
        body += chunk
        if len(body) > Protocol.HTTP_MAX_BODY_BYTES:
            raise ValueError("the body is too large")
    try:
        value = parse_object(body.decode())
        # 対になっていないサロゲートは JSON としては読めるが、behavior へ送れない
        json.dumps(value, ensure_ascii=False).encode()
    except (ValueError, RecursionError):
        # 元の例外の表示には、送られてきた値が含まれることがある
        raise ValueError("not a valid JSON object") from None
    return value


async def _read_pair_request(request: Request) -> PairRequest:
    """誤りの説明に、送られてきた秘密の値を含めない。"""
    value = await _read_object(request)
    try:
        return PairRequest.model_validate(value)
    except ValidationError as error:
        raise ValueError(describe(error)) from None


async def _until_kicked(kicked: asyncio.Event) -> None:
    await kicked.wait()
    raise Closed(Protocol.WS_CLOSE_UNAUTHORIZED)


def create_app(
    settings: Settings, clients: ClientStore, now: Callable[[], float] = time.monotonic
) -> FastAPI:
    gateway = Gateway(settings.runtime_dir, settings.max_linear_mps)
    hub = VideoHub(settings.runtime_dir / "video.sock")
    auth = Authenticator(clients, settings.dev_token)
    pairing = PairingWindow(settings.pairing_secret, now)
    lease = ControlLease(now)
    results = IdempotencyStore[Reply]()
    connected = {"control": 0, "video": 0}
    # 登録を解除した端末の接続を閉じるための合図
    kicks: defaultdict[str, set[asyncio.Event]] = defaultdict(set)

    @contextlib.asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        tasks = [asyncio.create_task(gateway.run()), asyncio.create_task(service.keep_alive())]
        yield
        for task in tasks:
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
        if lease.forget(client_id):
            # 先に空けたので、接続を閉じるときには伝わらない
            gateway.controller_lost(client_id)
        for kicked in kicks.get(client_id, ()):
            kicked.set()
        logger.info("unpair.done", extra={"client_id": client_id})
        return Response(status_code=204)

    def authorize(request: Request) -> str | None:
        return auth.client_id(request.headers.get("authorization"))

    @app.get("/v1/actions")
    async def list_actions(request: Request) -> JSONResponse:
        client_id = authorize(request)
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        reply = await gateway.list_actions(client_id)
        if reply.code is not None:
            return _refused(reply.code, reply)
        return JSONResponse(reply.body)

    @app.put("/v1/actions/{action_id}")
    async def put_action(action_id: str, request: Request) -> JSONResponse:
        client_id = authorize(request)
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        try:
            body = await _read_object(request)
        except ValueError as error:
            return _error(422, "INVALID_REQUEST", str(error))
        # 版を知らない端末の保存を、新しいものとして受け取らない
        revision = body.get("revision", 0)
        if revision is not None and (type(revision) is not int or revision < 1):
            return _error(422, "INVALID_REQUEST", "revision must be a number or null", "revision")
        definition = body.get("definition")
        if not isinstance(definition, dict) or definition.get("id") != action_id:
            return _error(422, "INVALID_REQUEST", "id differs from the path", "definition.id")
        reply = await gateway.put_action(client_id, revision, definition)
        if reply.code is not None:
            return _refused(reply.code, reply)
        return JSONResponse(reply.body)

    @app.delete("/v1/actions/{action_id}")
    async def delete_action(action_id: str, request: Request) -> Response:
        client_id = authorize(request)
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        reply = await gateway.delete_action(client_id, action_id)
        if reply.code is not None:
            return _refused(reply.code, reply)
        return Response(status_code=204)

    async def relay(request: Request, ask: Callable[[str], Awaitable[Reply]]) -> JSONResponse:
        """トークンを確かめてから behavior に頼み、結果をそのまま返す。"""
        client_id = authorize(request)
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        reply = await ask(client_id)
        if reply.code is not None:
            return _refused(reply.code, reply)
        return JSONResponse(reply.body)

    @app.get("/v1/route")
    async def get_route(request: Request) -> JSONResponse:
        return await relay(request, gateway.get_route)

    @app.put("/v1/route")
    async def put_route(request: Request) -> JSONResponse:
        async def ask(client_id: str) -> Reply:
            try:
                route = await _read_object(request)
            except ValueError as error:
                return Reply("INVALID_REQUEST", str(error))
            return await gateway.put_route(client_id, route)

        return await relay(request, ask)

    @app.get("/v1/runs")
    async def list_runs(request: Request) -> JSONResponse:
        async def ask(client_id: str) -> Reply:
            limit = request.query_params.get("limit", str(Patrol.RUNS_PAGE_MAX))
            if limit not in map(str, range(1, Patrol.RUNS_PAGE_MAX + 1)):
                detail = f"limit must be 1 to {Patrol.RUNS_PAGE_MAX}"
                return Reply("INVALID_REQUEST", detail, "limit")
            return await gateway.list_runs(
                client_id, request.query_params.get("before") or None, int(limit)
            )

        return await relay(request, ask)

    @app.get("/v1/runs/{run_id}")
    async def get_run(run_id: str, request: Request) -> JSONResponse:
        return await relay(request, lambda client_id: gateway.get_run(client_id, run_id))

    @app.delete("/v1/runs")
    async def delete_runs(request: Request) -> JSONResponse:
        return await relay(request, gateway.delete_runs)

    @app.get("/v1/photos/{photo_id}")
    async def get_photo(photo_id: str, request: Request) -> Response:
        client_id = authorize(request)
        if client_id is None:
            return _error(401, "UNAUTHORIZED", "a valid token is required")
        reply = await gateway.find_photo(client_id, photo_id)
        if reply.code is not None:
            return _refused(reply.code, reply)
        # photo_id から場所を組み立てない。DB にある名前だけを使う
        name = (reply.body or {}).get("file_name")
        path = photos.locate(settings.data_dir, name) if isinstance(name, str) else None
        if path is None or not path.is_file():
            return _error(404, "NOT_FOUND", "no such photo")
        # 端末の中の、ほかのアプリからも見える写しを作らせない
        return FileResponse(path, media_type="image/jpeg", headers={"Cache-Control": "no-store"})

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
            # 読まない相手には、閉じる知らせも渡せない。待ち続けずに切る
            with contextlib.suppress(RuntimeError, WebSocketDisconnect, TimeoutError):
                async with asyncio.timeout(CLOSE_WAIT_S):
                    await websocket.close(code)

    @app.websocket("/v1/control")
    async def control(websocket: WebSocket) -> None:
        await serve(
            websocket,
            "control",
            lambda client_id: ControlSession(websocket, client_id, gateway, results, lease).run(),
        )

    @app.websocket(VIDEO_PATH)
    async def video(websocket: WebSocket) -> None:
        await serve(websocket, "video", lambda _client_id: run_video(websocket, hub))

    return app
