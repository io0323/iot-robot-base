"""部屋の状態の表示と、故障の操作。開発機からだけ使う。"""

import asyncio
import time
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Annotated, Any

from fastapi import FastAPI
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from robot_base_common.framing import FramingError, Message, encode, read_message

from . import faults, scene
from .proxy import Proxy
from .simulation import Simulation

SUPERVISOR_TIMEOUT_S = 1.0


class FaultRequest(BaseModel):
    command: str


class ResetRequest(BaseModel):
    x_m: Annotated[float, Field(ge=-1.5, le=1.5)] = 0.0


class ScenarioRequest(BaseModel):
    name: str


async def ask_supervisor(socket: Path, command: str) -> Message | None:
    """信号を送った時刻を返す。送れなければ None。"""
    try:
        async with asyncio.timeout(SUPERVISOR_TIMEOUT_S):
            reader, writer = await asyncio.open_unix_connection(socket)
            try:
                writer.write(encode({"command": command}))
                reply = await read_message(reader)
            finally:
                writer.close()
    except (OSError, TimeoutError, FramingError):
        return None
    if reply is None or reply.get("ok") is not True:
        return None
    return {name: reply[name] for name in ("before_ns", "after_ns")}


def create_app(
    simulation: Simulation,
    proxy: Proxy,
    control_process: Callable[[str], Awaitable[Message | None]],
    is_camera_ready: Callable[[], bool] = lambda: True,
) -> FastAPI:
    app = FastAPI(title="robot-base simulator")

    @app.get("/state")
    async def get_state() -> dict[str, Any]:
        return {**simulation.state(), "camera_ready": is_camera_ready()}

    @app.get("/trace")
    async def get_trace(since_ns: int = 0) -> dict[str, Any]:
        """直近60秒の記録。時刻は、この部屋の単調時計。

        wall_ms だけは、映像の撮影時刻と比べるための壁時計。
        """
        return {
            **simulation.trace(since_ns),
            "last_from_app_ns": proxy.last_from_app_ns,
            "wall_ms": time.time() * 1000,
        }

    @app.post("/reset")
    async def post_reset(request: ResetRequest) -> JSONResponse:
        ok = simulation.reset_position(request.x_m)
        return JSONResponse({"ok": ok}, status_code=200 if ok else 409)

    @app.post("/scenario")
    async def post_scenario(request: ScenarioRequest) -> JSONResponse:
        try:
            scenario = scene.load(request.name)
        except scene.ScenarioError as error:
            return JSONResponse({"ok": False, "message": str(error)}, status_code=422)
        ok = simulation.use(scenario)
        return JSONResponse({"ok": ok}, status_code=200 if ok else 409)

    @app.post("/faults")
    async def post_fault(request: FaultRequest) -> JSONResponse:
        try:
            fault = faults.parse(request.command)
        except faults.FaultError as error:
            return JSONResponse({"ok": False, "message": str(error)}, status_code=422)
        # 起こす前の時刻にする。起こす処理にかかった時間を、停止が早かったことにしない
        record = simulation.record_fault(request.command)
        if isinstance(fault, faults.NetDrop):
            return JSONResponse({"ok": True, "dropped": proxy.drop()})
        if isinstance(fault, faults.WorldFault):
            simulation.cause(fault)
            return JSONResponse({"ok": True})
        signaled = await control_process(request.command)
        record["signal"] = signaled
        return JSONResponse({"ok": bool(signaled)}, status_code=200 if signaled else 503)

    return app
