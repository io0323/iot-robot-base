"""部屋の状態の表示と、故障の操作。開発機からだけ使う。"""

import asyncio
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

from fastapi import FastAPI
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from robot_base_common.framing import FramingError, encode, read_message

from . import faults

SUPERVISOR_TIMEOUT_S = 1.0


class FaultRequest(BaseModel):
    command: str


async def ask_supervisor(socket: Path, command: str) -> bool:
    try:
        async with asyncio.timeout(SUPERVISOR_TIMEOUT_S):
            reader, writer = await asyncio.open_unix_connection(socket)
            try:
                writer.write(encode({"command": command}))
                reply = await read_message(reader)
            finally:
                writer.close()
    except (OSError, TimeoutError, FramingError):
        return False
    return reply is not None and reply.get("ok") is True


def create_app(
    state: Callable[[], dict[str, Any]],
    drop: Callable[[], int],
    control_process: Callable[[str], Awaitable[bool]],
) -> FastAPI:
    app = FastAPI(title="robot-base simulator")

    @app.get("/state")
    async def get_state() -> dict[str, Any]:
        return state()

    @app.post("/faults")
    async def post_fault(request: FaultRequest) -> JSONResponse:
        try:
            fault = faults.parse(request.command)
        except faults.FaultError as error:
            return JSONResponse({"ok": False, "message": str(error)}, status_code=422)
        if isinstance(fault, faults.NetDrop):
            return JSONResponse({"ok": True, "dropped": drop()})
        ok = await control_process(request.command)
        return JSONResponse({"ok": ok}, status_code=200 if ok else 503)

    return app
