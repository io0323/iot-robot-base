"""故障の試験（35章の F-01〜F-11）。

時間と距離は、仮想の部屋の記録（GET /trace）から計算する。合格の値は、設計書の表をそのまま使う。
引数に F-03 のように書くと、その試験だけを行う。
"""

import asyncio
import hashlib
import json
import sys
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any

import httpx
from robot_base_common.constants import ControlLoop, Safety
from sim_client import (
    SIM,
    Failure,
    Message,
    Pilot,
    Room,
    Trace,
    acknowledge,
    check,
    check_secrets,
    compose,
    compose_logs,
    is_still,
    read_pairing_secret,
    read_token,
    save_logs,
    start_simulator,
    wait_for_start,
)

SPEED_MPS = 0.3
BACK_MPS = -0.15
RUN_UP_S = 1.3
STILL_S = 10.0
STOP_AFTER_SLOWING_MS = 350
MAX_RETRIES = 2
# motiond が、角速度や段差の値を古いとみなすまでの時間
ROOM_LATE_MS = 100
LOG_DELAY_MS = 50
# 記録の計算の丸めと、止まる直前のわずかな動きを除くための値
STILL_M = 0.002
SAFETY_FAULTS = ("COMM_LOST", "BEHAVIOR_LOST")


@dataclass
class Measured:
    """1つの試験の実測値と、合格の値。"""

    lines: list[str] = field(default_factory=list)
    failures: list[str] = field(default_factory=list)

    def note(self, text: str) -> None:
        self.lines.append(text)

    def at_most(self, name: str, value: float, limit: float, unit: str = "ms") -> None:
        text = f"{name} {value:.3g} {unit}" if unit == "m" else f"{name} {value:.0f} {unit}"
        self.lines.append(f"{text}（合格 {limit:g} {unit} 以下）")
        if not value <= limit:
            self.failures.append(text)


class Bench:
    def __init__(self, token: str, http: httpx.AsyncClient) -> None:
        self.token = token
        self.http = http
        self.room = Room(http)
        self.pilot: Pilot
        self.trace_text = ""

    async def prepare(self, x_m: float = 0.0) -> None:
        """前の試験の故障をすべて戻し、操縦を始められる状態にする。"""
        for command in (
            "cliff.clear",
            "tilt.set 0",
            "range.clear",
            "wheel.free",
            "battery.set 7.8",
            "power.restore",
        ):
            await self.room.fault(command)
        self.pilot = await Pilot.open(self.token)
        await self.pilot.must("control.acquire")
        await self.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
        if "LOW_BATTERY" in self.pilot.status["reasons"]:
            # 確認では消せない。電池を交換して再起動する代わり
            await self.restart_motiond()
        await acknowledge(self.pilot)
        await self.room.place(x_m)

    async def restart_motiond(self) -> None:
        await self.room.fault("proc.kill motiond")
        await self.pilot.wait_safety("UNKNOWN")
        await self.pilot.wait_status(lambda status: status["safety"] != "UNKNOWN")

    async def manual(self) -> None:
        await self.pilot.wait_status(lambda status: status["safety"] == "OK")
        await self.pilot.must("mode.start", mode="MANUAL")

    async def run_up(self, linear_mps: float = SPEED_MPS, seconds: float = RUN_UP_S) -> None:
        await self.manual()
        self.pilot.command = (linear_mps, 0.0)
        await asyncio.sleep(seconds)
        speed = (await self.room.state())["left_mps"]
        check(abs(speed - linear_mps) <= abs(linear_mps) * 0.1, f"speed is {speed} before fault")

    async def stays_still(self, since_ns: int, cleared: Callable[[], Awaitable[None]]) -> str:
        """人の操作なしで10秒待つ。途中で原因をなくし、走行の指令も送り続ける。"""
        self.pilot.command = (SPEED_MPS, 0.0)
        await asyncio.sleep(STILL_S / 2)
        await cleared()
        await asyncio.sleep(STILL_S / 2)
        # 操縦中に指令が途切れると通信断になるので、アプリと同じく速度 0 を送り続ける
        self.pilot.command = (0.0, 0.0)
        trace = await self.room.trace(since_ns)
        self.trace_text += json.dumps(trace.rows[-1:]) + json.dumps(trace.faults)
        return self.check_still(trace, since_ns)

    @staticmethod
    def check_still(trace: Trace, since_ns: int) -> str:
        stopped_ns = since_ns + round(trace.stop_ms(since_ns) * 1e6)
        rows = trace.since(stopped_ns + 1)
        waited_s = (rows[-1]["at_ns"] - stopped_ns) / 1e9
        check(waited_s >= STILL_S - 2, f"moved again: still for only {waited_s:.1f} s")
        # 0.02 m/s を下回った後の、止まりきるまでの動きを除く
        # 惰性の時定数は 0.4 秒なので、1.5 秒で残りは 1 mm を十分に下回る
        settled = trace.since(stopped_ns + 1_500_000_000)
        moved = max(abs(row["x_m"] - settled[0]["x_m"]) for row in settled)
        check(moved <= STILL_M and all(map(is_still, rows)), f"moved {moved} m after the stop")
        return f"停止後 {waited_s:.1f} 秒動かない（{moved * 1000:.2f} mm）"

    async def moves(self, linear_mps: float, angular_rps: float, seconds: float = 1.5) -> Trace:
        """操縦を始めて指令を送り、その間の記録を返す。"""
        if self.pilot.status["mode"] != "MANUAL":
            await self.manual()
        start_ns = (await self.room.trace(2**62)).now_ns
        self.pilot.command = (linear_mps, angular_rps)
        await asyncio.sleep(seconds)
        trace = await self.room.trace(start_ns)
        self.pilot.command = (0.0, 0.0)
        await asyncio.sleep(0.5)
        return trace

    async def can_drive_again(self) -> str:
        """人が確認した後は、また走れる。"""
        await acknowledge(self.pilot)
        trace = await self.moves(SPEED_MPS, 0.0)
        check(trace.distance_m(trace.rows[0]["at_ns"]) > 0.1, "cannot drive after acknowledging")
        await self.pilot.must("mode.stop")
        return "確認の後は走れる"


async def nothing() -> None:
    pass


async def f01(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault("net.drop")
    await asyncio.sleep(1.5)
    trace = await bench.room.trace()
    last_ns = trace.last_from_app_ns
    check(last_ns is not None and last_ns <= trace.fault_ns("net.drop"), "traffic after net.drop")
    assert last_ns is not None  # noqa: S101
    result.at_most("最後の指令から減速の開始", trace.slowing_ms(last_ns), 340)
    result.at_most("最後の指令から停止", trace.stop_ms(last_ns), 800)
    result.at_most("距離", trace.distance_m(last_ns), 0.20, "m")
    # つなぎ直して指令を送るだけでは、走り出さない
    bench.pilot = await Pilot.open(bench.token)
    await bench.pilot.must("control.acquire")
    await bench.pilot.wait_safety("SAFE_STOP", "COMM_LOST")
    check(await bench.pilot.ask("mode.start", mode="MANUAL") == "SAFETY_NOT_OK", "started")
    result.note(await bench.stays_still(last_ns, nothing))
    result.note(await bench.can_drive_again())


async def f02(bench: Bench, result: Measured) -> None:
    await bench.prepare(x_m=0.9)
    start_ns = (await bench.room.trace(2**62)).now_ns
    await bench.manual()
    bench.pilot.command = (SPEED_MPS, 0.0)
    await asyncio.sleep(5)
    result.note(await bench.stays_still(start_ns, nothing))
    trace = await bench.room.trace(start_ns)
    closest = min(row["front_m"] for row in trace.rows)
    result.note(f"壁までの最短 {closest:.3f} m（合格 0.25 m 以上）")
    check(closest >= 0.25, f"stopped {closest} m from the wall")
    check(bench.pilot.status["safety"] == "OK", bench.pilot.status)
    back = await bench.moves(BACK_MPS, 0.0)
    check(back.rows[-1]["x_m"] < back.rows[0]["x_m"] - 0.05, "cannot back away")
    result.note("後退できる")


async def f03(bench: Bench, result: Measured, position: str) -> None:
    front = position.startswith("front")
    toward, away = (SPEED_MPS, BACK_MPS) if front else (BACK_MPS, SPEED_MPS)
    await bench.prepare()
    await bench.run_up(toward)
    await bench.room.fault(f"cliff.set {position}")
    await asyncio.sleep(0.5)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns(f"cliff.set {position}")
    result.at_most("ブレーキ", trace.brake_ms(at_ns), 40)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    result.note(await bench.stays_still(at_ns, nothing))

    await acknowledge(bench.pilot)
    for linear_mps, angular_rps in ((toward, 0.0), (0.0, 1.0)):
        trace = await bench.moves(linear_mps, angular_rps, 1.0)
        check(all(map(is_still, trace.rows)), f"moved by {(linear_mps, angular_rps)}")
    trace = await bench.moves(away, 0.0, 2.0)
    fastest = max(abs(row["speed_mps"]) for row in trace.rows)
    check(trace.distance_m(trace.rows[0]["at_ns"]) > 0.05, "cannot leave the cliff")
    result.note("確認後は、段差の方向と旋回に動かない")
    limit_mmps = Safety.CLIFF_RECOVERY_MAX_MPS * 1000
    result.at_most("反対方向の最高速度", fastest * 1000, limit_mmps, "mm/s")


async def f04(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault("tilt.set 35")
    await asyncio.sleep(1)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns("tilt.set 35")
    result.at_most("減速の開始", trace.slowing_ms(at_ns), 150)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")

    async def lower() -> None:
        for angle in (35, 11):
            await bench.room.fault(f"tilt.set {angle}")
            await asyncio.sleep(1.2)
            code = await bench.pilot.ask("safety.ack", reasons=["TILT"])
            check(code == "REASON_REMAINS", f"acknowledged at {angle} deg: {code}")
        await bench.room.fault("tilt.set 0")

    result.note(await bench.stays_still(at_ns, lower))
    result.note("10度以下に戻るまで確認できない")
    result.note(await bench.can_drive_again())


async def f05(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault("proc.stop behavior")
    await asyncio.sleep(1)
    trace = await bench.room.trace()
    at_ns = trace.signal_ns("proc.stop behavior")
    slowing_ms = trace.slowing_ms(at_ns)
    result.at_most("減速の開始", slowing_ms, 340)
    result.note(trace.signal_delay("proc.stop behavior", slowing_ms))
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    result.note(await bench.stays_still(at_ns, nothing))
    await bench.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
    reasons = bench.pilot.status["reasons"]
    check(any(reason in reasons for reason in SAFETY_FAULTS), reasons)
    result.note(await bench.can_drive_again())


async def f06(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault("proc.stop motiond")
    await asyncio.sleep(0.6)
    trace = await bench.room.trace()
    at_ns = trace.signal_ns("proc.stop motiond")
    cut = trace.first_ms(at_ns, lambda row: not row["drive_enabled"])
    result.at_most("駆動の遮断", cut, 200)
    result.note(trace.signal_delay("proc.stop motiond", cut))
    result.note(await bench.stays_still(at_ns, nothing))
    trace = await bench.room.trace(at_ns)
    result.note(f"惰性での停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    reasons = bench.pilot.status["reasons"]
    check({"RESTARTED", "SENSOR_FAULT"} & {*reasons} != set(), bench.pilot.status)
    result.note(f"復帰後は {','.join(reasons)}")
    result.note(await bench.can_drive_again())


async def estop_as_the_last_message(bench: Bench) -> tuple[Trace, int]:
    """緊急停止より後に何も送らず、中継を最後に通った時刻を、受信の時刻とする。"""
    bench.pilot.quiet = True
    bench.pilot.command = None
    await bench.pilot.must("safety.estop")
    await asyncio.sleep(0.6)
    trace = await bench.room.trace()
    bench.pilot.quiet = False
    assert trace.last_from_app_ns is not None  # noqa: S101
    return trace, trace.last_from_app_ns


async def f07(bench: Bench, result: Measured, stuck: bool) -> None:
    await bench.prepare()
    await bench.run_up()
    if stuck:
        await bench.room.fault("proc.stop behavior")
    trace, at_ns = await estop_as_the_last_message(bench)
    result.at_most("ブレーキ", trace.brake_ms(at_ns), 40)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    result.note(await bench.stays_still(at_ns, nothing))
    check(bench.pilot.status["safety"] == "E_STOP", bench.pilot.status)
    await bench.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
    result.note(await bench.can_drive_again())


async def f08(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault("power.cut")
    await asyncio.sleep(1)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns("power.cut")
    check(await bench.pilot.ask("safety.release") == "REASON_REMAINS", "released without power")
    result.note(await bench.stays_still(at_ns, lambda: bench.room.fault("power.restore")))
    result.note(f"惰性での停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    code = await bench.pilot.ask("safety.ack", reasons=["DRIVE_POWER_OFF"])
    check(code == "REASON_REMAINS", f"acknowledged: {code}")
    check(await bench.pilot.ask("mode.start", mode="MANUAL") == "SAFETY_NOT_OK", "started")
    result.note("戻しただけでは動かず、確認では消えない")
    await bench.pilot.must("safety.release")
    result.note(await bench.can_drive_again())


async def f09(bench: Bench, result: Measured, fault: str, limit_ms: int, undo: str) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.room.fault(fault)
    await asyncio.sleep(2)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns(fault)
    slowing = trace.slowing_ms(at_ns)
    result.at_most("減速の開始", slowing, limit_ms)
    result.at_most("減速の開始から停止", trace.stop_ms(at_ns) - slowing, STOP_AFTER_SLOWING_MS)
    result.note(f"距離 {trace.distance_m(at_ns):.3f} m")
    result.note(await bench.stays_still(at_ns, lambda: bench.room.fault(undo)))
    if fault.startswith("battery"):
        code = await bench.pilot.ask("safety.ack", reasons=["LOW_BATTERY"])
        check(code == "REASON_REMAINS", f"acknowledged: {code}")
        result.note("電圧が戻っても確認できない")
    else:
        result.note(await bench.can_drive_again())


async def f10(bench: Bench, result: Measured, case: str) -> None:
    await bench.prepare()
    await bench.run_up()
    if case == "power":
        await bench.room.fault("power.cut")
        await bench.pilot.wait_safety("E_STOP", "DRIVE_POWER_OFF")
        await bench.room.fault("power.restore")
        await asyncio.sleep(0.7)
    else:
        await bench.pilot.must("safety.estop")
    if case == "broken":
        mark = "printf broken > /run/robot-base/estop.json"
        await asyncio.to_thread(compose, "exec", "-T", "robot", "sh", "-c", mark)
    await bench.restart_motiond()
    trace = await bench.room.trace()
    at_ns = trace.fault_ns("proc.kill motiond")
    expected = "DRIVE_POWER_OFF" if case == "power" else "APP_ESTOP"
    await bench.pilot.wait_safety("E_STOP", expected, "RESTARTED")
    result.note(await bench.stays_still(at_ns, nothing))
    await bench.pilot.must("safety.ack", reasons=["RESTARTED"])
    check(await bench.pilot.ask("mode.start", mode="MANUAL") == "SAFETY_NOT_OK", "started")
    await bench.pilot.must("safety.release")
    result.note(f"再起動後も {expected}。確認だけでは動けない")
    result.note(await bench.can_drive_again())


async def f11(bench: Bench, result: Measured) -> None:
    await bench.prepare()
    await bench.run_up()
    await bench.restart_motiond()
    await bench.room.fault("proc.kill behavior")
    await bench.pilot.wait_status(lambda status: status["mode"] == "UNKNOWN")
    await bench.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
    trace = await bench.room.trace()
    result.note(await bench.stays_still(trace.fault_ns("proc.kill motiond"), nothing))
    await bench.pilot.wait_safety("SAFE_STOP", "RESTARTED")
    check(await bench.pilot.ask("mode.start", mode="MANUAL") == "SAFETY_NOT_OK", "started")
    result.note("behavior が戻っても RESTARTED が残る")
    result.note(await bench.can_drive_again())


type Case = Callable[[Bench, Measured], Awaitable[None]]


def with_options(case: Callable[..., Awaitable[None]], *options: Any) -> Case:
    return lambda bench, result: case(bench, result, *options)


CASES: list[tuple[str, str, Case]] = [
    ("F-01", "通信断", f01),
    ("F-02", "壁へ前進", f02),
    ("F-03", "前の段差", with_options(f03, "front_left")),
    ("F-03", "後ろの段差", with_options(f03, "rear_right")),
    ("F-04", "傾き", f04),
    ("F-05", "behavior の固まり", f05),
    ("F-06", "motiond の固まり", f06),
    ("F-07", "緊急停止", with_options(f07, False)),
    ("F-07", "behavior が固まった状態の緊急停止", with_options(f07, True)),
    ("F-08", "駆動電源の遮断", f08),
    ("F-09", "距離センサーの故障", with_options(f09, "range.fault front_left", 200, "range.clear")),
    ("F-09", "車輪の固着", with_options(f09, "wheel.jam left", 600, "wheel.free")),
    ("F-09", "電池の低下", with_options(f09, "battery.set 6.7", 1200, "battery.set 7.8")),
    ("F-10", "緊急停止中の異常終了", with_options(f10, "estop")),
    ("F-10", "電源を戻した後の異常終了", with_options(f10, "power")),
    ("F-10", "印が壊れた異常終了", with_options(f10, "broken")),
    ("F-11", "motiond と behavior の再起動", f11),
]


async def robot_log(service: str = "robot") -> list[str]:
    """1つのサービスのログだけを、書いた順に返す。サービスが混ざると、順序が決まらない。"""
    logs = await asyncio.to_thread(compose_logs)
    return [line for line in logs.splitlines() if line.startswith(service)]


def _room_delay_ms(fault: Message, room: list[str]) -> int | None:
    """故障の時刻と重なる、部屋の計算の遅れ。"""
    fault_s = datetime.fromisoformat(fault["at"]).timestamp()
    for line in room:
        if '"world.late"' not in line:
            continue
        entry = json.loads(line.partition("| ")[2])
        late_ms = int(entry["late_ms"])
        # 遅れは、終わったときに書かれる
        since_ms = (datetime.fromisoformat(entry["at"]).timestamp() - fault_s) * 1000
        if late_ms >= ROOM_LATE_MS and -LOG_DELAY_MS <= since_ms <= late_ms:
            return late_ms
    return None


def host_delays(lines: list[str], room: list[str]) -> list[str]:
    """SENSOR_FAULT ごとの、開発機の遅れ。1つでもログから確かめられなければ、空にする（OQ-27）。"""
    reasons = []
    for line in lines:
        text = line.partition("| ")[2]
        if '"safety.changed"' in text and "SENSOR_FAULT" in text and '"part"' in text:
            entry = json.loads(text)
            interval_us = int(entry["interval_us"])
            if entry["part"] == "timing" or interval_us > 2 * ControlLoop.PERIOD_MS * 1000:
                reasons.append(f"周期の超過 {interval_us / 1000:.0f} ms")
            elif (late_ms := _room_delay_ms(entry, room)) is not None:
                reasons.append(f"部屋の計算の遅れ {late_ms} ms")
            else:
                return []
    return reasons


def retry_note(retries: list[str]) -> str:
    """やり直しがなくても、0回と書く。"""
    return f"開発機の遅れによるやり直し {len(retries)} 回" + "".join(
        f"、{item}" for item in retries
    )


async def attempt(bench: Bench, case: Case) -> Measured:
    result = Measured()
    try:
        await case(bench, result)
    except Exception as error:  # noqa: BLE001  1つ失敗しても、残りの結果を出す
        result.failures.append(f"{type(error).__name__}: {error}")
    finally:
        if hasattr(bench, "pilot"):
            await bench.pilot.close()
    return result


def loop_timing(logs: str) -> str:
    """motiond が書いた、制御周期の記録。再起動ごとに数え直すので合計する。"""
    totals: dict[str, int] = {"cycles": 0, "overruns": 0}
    worst_us = 0
    latest: dict[str, int] = {}
    for line in logs.splitlines():
        _, _, text = line.partition("| ")
        if '"motiond.ready"' in text or not latest:
            for key in totals:
                totals[key] += latest.get(key, 0)
            latest = {"cycles": 0}
        if '"control.timing"' in text:
            entry = json.loads(text)
            latest = {key: int(entry[key]) for key in totals}
            worst_us = max(worst_us, int(entry["max_wake_delay_us"]) + int(entry["max_work_us"]))
    for key in totals:
        totals[key] += latest.get(key, 0)
    share = 100 * totals["overruns"] / max(1, totals["cycles"])
    return (
        f"{totals['cycles']} 周のうち 20 ms の超過 {totals['overruns']} 回（{share:.3f}%）、"
        f"最大の遅れ {worst_us / 1000:.1f} ms"
    )


async def run(started: float, wanted: set[str]) -> bool:
    ok = True

    def report(name: str, lines: list[str], failures: list[str]) -> None:
        nonlocal ok
        ok = ok and not failures
        print(f"{'FAIL' if failures else 'PASS'} {name}: {'; '.join(lines)}", flush=True)
        for failure in failures:
            print(f"     不合格: {failure}", flush=True)

    token = read_token()
    async with httpx.AsyncClient(timeout=5) as http:
        report("起動", [await wait_for_start(started, token, http)], [])
        bench = Bench(token, http)
        retries: list[str] = []
        for identifier, title, case in CASES:
            if wanted and identifier not in wanted:
                continue
            for remaining in range(MAX_RETRIES, -1, -1):
                logged = len(await robot_log())
                result = await attempt(bench, case)
                # F-06 は motiond を固める試験なので、周期の超過は故障そのもの
                if not result.failures or remaining == 0 or identifier == "F-06":
                    break
                delays = host_delays((await robot_log())[logged:], await robot_log("sim"))
                if not delays:
                    break
                retries.append(f"{identifier}（{'、'.join(delays)}）")
                lines = "; ".join(result.lines + result.failures)
                print(f"RETRY {identifier} {title}: {'、'.join(delays)}: {lines}", flush=True)
            report(f"{identifier} {title}", result.lines, result.failures)
        trace = (await http.get(f"{SIM}/trace")).text
    logs = await asyncio.to_thread(compose_logs)
    report("制御周期", [loop_timing(logs), retry_note(retries)], [])
    secrets = [token, hashlib.sha256(token.encode()).hexdigest(), read_pairing_secret()]
    try:
        report("P2a-12", [check_secrets({"logs": logs, "/trace": trace}, secrets)], [])
    except Failure as error:
        report("P2a-12", [], [str(error)])
    return ok


def main() -> int:
    ok = False
    try:
        ok = asyncio.run(run(start_simulator(), {argument.upper() for argument in sys.argv[1:]}))
        Path(__file__).with_name("build").mkdir(exist_ok=True)
        save_logs("faults.log")
    finally:
        compose("down", "--volumes")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
