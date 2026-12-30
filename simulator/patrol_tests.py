"""巡回の結合試験（E-04〜E-09、F-12、P4a-11、P4a-12）。

停止までの時間の合格の値は、故障の試験と同じ設計書の値を使う。
引数に E-05 のように書くと、その試験だけを行う。
"""

import asyncio
import math
import random
import sys
import time
from collections.abc import Awaitable, Callable
from typing import Any

import httpx
from action_tests import (
    API_LOST_LIMIT_MS,
    API_WATCHDOG_S,
    BEAT_LIMIT_MS,
    Case,
    logged,
    main,
    with_option,
)
from action_tests import Bench as ActionBench
from fault_tests import Measured, robot_log
from patrol_samples import route
from robot_base_common.constants import Drive, Patrol
from robot_base_sim.scene import load
from sim_client import (
    API,
    SIM,
    Message,
    Pilot,
    acknowledge,
    check,
    compose,
    is_still,
    read_pairing_secret,
    wait_for_start,
)

ROUNDS = 5
HOME_M = 0.50
HOME_ERROR_M = 0.05
HOME_BEARING_DEG = 5
HOT = 3
CRUISE_MPS = 0.27
PATROL_LIMIT_S = 240
# 静止の1秒から、写真と記録を書き終えるまでの間に当てる
WRITING_S = (0.95, 1.45)
KILLS = 3


async def until(ready: Callable[[], Awaitable[bool]], limit_s: float, every_s: float) -> None:
    async with asyncio.timeout(limit_s):
        while True:
            if await ready():
                return
            await asyncio.sleep(every_s)


class Bench(ActionBench):
    """巡回の部屋で、設定を保存してから始める。"""

    async def api(self, method: str, path: str, **options: Any) -> httpx.Response:
        headers = {"Authorization": f"Bearer {self.token}"} | options.pop("headers", {})
        return await self.http.request(
            method, f"http://{API}/v1/{path}", headers=headers, **options
        )

    async def body(self, method: str, path: str, **options: Any) -> Message:
        response = await self.api(method, path, **options)
        check(response.status_code == 200, f"{method} {path}: {response.text[:300]}")
        found: Message = response.json()
        return found

    async def enter(self, scenario: str = "patrol") -> None:
        for _ in range(50):
            response = await self.http.post(f"{SIM}/scenario", json={"name": scenario})
            if response.status_code == 200:
                break
            await asyncio.sleep(0.1)  # 止まりきるのを待つ
        check(response.status_code == 200, response.text)

        async def sees() -> bool:
            return bool((await self.room.state())["camera_ready"])

        # 起動した直後は、まだカメラがなく、巡回を断られる
        await until(sees, 20, 0.1)
        self.room_markers = {marker.marker_id: marker for marker in load(scenario).markers}
        self.pilot = await Pilot.open(self.token)
        await self.pilot.must("control.acquire")
        await self.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
        await acknowledge(self.pilot)
        saved = await self.body("GET", "route")
        await self.body("PUT", "route", json=route(revision=saved["revision"]))
        # 電池の1秒平均に、前の試験の低い電圧を残さない
        await asyncio.sleep(1.2)
        self.pilot.events.clear()

    async def start(self) -> int:
        check(await self.begin(self.pilot) == "OK", "the patrol did not start")
        return (await self.room.trace(2**62)).now_ns

    async def begin(self, pilot: Pilot) -> str:
        """本体にある版のルートで始める。"""
        revision = (await self.body("GET", "route"))["revision"]
        return await pilot.ask("mode.start", mode="PATROL", route_revision=revision)

    async def wait_event(self, kind: str, count: int = 1, limit_s: float = PATROL_LIMIT_S) -> None:
        async def arrived() -> bool:
            return sum(event["kind"] == kind for event in self.pilot.events) >= count

        await until(arrived, limit_s, 0.05)

    async def cruise(self) -> None:
        """近づく途中で、速さが落ち着くまで待つ。"""

        async def fast() -> bool:
            return bool((await self.room.state())["left_mps"] >= CRUISE_MPS)

        await until(fast, 40, 0.05)
        await asyncio.sleep(0.4)

    async def latest(self) -> Message:
        [newest, *_] = (await self.body("GET", "runs?limit=1"))["runs"]
        return await self.body("GET", f"runs/{newest['id']}")

    async def ended(self) -> Message:
        """終わるまで待ち、記録を返す。"""
        await self.wait_event("patrol.finished")
        run = await self.latest()
        [event] = [e for e in self.pilot.events if e["kind"] == "patrol.finished"]
        check((event["code"], event["detail"]) == (run["result"], run["id"]), (event, run))
        await self.pilot.wait_status(lambda status: status["mode"] == "IDLE")
        return run

    async def position(self) -> tuple[float, float, float]:
        """出発点のマーカーまでの距離、車体から見た方位（度）、マーカーの正面からの角度（度）。"""
        state = await self.room.state()
        home = self.room_markers[0]
        x_m, y_m = state["x_m"] - home.x_m, state["y_m"] - home.y_m
        angle = math.atan2(y_m, x_m)
        bearing = math.remainder(angle + math.pi - state["heading_rad"], math.tau)
        off = math.remainder(angle - home.facing_rad, math.tau)
        return math.hypot(x_m, y_m), math.degrees(bearing), math.degrees(off)

    async def at_home(self, result: Measured) -> None:
        await asyncio.sleep(0.3)
        distance_m, bearing_deg, off_deg = await self.position()
        text = (
            f"出発点まで {distance_m * 100:.1f} cm（合格 50±5 cm）、"
            f"方位 {bearing_deg:.1f} 度（合格 ±{HOME_BEARING_DEG} 度）"
        )
        result.note(text)
        # 正面へ回り込む動きはないので、合否には使わない（OQ-28）
        result.note(f"正面から {off_deg:.0f} 度")
        if abs(distance_m - HOME_M) > HOME_ERROR_M or abs(bearing_deg) > HOME_BEARING_DEG:
            result.failures.append(text)

    async def photos(self, run: Message) -> None:
        for visit in run["visits"]:
            if visit["photo_id"] is not None:
                response = await self.api("GET", f"photos/{visit['photo_id']}")
                check(response.status_code == 200, response.text[:200])
                data = response.content
                check(data[:2] == b"\xff\xd8" and data[-2:] == b"\xff\xd9", "a broken photo")

    async def beats(self, result: Measured, begin_ns: int, lines: int) -> None:
        """P4a-12。始めてから今までの、心拍の間隔の最大。"""
        end_ns = (await self.room.trace(2**62)).now_ns
        reports: list[Message] = []
        async with asyncio.timeout(25):
            while not reports or reports[-1]["at_mono_ns"] < end_ns:
                await asyncio.sleep(1)
                reports = logged((await robot_log())[lines:], "motion.beat_timing")
        longest = max(r["max_interval_ms"] for r in reports if r["at_mono_ns"] > begin_ns)
        result.at_most("心拍の間隔の最大", longest, BEAT_LIMIT_MS)


def outcomes(run: Message) -> list[str]:
    return [visit["reason"] or "reached" for visit in run["visits"]]


type PatrolCase = Callable[[Bench, Measured], Awaitable[None]]


async def whole(bench: Bench, result: Measured) -> None:
    """E-04、P4a-07、P4a-12。"""
    await bench.enter()
    lines = len(await robot_log())
    begin_ns = await bench.start()
    run = await bench.ended()
    check(run["result"] == "completed", run)
    check(outcomes(run) == ["reached"] * 4, outcomes(run))
    await bench.at_home(result)
    abnormal = [visit["seq"] + 1 for visit in run["visits"] if visit["abnormal"]]
    check(abnormal == [HOT], f"abnormal: {run['visits']}")
    check(all(visit["photo_id"] for visit in run["visits"]), run["visits"])
    await bench.photos(run)
    log = (await robot_log())[lines:]
    warned = [(entry["action_id"], entry["code"]) for entry in logged(log, "patrol.warned")]
    check(warned == [("warn", "completed")], warned)
    sounds = [entry["media"] for entry in logged(log, "media.sound")]
    check(sounds == ["beep_alert"] * 2, sounds)
    visits = [e["code"] for e in bench.pilot.events if e["kind"] == "patrol.visit"]
    check(visits == ["reached"] * 4, bench.pilot.events)
    temps = "、".join(f"{visit['temp_c']:.1f}" for visit in run["visits"])
    result.note(f"{run['duration_ms'] / 1000:.0f} 秒、温度 {temps} 度、異常は {HOT} 番だけ")
    await bench.beats(result, begin_ns, lines)


async def hidden_waypoint(bench: Bench, result: Measured) -> None:
    """E-05。"""
    await bench.enter()
    await bench.room.fault("marker.hide 2")
    await bench.start()
    run = await bench.ended()
    check(run["result"] == "completed", run)
    check(outcomes(run) == ["reached", "not_found", "reached", "reached"], outcomes(run))
    await bench.at_home(result)
    result.note(f"{run['duration_ms'] / 1000:.0f} 秒")


async def detour(bench: Bench, result: Measured) -> None:
    """E-06。"""
    await bench.enter("patrol_detour")
    lines = len(await robot_log())
    await bench.start()
    run = await bench.ended()
    check(run["result"] == "completed", run)
    check(outcomes(run) == ["reached"] * 4, outcomes(run))
    states = [entry["state"] for entry in logged((await robot_log())[lines:], "patrol.state")]
    check(states.count("BACKTRACK") >= 2, states)
    await bench.at_home(result)
    result.note(f"{states.count('BACKTRACK')} 地点をたどる、{run['duration_ms'] / 1000:.0f} 秒")


async def hidden_home(bench: Bench, result: Measured) -> None:
    """E-07 の前半。"""
    await bench.enter()
    await bench.room.fault("marker.hide 0")
    await bench.start()
    run = await bench.ended()
    check(run["result"] == "return_failed", run)
    check(outcomes(run) == ["reached"] * 4, outcomes(run))
    check(is_still(await bench.room.state()), "still moving")
    check(run["duration_ms"] < Patrol.RETURN_TIMEOUT_MS * 1.5, run)
    result.note(f"「帰還できず」で止まる、{run['duration_ms'] / 1000:.0f} 秒")


async def low_battery(bench: Bench, result: Measured) -> None:
    """E-07 の後半。近づいている途中の地点は終えてから帰る。"""
    await bench.enter()
    await bench.start()
    await bench.wait_event("patrol.visit")
    await bench.cruise()
    await bench.room.fault("battery.set 6.9")
    run = await bench.ended()
    check((run["result"], run["early_return"]) == ("completed", True), run)
    expected = ["reached", "reached", "low_battery", "low_battery"]
    check(outcomes(run) == expected, outcomes(run))
    await bench.at_home(result)
    code = await bench.begin(bench.pilot)
    check(code == "BATTERY_LOW", code)
    result.note("残りを飛ばして帰る。もう一度始めるのは断る")


async def blocked(bench: Bench, result: Measured) -> None:
    """すき間の先にマーカーが見えていて、通れない。片付けると進む（OQ-19）。"""
    await bench.enter()
    await bench.start()
    await bench.wait_event("patrol.visit")
    await bench.room.fault("path.block 2")
    await bench.wait_event("patrol.visit", 2)
    await bench.room.fault("path.clear")
    run = await bench.ended()
    check(outcomes(run) == ["reached", "blocked", "reached", "reached"], outcomes(run))
    check(run["result"] == "completed", run)
    await bench.at_home(result)


async def after_a_cliff(bench: Bench, result: Measured) -> None:
    """段差を確認した後は、旋回も前進も許されない。見えていても、いつかは終わる。"""
    await bench.enter("patrol_cliff")
    await bench.body("PUT", "route", json=route(1, (await bench.body("GET", "route"))["revision"]))
    await bench.room.fault("cliff.set front_left")
    await bench.pilot.wait_safety("SAFE_STOP", "CLIFF")
    await acknowledge(bench.pilot)
    await bench.pilot.wait_status(lambda status: not status["allow"]["rotate"])
    at_ns = await bench.start()
    lines = len(await robot_log())
    run = await bench.ended()
    check((run["result"], outcomes(run)) == ("return_failed", ["blocked"]), run)
    trace = await bench.room.trace(at_ns)
    check(all(map(is_still, trace.since(at_ns))), "moved with the cliff in front")
    # 記録は60秒分なので、始めからの動きは位置で確かめる
    state = await bench.room.state()
    moved = (state["x_m"], state["y_m"], state["heading_rad"])
    check(all(abs(value) < 0.005 for value in moved), f"moved to {moved}")
    states = [entry["state"] for entry in logged((await robot_log())[lines:], "patrol.state")]
    check("HOME_APPROACH" in states, states)
    result.note(f"動かずに blocked と「帰還できず」で終わる、{run['duration_ms'] / 1000:.0f} 秒")


async def disconnected(bench: Bench, result: Measured) -> None:
    """E-08。"""
    await bench.enter()
    await bench.start()
    await bench.wait_event("patrol.visit")
    await bench.room.fault("net.drop")
    await bench.pilot.close()

    async def finished() -> bool:
        return (await bench.latest())["result"] is not None

    await until(finished, PATROL_LIMIT_S, 1)
    run = await bench.latest()
    check(run["result"] == "completed", run)
    check(outcomes(run) == ["reached"] * 4, outcomes(run))
    await bench.at_home(result)
    bench.pilot = await Pilot.open(bench.token)
    await bench.photos(await bench.latest())
    result.note("切断の後も続き、つなぎ直して4地点の記録と写真がそろう")


async def killed_while_writing(bench: Bench, result: Measured) -> None:
    """E-09。"""
    chooser = random.Random(9)  # noqa: S311  止める時刻をずらすだけ
    counts = []

    async def still() -> bool:
        return is_still(await bench.room.state())

    for _ in range(KILLS):
        await bench.enter()
        await bench.start()
        await bench.wait_event("patrol.visit")
        # 2番の前で止まるのを待つ
        await bench.cruise()
        await until(still, 30, 0.02)
        await asyncio.sleep(chooser.uniform(*WRITING_S))
        confirmed = [e for e in bench.pilot.events if e["kind"] == "patrol.visit"]
        await asyncio.to_thread(compose, "kill", "robot")
        await bench.pilot.close()
        await asyncio.to_thread(compose, "start", "robot")
        await wait_for_start(time.monotonic(), bench.token, bench.http)
        run = await bench.latest()
        check(run["result"] == "power_loss", run)
        check(run["ended_at"] is not None, run)
        check(len(run["visits"]) >= len(confirmed), (confirmed, run["visits"]))
        await bench.photos(run)
        script = (
            "import os, sqlite3; db = sqlite3.connect('/var/lib/robot-base/robot.db');"
            " known = {name for (name,) in db.execute('SELECT file_name FROM photos')};"
            " ok = db.execute('PRAGMA integrity_check').fetchone()[0] == 'ok';"
            " raise SystemExit(not ok or known != set(os.listdir('/var/lib/robot-base/photos')))"
        )
        await asyncio.to_thread(compose, "exec", "-T", "robot", "python", "-c", script)
        counts.append(f"{len(confirmed)}→{len(run['visits'])}")
    result.note(f"{KILLS}回とも power_loss。知らせを受けた地点→残った地点 {'、'.join(counts)}")


async def cliff(bench: Bench, result: Measured) -> None:
    """P4a-11。F-03 と同じ時間内。"""
    await bench.enter()
    await bench.start()
    await bench.cruise()
    await bench.room.fault("cliff.set front_left")
    await asyncio.sleep(0.6)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns("cliff.set front_left")
    result.at_most("ブレーキ", trace.brake_ms(at_ns), 40)
    check((await bench.ended())["result"] == "safety_stop", bench.pilot.events)
    result.note(await bench.nothing_restarts(at_ns))


async def estop(bench: Bench, result: Measured) -> None:
    """P4a-11。操縦権のない端末から。F-07 と同じ時間内。"""
    await bench.enter()
    body = {"secret": read_pairing_secret(), "device_name": "見ている端末"}
    pair = await bench.http.post(f"http://{API}/v1/pair", json=body)
    token = str(pair.json()["token"])
    bench.secrets.append(token)
    other = await Pilot.open(token)
    bench.others.append(other)
    await bench.start()
    code = await other.ask("mode.stop")
    check(code == "NOT_CONTROLLER", code)
    await bench.cruise()
    # 緊急停止を、中継を最後に通った通信にする
    bench.pilot.quiet = other.quiet = True
    await other.must("safety.estop")
    await asyncio.sleep(0.6)
    trace = await bench.room.trace()
    bench.pilot.quiet = other.quiet = False
    assert trace.last_from_app_ns is not None  # noqa: S101
    result.at_most("ブレーキ", trace.brake_ms(trace.last_from_app_ns), 40)
    check((await bench.ended())["result"] == "safety_stop", bench.pilot.events)
    result.note(await bench.nothing_restarts(trace.last_from_app_ns))


async def stuck(bench: Bench, result: Measured, name: str) -> None:
    """P4a-11 の F-05 と、F-12。"""
    await bench.enter()
    await bench.start()
    await bench.cruise()
    await bench.room.fault(f"proc.stop {name}")
    await asyncio.sleep(1.2)
    trace = await bench.room.trace()
    at_ns = trace.signal_ns(f"proc.stop {name}")
    slowing_ms = trace.slowing_ms(at_ns)
    result.at_most("減速の開始", slowing_ms, 340 if name == "behavior" else API_LOST_LIMIT_MS)
    result.note(trace.signal_delay(f"proc.stop {name}", slowing_ms))
    if name == "behavior":
        await bench.pilot.wait_safety("SAFE_STOP", "BEHAVIOR_LOST")
        # 監視で落とされて、起動し直すのを待つ
        await bench.pilot.wait_status(lambda status: status["mode"] == "UNKNOWN")
        await bench.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
        # 終わりを書けずに落ちたので、電源断と同じ扱いになる
        expected = "power_loss"
    else:
        await bench.pilot.close()
        await asyncio.sleep(API_WATCHDOG_S)
        await wait_for_start(time.monotonic(), bench.token, bench.http)
        bench.pilot = await Pilot.open(bench.token)
        await bench.pilot.must("control.acquire")
        check("API_LOST" in bench.pilot.status["reasons"], bench.pilot.status)
        expected = "safety_stop"
    result.note(await bench.nothing_restarts(at_ns))
    run = await bench.latest()
    check(run["result"] == expected, run)
    check(run["ended_at"] is not None, run)


async def stopped_by_the_controller(bench: Bench, result: Measured) -> None:
    """中止した場所で止まり、帰らない。"""
    await bench.enter()
    await bench.start()
    await bench.cruise()
    started = time.monotonic()
    await bench.pilot.must("mode.stop")
    waited_ms = (time.monotonic() - started) * 1000
    check((await bench.ended())["result"] == "cancelled", bench.pilot.events)
    at_ns = (await bench.room.trace(2**62)).now_ns
    await asyncio.sleep(2)
    moved_m = (await bench.room.trace(at_ns)).distance_m(at_ns)
    check(moved_m <= Drive.STOP_SPEED_MPS, f"moved {moved_m} m after the stop")
    result.note(f"{waited_ms:.0f} ms で止まり、帰らない")


def in_the_room(case: PatrolCase) -> Case:
    async def run(bench: ActionBench, result: Measured) -> None:
        room = Bench(bench.token, bench.http)
        try:
            await case(room, result)
        finally:
            await room.close()
            bench.secrets += room.secrets

    return run


CASES: list[tuple[str, str, Case]] = [
    *(
        ("E-04", f"4地点の巡回と帰還 {number}/{ROUNDS}", in_the_room(whole))
        for number in range(1, ROUNDS + 1)
    ),
    ("E-05", "1地点のマーカーを隠す", in_the_room(hidden_waypoint)),
    ("E-06", "出発点が直接は見えない部屋", in_the_room(detour)),
    ("E-07", "出発点のマーカーを隠す", in_the_room(hidden_home)),
    ("E-07", "巡回中に 6.9 V", in_the_room(low_battery)),
    ("OQ-19", "途中がふさがれた地点", in_the_room(blocked)),
    ("CLIFF", "段差を確認した後の巡回", in_the_room(after_a_cliff)),
    ("E-08", "巡回中の切断", in_the_room(disconnected)),
    ("E-09", "書き込み中の強制終了", in_the_room(killed_while_writing)),
    ("P4a-11", "巡回中の段差", in_the_room(cliff)),
    ("P4a-11", "巡回中の緊急停止", in_the_room(estop)),
    ("P4a-11", "巡回中の behavior の固まり", in_the_room(with_option(stuck, "behavior"))),
    ("F-12", "巡回中の robot-api の固まり", in_the_room(with_option(stuck, "api"))),
    ("STOP", "巡回の中止", in_the_room(stopped_by_the_controller)),
]

if __name__ == "__main__":
    sys.exit(main(CASES, "patrol.log"))
