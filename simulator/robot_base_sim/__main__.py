import asyncio
import os
import time
from functools import partial
from pathlib import Path

import uvicorn
from robot_base_common import jsonlog
from robot_base_common.constants import Protocol

from .camera import CameraServer
from .proxy import Proxy
from .simulation import Simulation
from .web import ask_supervisor, create_app

ANY_HOST = "0.0.0.0"  # noqa: S104  コンテナの中。外への公開範囲は compose.yaml で決める
WEB_PORT = 8090


async def run() -> None:
    directory = Path(os.environ.get("ROBOT_BASE_SIM_DIR", "/run/robot-base-sim"))
    simulation = Simulation(time.monotonic())
    proxy = Proxy(os.environ.get("ROBOT_BASE_ROBOT_HOST", "robot"), Protocol.PORT)
    camera = CameraServer(directory / "camera.sock", simulation.view, simulation.camera_works)
    app = create_app(
        simulation,
        proxy,
        partial(ask_supervisor, directory / "supervisor.sock"),
        lambda: camera.ready,
    )
    config = uvicorn.Config(app, host=ANY_HOST, port=WEB_PORT, log_config=None, access_log=False)
    async with asyncio.TaskGroup() as group:
        background = [
            group.create_task(simulation.run(directory / "world.sock")),
            group.create_task(camera.run()),
            group.create_task(proxy.run(ANY_HOST, Protocol.PORT)),
        ]
        # uvicorn は停止の信号を受けると戻る。残りも一緒に終える
        await uvicorn.Server(config).serve()
        for task in background:
            task.cancel()


def main() -> None:
    jsonlog.configure("sim")
    asyncio.run(run())


if __name__ == "__main__":
    main()
