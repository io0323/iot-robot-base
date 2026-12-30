"""シミュレーターの試験で使う、操縦する端末の代わりと、走行の記録の読み取り。"""

import asyncio
import contextlib
import json
import math
import subprocess
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any, Self, TextIO

import httpx
from robot_base_common.constants import Drive, Protocol
from websockets.asyncio.client import ClientConnection, connect
from websockets.exceptions import ConnectionClosed, WebSocketException

SIMULATOR = Path(__file__).resolve().parent
ROOT = SIMULATOR.parent
API = "127.0.0.1:8080"
SIM = "http://127.0.0.1:8090"
STARTUP_LIMIT_S = 30
PING_INTERVAL_S = Protocol.PING_INTERVAL_MS / 1000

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


def compose_logs() -> str:
    return compose_output("logs", "--no-color")


def compose_output(*arguments: str) -> str:
    return subprocess.run(  # noqa: S603
        ["docker", "compose", "-f", str(SIMULATOR / "compose.yaml"), *arguments],  # noqa: S607
        check=True,
        cwd=ROOT,
        capture_output=True,
        text=True,
    ).stdout


def start_simulator() -> float:
    """作り直して起動し、起動を始めた時刻を返す。"""
    compose("down", "--volumes", "--remove-orphans")
    started = time.monotonic()
    subprocess.run(["make", "sim-up"], check=True, cwd=ROOT)  # noqa: S607
    return started


def save_logs(name: str) -> None:
    log = SIMULATOR / "build" / name
    log.parent.mkdir(exist_ok=True)
    log.write_text(compose_logs(), encoding="utf-8")
    print(f"ログ: {log.relative_to(ROOT)}")


def read_token() -> str:
    for line in (SIMULATOR / ".env").read_text(encoding="utf-8").splitlines():
        name, _, value = line.partition("=")
        if name == "ROBOT_BASE_DEV_TOKEN":
            return value
    raise Failure("simulator/.env has no token")


def read_pairing_secret() -> str:
    return (SIMULATOR / ".pairing.secret").read_text(encoding="utf-8").strip()


def connect_control(token: str | None, version: str = "1") -> connect:
    headers = {"X-Protocol-Version": version}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    return connect(f"ws://{API}/v1/control", additional_headers=headers)


class Room:
    """仮想の部屋の操作と記録。"""

    def __init__(self, http: httpx.AsyncClient) -> None:
        self._http = http

    async def fault(self, command: str) -> None:
        response = await self._http.post(f"{SIM}/faults", json={"command": command})
        check(response.status_code == 200, f"{command}: {response.text}")

    async def state(self) -> Message:
        state: Message = (await self._http.get(f"{SIM}/state")).json()
        return state

    async def place(self, x_m: float = 0.0) -> None:
        for _ in range(20):
            response = await self._http.post(f"{SIM}/reset", json={"x_m": x_m})
            if response.status_code == 200:
                return
            await asyncio.sleep(0.1)  # 止まりきるのを待つ
        raise Failure(f"reset: {response.text}")

    async def trace(self, since_ns: int = 0) -> "Trace":
        response = await self._http.get(f"{SIM}/trace", params={"since_ns": since_ns})
        return Trace(response.json())


class Trace:
    def __init__(self, data: Message) -> None:
        self.now_ns: int = data["now_ns"]
        self.last_from_app_ns: int | None = data["last_from_app_ns"]
        self.faults: list[Message] = data["faults"]
        self.rows: list[Message] = [
            dict(zip(data["columns"], row, strict=True)) for row in data["rows"]
        ]

    def fault_ns(self, command: str) -> int:
        times: list[int] = [f["at_ns"] for f in self.faults if f["command"] == command]
        check(bool(times), f"no record of {command}")
        return times[-1]

    def signal_ns(self, command: str) -> int:
        """プロセスへ信号を送る直前の時刻。"""
        [*_, fault] = [f for f in self.faults if f["command"] == command] or [{}]
        check(bool(fault.get("signal")), f"no signal for {command}")
        before_ns: int = fault["signal"]["before_ns"]
        return before_ns

    def signal_delay(self, command: str, measured_ms: float) -> str:
        """頼んだ時刻から測った値と、信号を送り終えるまでの時間。遅れの原因を見分けるための記録。"""
        before_ns = self.signal_ns(command)
        requested_ns = self.fault_ns(command)
        [*_, fault] = [f for f in self.faults if f["command"] == command]
        waited_ms = (before_ns - requested_ns) / 1e6
        sent_ms = (fault["signal"]["after_ns"] - before_ns) / 1e6
        return (
            f"頼んだ時刻からは {measured_ms + waited_ms:.0f} ms"
            f"（信号まで {waited_ms:.1f} ms、送るのに {sent_ms:.1f} ms）"
        )

    def since(self, at_ns: int) -> list[Message]:
        return [row for row in self.rows if row["at_ns"] >= at_ns]

    def before(self, at_ns: int, span_ms: int) -> list[Message]:
        return [row for row in self.rows if at_ns - span_ms * 1_000_000 <= row["at_ns"] < at_ns]

    def first_ms(self, at_ns: int, accept: Callable[[Message], bool]) -> float:
        """at_ns から、条件に合う最初の記録までの時間。なければ無限大。"""
        for row in self.since(at_ns):
            if accept(row):
                return float(row["at_ns"] - at_ns) / 1e6
        return float("inf")

    def slowing_ms(self, at_ns: int) -> float:
        """減速の開始。左右どちらかの出力が、直前の範囲から明らかに 0 へ近づいたとき。

        片方の車輪が固着すると、その車輪の出力は上がるので、左右を別々に見る。
        """
        wheels = ("left_output", "right_output")
        before = self.before(at_ns, 200)
        check(bool(before), "no record before the fault")
        level = {wheel: min(abs(row[wheel]) for row in before) - 0.05 for wheel in wheels}
        return self.first_ms(
            at_ns,
            lambda row: (
                row["output"] != "drive" or any(abs(row[wheel]) < level[wheel] for wheel in wheels)
            ),
        )

    def brake_ms(self, at_ns: int) -> float:
        return self.first_ms(at_ns, lambda row: row["output"] == "brake")

    def stop_ms(self, at_ns: int) -> float:
        """速さが、止まったとみなす値を最後に下回った時刻。"""
        moving = [row["at_ns"] for row in self.since(at_ns) if not is_still(row)]
        return (moving[-1] - at_ns) / 1e6 if moving else 0.0

    def distance_m(self, at_ns: int) -> float:
        rows = self.since(at_ns)
        check(bool(rows), "no record after the fault")
        first = rows[0]
        return max(math.hypot(row["x_m"] - first["x_m"], row["y_m"] - first["y_m"]) for row in rows)


def is_still(row: Message) -> bool:
    wheels = max(abs(row["left_mps"]), abs(row["right_mps"]))
    return bool(wheels < Drive.STOP_SPEED_MPS)


class Pilot:
    """操縦する端末の代わり。1つの接続で、受信、ping、走行の指令を続ける。"""

    def __init__(self, connection: ClientConnection) -> None:
        self.connection = connection
        self.status: Message = {}
        self.events: list[Message] = []
        # アプリと同じ間隔で送り続ける指令。None なら送らない
        self.command: tuple[float, float] | None = None
        self.quiet = False
        self._waiting: dict[str, asyncio.Future[Message]] = {}
        self._updated = asyncio.Condition()
        self._sequence = 0
        self._tasks: list[asyncio.Task[None]] = []

    @classmethod
    async def open(cls, token: str) -> Self:
        pilot = cls(await connect_control(token))
        pilot._tasks = [
            asyncio.create_task(run()) for run in (pilot._receive, pilot._ping, pilot._drive)
        ]
        await pilot.wait_status(lambda _status: True)
        return pilot

    async def close(self, code: int = 1000) -> None:
        self.command = None
        for task in self._tasks[1:]:
            task.cancel()
        await self.connection.close(code)
        await asyncio.gather(*self._tasks, return_exceptions=True)

    async def __aenter__(self) -> Self:
        return self

    async def __aexit__(self, *_error: object) -> None:
        await self.close()

    async def send(self, **message: Any) -> None:
        await self.connection.send(json.dumps({"v": 1, **message}))

    async def ask(self, kind: str, **fields: Any) -> str:
        """要求を送り、エラーのコードを返す。成功なら OK。"""
        request_id = str(uuid.uuid4())
        future: asyncio.Future[Message] = asyncio.get_running_loop().create_future()
        self._waiting[request_id] = future
        await self.send(type=kind, request_id=request_id, **fields)
        async with asyncio.timeout(5):
            ack = await future
        return "OK" if ack["ok"] else str(ack["error"]["code"])

    async def must(self, kind: str, **fields: Any) -> None:
        code = await self.ask(kind, **fields)
        check(code == "OK", f"{kind}: {code} ({self.status})")

    async def wait_status(self, accept: Callable[[Message], bool], timeout_s: float = 5) -> Message:
        try:
            async with asyncio.timeout(timeout_s), self._updated:
                await self._updated.wait_for(lambda: bool(self.status) and accept(self.status))
        except TimeoutError:
            raise Failure(f"status did not change as expected: {self.status}") from None
        return self.status

    async def wait_safety(self, safety: str, *reasons: str, timeout_s: float = 5) -> None:
        await self.wait_status(
            lambda status: (
                status["safety"] == safety and (not reasons or set(status["reasons"]) >= {*reasons})
            ),
            timeout_s,
        )

    async def drive(self, linear_mps: float, angular_rps: float) -> None:
        self._sequence += 1
        await self.send(
            type="drive",
            seq=self._sequence,
            linear_mps=linear_mps,
            angular_rps=angular_rps,
            ttl_ms=Drive.TTL_MAX_MS,
        )

    async def _receive(self) -> None:
        with contextlib.suppress(ConnectionClosed):
            async for text in self.connection:
                message = json.loads(text)
                if message["type"] == "ack":
                    future = self._waiting.pop(message["request_id"], None)
                    if future is not None and not future.done():
                        future.set_result(message)
                elif message["type"] == "event":
                    self.events.append(message)
                elif message["type"] == "status":
                    async with self._updated:
                        self.status = message
                        self._updated.notify_all()

    async def _ping(self) -> None:
        with contextlib.suppress(ConnectionClosed):
            while True:
                await asyncio.sleep(PING_INTERVAL_S)
                # 最後の指令の時刻を、中継の記録から読む間は送らない
                if not self.quiet:
                    await self.send(type="ping", t=0)

    async def _drive(self) -> None:
        with contextlib.suppress(ConnectionClosed):
            while True:
                if self.command is not None:
                    await self.drive(*self.command)
                await asyncio.sleep(Drive.PERIOD_MS / 1000)


async def wait_for_start(started: float, token: str, http: httpx.AsyncClient) -> str:
    while time.monotonic() - started < STARTUP_LIMIT_S:
        try:
            info = await http.get(f"http://{API}/v1/info")
            async with await Pilot.open(token) as pilot:
                # 自己診断と、behavior の接続が終わるまで待つ
                await pilot.wait_status(
                    lambda status: status["mode"] == "IDLE" and status["safety"] != "UNKNOWN",
                    timeout_s=2,
                )
            check(info.json()["protocol"] == 1, info.text)
            return f"{time.monotonic() - started:.1f} s"
        except (httpx.HTTPError, OSError, WebSocketException, TimeoutError, ValueError, Failure):
            await asyncio.sleep(0.2)
    raise Failure(f"no status within {STARTUP_LIMIT_S} s")


async def acknowledge(pilot: Pilot, timeout_s: float = 8) -> None:
    """解除と確認をして、安全状態を OK にする。条件がそろうまで繰り返す。"""
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        status = pilot.status
        if status["safety"] == "OK":
            return
        if status["safety"] == "E_STOP":
            await pilot.ask("safety.release")
        elif status["reasons"]:
            await pilot.ask("safety.ack", reasons=status["reasons"])
        await asyncio.sleep(0.25)
    raise Failure(f"still stopped: {pilot.status}")


def check_secrets(texts: dict[str, str], secrets: list[str]) -> str:
    for name, text in texts.items():
        for secret in secrets:
            # 値そのものは出さない
            check(secret not in text, f"a secret appears in {name}")
    return f"{len(secrets)} values are absent from {', '.join(texts)}"
