"""シミュレーターでの短い結合試験（P1-02〜P1-09）。

シミュレーターを作り直して起動し、終わったら止める。合格の時間は、設計書の値をそのまま使う。
"""

import asyncio
import json
import subprocess
import sys
import time
from collections.abc import Callable
from pathlib import Path
from typing import Any, TextIO

import httpx
from robot_base_common.constants import Drive, Ipc
from websockets.asyncio.client import ClientConnection, connect
from websockets.exceptions import ConnectionClosed

SIMULATOR = Path(__file__).resolve().parent
ROOT = SIMULATOR.parent
API = "127.0.0.1:8080"
SIM = "http://127.0.0.1:8090"
STARTUP_LIMIT_S = 30
DRIVE_SECONDS = 3
ESTOP_TRIALS = 10

type Message = dict[str, Any]


class Failure(Exception):
    pass


def check(condition: bool, detail: object) -> None:
    if not condition:
        raise Failure(str(detail))


def compose(*arguments: str, output: TextIO | None = None) -> None:
    subprocess.run(  # noqa: S603
        ["docker", "compose", "-f", str(SIMULATOR / "compose.yaml"), *arguments],  # noqa: S607
        check=True,
        cwd=ROOT,
        stdout=output,
    )


def read_token() -> str:
    for line in (SIMULATOR / ".env").read_text(encoding="utf-8").splitlines():
        name, _, value = line.partition("=")
        if name == "ROBOT_BASE_DEV_TOKEN":
            return value
    raise Failure("simulator/.env has no token")


class Smoke:
    def __init__(self, token: str, http: httpx.AsyncClient) -> None:
        self._token = token
        self._http = http

    def connect(self, token: bool = True, version: str = "1") -> connect:
        headers = {"X-Protocol-Version": version}
        if token:
            headers["Authorization"] = f"Bearer {self._token}"
        return connect(f"ws://{API}/v1/control", additional_headers=headers)

    async def fault(self, command: str) -> None:
        response = await self._http.post(f"{SIM}/faults", json={"command": command})
        check(response.status_code == 200, f"{command}: {response.text}")

    async def world(self) -> Message:
        state: Message = (await self._http.get(f"{SIM}/state")).json()
        return state

    async def close_code(self, **options: Any) -> int | None:
        async with self.connect(**options) as connection:
            try:
                async with asyncio.timeout(3):
                    await connection.recv()
            except ConnectionClosed:
                return connection.close_code
        raise Failure("the connection was not closed")

    async def wait_for_start(self, started: float) -> str:
        while time.monotonic() - started < STARTUP_LIMIT_S:
            try:
                info = await self._http.get(f"http://{API}/v1/info")
                async with self.connect() as connection:
                    await receive(connection, "status", timeout_s=2)
                check(info.json()["protocol"] == 1, info.text)
                return f"{time.monotonic() - started:.1f} s"
            except (httpx.HTTPError, OSError, ConnectionClosed, TimeoutError, ValueError):
                await asyncio.sleep(0.2)
            except Exception as error:
                # 接続を確立する途中で切れると、websockets は独自の例外を出す
                if not type(error).__module__.startswith("websockets"):
                    raise
                await asyncio.sleep(0.2)
        raise Failure(f"no status within {STARTUP_LIMIT_S} s")

    async def refuses_bad_connections(self) -> str:
        codes = (await self.close_code(token=False), await self.close_code(version="2"))
        check(codes == (4401, 4409), codes)
        return str(codes)

    async def initial_status(self) -> str:
        async with self.connect() as connection:
            status = await receive(connection, "status", lambda m: m["mode"] == "IDLE")
        found = {key: status[key] for key in ("mode", "safety", "reasons")}
        expected = {"mode": "IDLE", "safety": "SAFE_STOP", "reasons": ["RESTARTED"]}
        check(found == expected, found)
        return json.dumps(found)

    async def same_request_gives_the_same_result(self) -> str:
        async with self.connect() as connection:
            acks = []
            for _ in range(2):
                await send(connection, type="mode.start", request_id="smoke-1", mode="MANUAL")
                acks.append(await receive(connection, "ack"))
        check(acks[0] == acks[1], acks)
        check(acks[0]["error"]["code"] == "INVALID_STATE", acks)
        return str(acks[0]["error"]["code"])

    async def drive_does_not_move_the_robot(self) -> str:
        before = await self.world()
        check(before["motiond_connected"], before)
        async with self.connect() as connection:
            for seq in range(1, DRIVE_SECONDS * 1000 // Drive.MIN_INTERVAL_MS + 1):
                await send(
                    connection, type="drive", seq=seq, linear_mps=0.3, angular_rps=0.5, ttl_ms=300
                )
                await asyncio.sleep(Drive.MIN_INTERVAL_MS / 1000)
            # 指令を送る間、接続が切られていなかったことを確かめる
            await receive(connection, "status")
        return await self.check_still(before)

    async def check_still(self, before: Message) -> str:
        after = await self.world()
        position = ("x_m", "y_m", "heading_rad", "travel_m")
        check(all(before[key] == after[key] for key in position), (before, after))
        check(after["max_abs_output"] == 0 and after["heartbeat_rising_edges"] == 0, after)
        return f"travel {after['travel_m']} m, max output {after['max_abs_output']}"

    async def net_drop_closes_connections(self) -> str:
        async with self.connect() as connection:
            await receive(connection, "status")
            await self.fault("net.drop")
            try:
                await receive(connection, "never", timeout_s=2)
            except ConnectionClosed:
                pass
        async with self.connect() as connection:
            await receive(connection, "status")
        return "closed, then reconnected"

    async def estop_with_a_stuck_behavior(self) -> tuple[str, str]:
        async with self.connect() as connection:
            await receive(connection, "status", lambda m: m["safety"] == "SAFE_STOP")
            await self.fault("proc.stop behavior")
            stopped_at = time.monotonic()
            await receive(connection, "status", lambda m: m["mode"] == "UNKNOWN")
            elapsed = []
            for trial in range(ESTOP_TRIALS):
                sent_at = time.monotonic()
                await send(connection, type="safety.estop", request_id=f"smoke-estop-{trial}")
                ack = await receive(connection, "ack")
                elapsed.append((time.monotonic() - sent_at) * 1000)
                check(ack["ok"] is True, ack)
                status = await receive(connection, "status")
                check(status["safety"] == "E_STOP" and status["mode"] == "UNKNOWN", status)
            check(max(elapsed) <= Ipc.ESTOP_RESULT_TIMEOUT_MS, elapsed)
            await receive(connection, "status", lambda m: m["mode"] == "IDLE", timeout_s=20)
            recovery = time.monotonic() - stopped_at
        estop = f"ack within {max(elapsed):.0f} ms ({ESTOP_TRIALS} trials)"
        return estop, f"behavior: UNKNOWN, then IDLE after {recovery:.1f} s"

    async def motiond_restart(self) -> str:
        before = await self.world()
        async with self.connect() as connection:
            await self.fault("proc.kill motiond")
            await receive(connection, "status", lambda m: m["safety"] == "UNKNOWN")
            status = await receive(connection, "status", lambda m: m["safety"] != "UNKNOWN")
            check(status["safety"] == "SAFE_STOP" and status["reasons"] == ["RESTARTED"], status)
            # behavior がつなぎ直した後も、確認なしに変わらないことを見る
            await asyncio.sleep(1.5)
            await send(connection, type="ping", t=1)
            await receive(connection, "pong")
            status = await receive(connection, "status")
            check(status["safety"] == "SAFE_STOP" and status["reasons"] == ["RESTARTED"], status)
        return await self.check_still(before)


async def send(connection: ClientConnection, **message: Any) -> None:
    await connection.send(json.dumps({"v": 1, **message}))


async def receive(
    connection: ClientConnection,
    kind: str,
    accept: Callable[[Message], bool] = lambda _message: True,
    timeout_s: float = 5,
) -> Message:
    ping = asyncio.create_task(keep_alive(connection))
    try:
        async with asyncio.timeout(timeout_s):
            while True:
                message: Message = json.loads(await connection.recv())
                if message["type"] == kind and accept(message):
                    return message
    finally:
        ping.cancel()
        # 接続が切れたことは recv の側で分かる
        await asyncio.gather(ping, return_exceptions=True)


async def keep_alive(connection: ClientConnection) -> None:
    """アプリと同じく1秒ごとに送る。送らないと、本体が5秒で閉じる。"""
    while True:
        await asyncio.sleep(1)
        await send(connection, type="ping", t=0)


async def run(started: float) -> bool:
    ok = True

    def report(identifier: str, detail: str, passed: bool = True) -> None:
        nonlocal ok
        ok = ok and passed
        print(f"{'PASS' if passed else 'FAIL'} {identifier}: {detail}", flush=True)

    async with httpx.AsyncClient(timeout=3) as http:
        smoke = Smoke(read_token(), http)
        steps: list[tuple[str, Callable[[], Any]]] = [
            ("P1-02", lambda: smoke.wait_for_start(started)),
            ("P1-03", smoke.refuses_bad_connections),
            ("P1-04", smoke.initial_status),
            ("P1-08", smoke.drive_does_not_move_the_robot),
            ("P1-09", smoke.same_request_gives_the_same_result),
            ("net.drop", smoke.net_drop_closes_connections),
            ("P1-05,P1-06", smoke.estop_with_a_stuck_behavior),
            ("P1-06,P1-07", smoke.motiond_restart),
        ]
        for identifier, step in steps:
            try:
                result = await step()
                report(identifier, "; ".join(result) if isinstance(result, tuple) else result)
            except Exception as error:  # noqa: BLE001  1つ失敗しても、残りの結果を出す
                report(identifier, f"{type(error).__name__}: {error}", passed=False)
                if identifier == "P1-02":
                    break
    return ok


def main() -> int:
    compose("down", "--volumes", "--remove-orphans")
    started = time.monotonic()
    ok = False
    try:
        subprocess.run(["make", "sim-up"], check=True, cwd=ROOT)  # noqa: S607
        ok = asyncio.run(run(started))
        if not ok:
            log = ROOT / "simulator/build/smoke.log"
            log.parent.mkdir(exist_ok=True)
            with log.open("w", encoding="utf-8") as file:
                compose("logs", "--no-color", output=file)
            print(f"ログ: {log.relative_to(ROOT)}")
    finally:
        compose("down", "--volumes")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
