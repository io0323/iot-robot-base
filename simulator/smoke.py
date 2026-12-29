"""シミュレーターでの短い結合試験（P1-02〜P1-09 と、P2a の操縦）。

シミュレーターを作り直して起動し、終わったら止める。合格の値は、設計書の値をそのまま使う。
"""

import asyncio
import hashlib
import json
import sys
import time
from collections.abc import Callable
from typing import Any

import httpx
from robot_base_common.constants import Ipc
from sim_client import (
    API,
    SIM,
    Failure,
    Message,
    Pilot,
    Room,
    acknowledge,
    check,
    check_secrets,
    compose,
    compose_logs,
    connect_control,
    is_still,
    read_pairing_secret,
    read_token,
    save_logs,
    start_simulator,
    wait_for_start,
)
from websockets.exceptions import ConnectionClosed

ESTOP_TRIALS = 10
TARGET_MPS = 0.3
MAX_MPS = 0.345
SETTLED_ERROR = 0.05


async def until_accepted(pilot: Pilot, kind: str, **fields: Any) -> None:
    """自己診断などの条件がそろうまで、同じ操作を繰り返す。"""
    for _ in range(20):
        if await pilot.ask(kind, **fields) == "OK":
            return
        await asyncio.sleep(0.2)
    raise Failure(f"{kind} is refused: {pilot.status}")


class Smoke:
    def __init__(self, token: str, http: httpx.AsyncClient) -> None:
        self._token = token
        self._http = http
        self._room = Room(http)
        self._secrets = [token, read_pairing_secret()]

    async def close_code(self, token: str | None, version: str = "1") -> int | None:
        async with connect_control(token, version) as connection:
            try:
                async with asyncio.timeout(3):
                    await connection.recv()
            except ConnectionClosed:
                return connection.close_code
        raise Failure("the connection was not closed")

    async def refuses_bad_connections(self) -> str:
        codes = (await self.close_code(None), await self.close_code(self._token, version="2"))
        check(codes == (4401, 4409), codes)
        return str(codes)

    async def initial_status(self) -> str:
        async with await Pilot.open(self._token) as pilot:
            status = await pilot.wait_status(lambda s: s["mode"] == "IDLE")
            found = {key: status[key] for key in ("mode", "safety", "reasons", "controller")}
        expected = {
            "mode": "IDLE",
            "safety": "SAFE_STOP",
            "reasons": ["RESTARTED"],
            "controller": "none",
        }
        check(found == expected, found)
        state = await self._room.state()
        check(state["travel_m"] == 0 and state["max_abs_output"] == 0, state)
        return json.dumps(found)

    async def same_request_gives_the_same_result(self) -> str:
        async with connect_control(self._token) as connection:
            acks = []
            for _ in range(2):
                await connection.send(
                    json.dumps(
                        {"v": 1, "type": "mode.start", "request_id": "smoke-1", "mode": "MANUAL"}
                    )
                )
                while (message := json.loads(await connection.recv()))["type"] != "ack":
                    pass
                acks.append(message)
        check(acks[0] == acks[1], acks)
        check(acks[0]["error"]["code"] == "NOT_CONTROLLER", acks)
        return str(acks[0]["error"]["code"])

    async def every_confirmation_is_required(self) -> str:
        """P2a-06、P2a-10。確認と解除のどれかを省くと、始められず、動かない。"""
        before = await self._room.state()
        async with await Pilot.open(self._token) as pilot:
            await pilot.must("control.acquire")
            pilot.command = (TARGET_MPS, 0.5)

            async def refused(step: str) -> None:
                code = await pilot.ask("mode.start", mode="MANUAL")
                check(code == "SAFETY_NOT_OK", f"{step}: {code}")

            await refused("without ack")
            await pilot.must("safety.estop")
            await pilot.wait_safety("E_STOP")
            await until_accepted(pilot, "safety.ack", reasons=["RESTARTED"])
            await refused("without release")
            await pilot.must("safety.release")
            await acknowledge(pilot)
            await pilot.must("safety.estop")
            await self._room.fault("proc.kill motiond")
            await pilot.wait_safety("E_STOP", "APP_ESTOP", "RESTARTED")
            await until_accepted(pilot, "safety.release")
            await pilot.wait_safety("SAFE_STOP", "RESTARTED")
            await refused("release without ack")
            pilot.command = None
        await self.check_still(before)
        return "mode.start was refused at every step"

    async def drives_in_every_direction(self) -> str:
        """P2a-02、P2a-03。"""
        async with await Pilot.open(self._token) as pilot:
            await pilot.must("control.acquire")
            await acknowledge(pilot)
            await pilot.must("mode.start", mode="MANUAL")
            start_ns = (await self._room.trace(2**62)).now_ns
            pilot.command = (TARGET_MPS, 0.0)
            await asyncio.sleep(3)
            forward = (await self._room.trace(start_ns)).rows
            fastest = max(row["speed_mps"] for row in forward)
            settled = [row["speed_mps"] for row in forward[-200:]]  # 最後の1秒
            error = max(abs(speed - TARGET_MPS) / TARGET_MPS for speed in settled)
            check(fastest <= MAX_MPS and error <= SETTLED_ERROR, (fastest, error))

            for name, command, key, sign in (
                ("backward", (-0.15, 0.0), "x_m", -1),
                ("left", (0.0, 1.0), "heading_rad", 1),
                ("right", (0.0, -1.0), "heading_rad", -1),
            ):
                pilot.command = (0.0, 0.0)
                await asyncio.sleep(0.6)
                before = await self._room.state()
                pilot.command = command
                await asyncio.sleep(1)
                after = await self._room.state()
                check((after[key] - before[key]) * sign > 0.05, f"{name}: {before} {after}")
            pilot.command = None
            await pilot.must("mode.stop")
            await pilot.wait_status(lambda s: s["mode"] == "IDLE" and s["safety"] == "OK")
        return f"fastest {fastest:.3f} m/s, settled error {error * 100:.1f}%"

    async def normal_close_is_not_comm_lost(self) -> str:
        """P2a-09。異常な切断は、故障の試験の F-01 で確かめる。"""
        await asyncio.sleep(0.5)
        await self._room.place(0.0)
        pilot = await Pilot.open(self._token)
        await pilot.must("control.acquire")
        await acknowledge(pilot)
        await pilot.must("mode.start", mode="MANUAL")
        pilot.command = (TARGET_MPS, 0.0)
        await asyncio.sleep(1)
        await pilot.close()
        await asyncio.sleep(1.5)
        check(is_still(await self._room.state()), "still moving")
        async with await Pilot.open(self._token) as again:
            status = await again.wait_status(lambda s: s["mode"] == "IDLE")
            check(status["safety"] == "OK" and status["reasons"] == [], status)
        return "stopped, IDLE and OK"

    async def pair(self, name: str) -> str:
        body = {"secret": read_pairing_secret(), "device_name": name}
        response = await self._http.post(f"http://{API}/v1/pair", json=body)
        check(response.status_code == 200, response.status_code)
        token = str(response.json()["token"])
        self._secrets += [token, hashlib.sha256(token.encode()).hexdigest()]
        return token

    async def two_devices(self) -> str:
        """P2a-08（E-02）。"""
        tokens = [await self.pair(name) for name in ("1台目", "2台目")]
        # 前の接続の操縦権が空くまで、最長10秒待つ
        await asyncio.sleep(10)
        async with await Pilot.open(tokens[0]) as first, await Pilot.open(tokens[1]) as second:
            await first.must("control.acquire")
            codes = [
                await second.ask("control.acquire"),
                await second.ask("mode.start", mode="MANUAL"),
            ]
            check(codes == ["CONTROL_BUSY", "NOT_CONTROLLER"], codes)
            for pilot in (first, second):
                await pilot.must("safety.estop")
                await pilot.wait_safety("E_STOP")
                await first.must("safety.release")
                await acknowledge(first)
            check(any(event["code"] == "E_STOP" for event in second.events), second.events)
            await first.must("control.release")
        headers = {"Authorization": f"Bearer {tokens[1]}"}
        response = await self._http.delete(f"http://{API}/v1/clients/self", headers=headers)
        check(response.status_code == 204, response.status_code)
        check(await self.close_code(tokens[1]) == 4401, "the removed token still works")
        return "one controls, both can stop"

    async def net_drop_closes_connections(self) -> str:
        pilot = await Pilot.open(self._token)
        await self._room.fault("net.drop")
        async with asyncio.timeout(2):
            await pilot.connection.wait_closed()
        await pilot.close()
        async with await Pilot.open(self._token):
            return "closed, then reconnected"

    async def estop_with_a_stuck_behavior(self) -> str:
        async with await Pilot.open(self._token) as pilot:
            await self._room.fault("proc.stop behavior")
            stopped_at = time.monotonic()
            await pilot.wait_status(lambda s: s["mode"] == "UNKNOWN")
            check(pilot.status["battery_v"] is None, pilot.status)
            elapsed = []
            for _ in range(ESTOP_TRIALS):
                sent_at = time.monotonic()
                await pilot.must("safety.estop")
                elapsed.append((time.monotonic() - sent_at) * 1000)
            await pilot.wait_safety("E_STOP")
            check(max(elapsed) <= Ipc.ESTOP_RESULT_TIMEOUT_MS, elapsed)
            await pilot.wait_status(lambda s: s["mode"] == "IDLE", timeout_s=20)
            recovery = time.monotonic() - stopped_at
            check(pilot.status["safety"] == "E_STOP", pilot.status)
        return (
            f"ack within {max(elapsed):.0f} ms ({ESTOP_TRIALS} trials); "
            f"behavior: UNKNOWN, then IDLE after {recovery:.1f} s"
        )

    async def killed_or_stopped_processes_do_not_move(self) -> str:
        """P2a-10。異常終了と、走行中の正常な終了。"""
        before = await self._room.state()
        async with await Pilot.open(self._token) as pilot:
            await self._room.fault("proc.kill motiond")
            await pilot.wait_safety("UNKNOWN")
            await pilot.wait_safety("E_STOP", "APP_ESTOP", "RESTARTED")
            # behavior がつなぎ直した後も、確認なしに変わらないことを見る
            await asyncio.sleep(1.5)
            await pilot.wait_safety("E_STOP", "APP_ESTOP", "RESTARTED")
            still = await self.check_still(before)

            await pilot.must("control.acquire")
            await acknowledge(pilot)
            await pilot.must("mode.start", mode="MANUAL")
            pilot.command = (TARGET_MPS, 0.0)
            await asyncio.sleep(1)
            start_ns = (await self._room.trace(2**62)).now_ns
            await asyncio.to_thread(compose, "stop", "robot")
        trace = await self._room.trace(start_ns)
        braked = trace.brake_ms(start_ns)
        check(braked < float("inf"), "no brake at the end")
        after = trace.since(start_ns + round(braked * 1e6))
        speeds = [abs(row["speed_mps"]) for row in after]
        check(max(speeds) <= speeds[0] + 0.001 and is_still(after[-1]), "sped up at the end")
        check(not after[-1]["drive_enabled"], "the heartbeat continues after the end")
        distance = trace.distance_m(after[0]["at_ns"])
        return f"{still}; stopped {distance:.3f} m after SIGTERM"

    async def no_secrets_in_the_output(self) -> str:
        texts = {
            "logs": await asyncio.to_thread(compose_logs),
            "/trace": (await self._http.get(f"{SIM}/trace")).text,
            "/state": (await self._http.get(f"{SIM}/state")).text,
        }
        return check_secrets(texts, self._secrets)

    async def check_still(self, before: Message) -> str:
        after = await self._room.state()
        position = ("x_m", "y_m", "heading_rad", "travel_m")
        check(all(abs(before[key] - after[key]) < 1e-3 for key in position), (before, after))
        return "still"


async def run(started: float) -> bool:
    ok = True

    def report(identifier: str, detail: str, passed: bool = True) -> None:
        nonlocal ok
        ok = ok and passed
        print(f"{'PASS' if passed else 'FAIL'} {identifier}: {detail}", flush=True)

    token = read_token()
    async with httpx.AsyncClient(timeout=3) as http:
        smoke = Smoke(token, http)
        steps: list[tuple[str, Callable[[], Any]]] = [
            ("P1-02", lambda: wait_for_start(started, token, http)),
            ("P1-03", smoke.refuses_bad_connections),
            ("P1-04", smoke.initial_status),
            ("P1-09", smoke.same_request_gives_the_same_result),
            ("P2a-06,P2a-10", smoke.every_confirmation_is_required),
            ("P2a-02,P2a-03", smoke.drives_in_every_direction),
            ("P2a-09", smoke.normal_close_is_not_comm_lost),
            ("P2a-08", smoke.two_devices),
            ("net.drop", smoke.net_drop_closes_connections),
            ("P1-05,P1-06", smoke.estop_with_a_stuck_behavior),
            ("P1-06,P1-07,P2a-10", smoke.killed_or_stopped_processes_do_not_move),
            ("P2a-12", smoke.no_secrets_in_the_output),
        ]
        for identifier, step in steps:
            try:
                report(identifier, await step())
            except Exception as error:  # noqa: BLE001  1つ失敗しても、残りの結果を出す
                report(identifier, f"{type(error).__name__}: {error}", passed=False)
                if identifier == "P1-02":
                    break
    return ok


def main() -> int:
    ok = False
    try:
        ok = asyncio.run(run(start_simulator()))
        if not ok:
            save_logs("smoke.log")
    finally:
        compose("down", "--volumes")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
