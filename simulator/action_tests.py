"""アクションの結合試験（P3a-02〜P3a-10）。

停止までの時間の合格の値は、故障の試験 F-03、F-05、F-07 と同じ設計書の値を使う。
引数に P3a-05 のように書くと、その試験だけを行う。
"""

import asyncio
import hashlib
import itertools
import json
import os
import random
import sys
import time
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

import httpx
from action_samples import Definition, custom, driving, largest
from fault_tests import (
    MAX_RETRIES,
    STILL_M,
    Measured,
    host_delays,
    loop_timing,
    retry_note,
    robot_log,
)
from robot_base_behavior.action.definition import ActionDefinition
from robot_base_behavior.action.interpolate import angle_at
from robot_base_common.constants import Head, Protocol, Safety
from sim_client import (
    API,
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

BUILTIN = ("nod", "shake", "joy", "warn", "sleep")
SPEED_MPS = 0.2
START_X_M = -1.4
RUN_UP_S = 1.3
STILL_S = 5.0
LONG = driving("long", 10_000, SPEED_MPS)
# 目標を送る周期と、首が目標に追いつくまでの遅れ
HEAD_LAG_MS = 150
HEAD_ERROR_DEG = 0.5
API_LOST_LIMIT_MS = 540  # F-12。心拍の途絶えの 500 ms と、制御の2周
API_WATCHDOG_S = 10  # 固まった robot-api を、監視が落とすまで
SILENT_LIMIT_MS = 2600  # OQ-23。途絶えたとみなす 2 秒と、中断して減速を始めるまで
DISCONNECT_LIMIT_MS = 500
BEAT_LIMIT_MS = 200


class Bench:
    def __init__(self, token: str, http: httpx.AsyncClient) -> None:
        self.token = token
        self.http = http
        self.room = Room(http)
        self.pilot: Pilot
        self.others: list[Pilot] = []
        # 最後に見た版
        self.revisions: dict[str, int] = {}
        self.secrets = [token, hashlib.sha256(token.encode()).hexdigest(), read_pairing_secret()]

    # --- API ---

    async def call(self, method: str, action_id: str = "", **options: Any) -> httpx.Response:
        path = f"http://{API}/v1/actions" + (f"/{action_id}" if action_id else "")
        headers = {"Authorization": f"Bearer {self.token}"}
        return await self.http.request(method, path, headers=headers, **options)

    async def put(self, definition: Definition, revision: int | None) -> httpx.Response:
        body = {"revision": revision, "definition": definition}
        return await self.call("PUT", definition["id"], json=body)

    async def save(self, definition: Definition) -> int:
        """覚えている版で保存する。ほかの端末の変更があれば、断られて失敗になる。"""
        response = await self.put(definition, self.revisions.get(definition["id"]))
        check(response.status_code == 200, response.text[:300])
        revision = int(response.json()["revision"])
        self.revisions[definition["id"]] = revision
        return revision

    async def list(self) -> list[Definition]:
        response = await self.call("GET")
        check(response.status_code == 200, response.text[:300])
        actions = response.json()["actions"]
        self.revisions = {item["definition"]["id"]: item["revision"] for item in actions}
        return [item["definition"] for item in actions]

    async def clear(self) -> None:
        for action in await self.list():
            if action["id"] not in BUILTIN:
                response = await self.call("DELETE", action["id"])
                check(response.status_code == 204, response.text)
                del self.revisions[action["id"]]

    # --- 準備 ---

    async def prepare(self, x_m: float = 0.0) -> None:
        await self.room.fault("cliff.clear")
        self.pilot = await Pilot.open(self.token)
        await self.pilot.must("control.acquire")
        await self.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
        await acknowledge(self.pilot)
        await self.room.place(x_m)
        # 壁の前から戻した直後は、まだ許可が戻っていない。そのまま再生すると blocked で終わる
        await self.pilot.wait_status(
            lambda status: all(status["allow"][way] for way in ("forward", "backward", "rotate"))
        )

    async def close(self) -> None:
        for pilot in [*self.others, *([self.pilot] if hasattr(self, "pilot") else [])]:
            await pilot.close()
        self.others.clear()

    async def play(self, action_id: str) -> None:
        self.pilot.events.clear()
        await self.pilot.must("mode.start", mode="ACTION", action_id=action_id)

    async def finished(self, timeout_s: float = 10) -> Message:
        async with asyncio.timeout(timeout_s):
            while True:
                for event in self.pilot.events:
                    if event["kind"] == "action.finished":
                        return event
                await asyncio.sleep(0.02)

    async def run_up(self) -> None:
        """走行を含むアクションを始め、速さが落ち着くまで待つ。"""
        await self.list()
        await self.save(LONG)
        await self.play("long")
        await asyncio.sleep(RUN_UP_S)
        speed = (await self.room.state())["left_mps"]
        check(
            abs(speed - SPEED_MPS) <= SPEED_MPS * 0.1,
            f"speed is {speed} before fault: {self.pilot.events}",
        )

    async def nothing_restarts(self, since_ns: int) -> str:
        """原因をなくして確認しても、続きが始まらない。"""
        trace = await self.room.trace(since_ns)
        stopped_ns = since_ns + round(trace.stop_ms(since_ns) * 1e6)
        await self.room.fault("cliff.clear")
        await self.pilot.wait_status(lambda status: status["mode"] == "IDLE", timeout_s=20)
        await acknowledge(self.pilot)
        ready_ns = (await self.room.trace(2**62)).now_ns
        await asyncio.sleep(STILL_S)
        after = await self.room.trace(since_ns)
        check(self.pilot.status["safety"] == "OK", self.pilot.status)
        check(self.pilot.status["mode"] == "IDLE", self.pilot.status)
        check(all(map(is_still, after.since(stopped_ns + 1))), "moved again")
        waited_s = (after.now_ns - ready_ns) / 1e9
        return f"確認の後も {waited_s:.1f} 秒動かない"


def logged(lines: list[str], event: str) -> list[Message]:
    entries = []
    for line in lines:
        text = line.partition("| ")[2]
        if f'"{event}"' in text:
            entries.append(json.loads(text))
    return [entry for entry in entries if entry["event"] == event]


def head_error_deg(definition: ActionDefinition, trace: Trace, begin_ns: int) -> float:
    """首の角度と、遅れの範囲で定義が取る値との差の最大。"""
    worst = 0.0
    for row in trace.since(begin_ns):
        t_ms = (row["at_ns"] - begin_ns) / 1e6
        if t_ms > definition.duration_ms:
            break
        if t_ms < HEAD_LAG_MS:
            continue
        for track, key in (
            (definition.tracks.pan, "pan_deg"),
            (definition.tracks.tilt, "tilt_deg"),
        ):
            lags = range(0, HEAD_LAG_MS + 1, 5)
            values = [angle_at(track, t_ms - lag) if track else 0.0 for lag in lags]
            worst = max(worst, min(values) - row[key], row[key] - max(values))
    return worst


async def head_waits_for_a_person(bench: Bench, result: Measured) -> None:
    """P6a-02。起動、確認、電源の復帰だけでは、首の信号を出さない。"""
    await asyncio.to_thread(compose, "restart", "robot")
    await wait_for_start(time.monotonic(), bench.token, bench.http)
    started_ns = (await bench.room.trace(2**62)).now_ns
    # 前の試験の角度が残っていても、起動したときは動かさない
    kept = (await bench.room.state())["head_deg"]
    await bench.prepare()
    pilot, sequence = bench.pilot, itertools.count(1)

    async def silent(since_ns: int, wait_s: float) -> None:
        await asyncio.sleep(wait_s)
        rows = (await bench.room.trace(since_ns)).rows
        check(not any(row["head_signal"] for row in rows), "the head has a signal")
        check(pilot.status["pan_deg"] is None, pilot.status)

    async def move(target_deg: float, back: bool = False) -> None:
        """中央から始め、落ち着くまで待ってから、毎秒120度までで動く。"""
        since_ns = (await bench.room.trace(2**62)).now_ns
        await pilot.must("mode.start", mode="MANUAL")
        # アプリと同じく、走らない間も指令を送り続ける
        pilot.command = (0, 0)
        await pilot.send(type="head", seq=next(sequence), pan_deg=target_deg, tilt_deg=0)
        await pilot.wait_status(lambda status: status["pan_deg"] == target_deg)
        rows = [row for row in (await bench.room.trace(since_ns)).rows if row["head_signal"]]
        moving = next(row for row in rows if row["pan_deg"] != 0)
        settled_ms = (moving["at_ns"] - rows[0]["at_ns"]) / 1e6
        check(settled_ms >= Head.SETTLE_MS * 0.95, f"moved after {settled_ms:.0f} ms")
        took_ms = (
            next(r["at_ns"] for r in rows if r["pan_deg"] == target_deg) - moving["at_ns"]
        ) / 1e6
        check(took_ms >= target_deg / Head.MAX_DPS * 1000 * 0.9, f"took {took_ms:.0f} ms")
        result.note(f"中央で {settled_ms:.0f} ms 待ち、{target_deg:.0f} 度まで {took_ms:.0f} ms")
        if back:
            # 次の試験は、首が中央にあるものとして始まる
            await pilot.send(type="head", seq=next(sequence), pan_deg=0, tilt_deg=0)
            await pilot.wait_status(lambda status: status["pan_deg"] == 0)
        pilot.command = None
        await pilot.must("mode.stop")

    await silent(started_ns, 1.0)
    check((await bench.room.state())["head_deg"] == kept, "the head moved at start-up")
    await move(40)

    await bench.room.fault("power.cut")
    await pilot.wait_safety("E_STOP", "DRIVE_POWER_OFF")
    await asyncio.sleep(0.2)
    cut_ns = (await bench.room.trace(2**62)).now_ns
    await silent(cut_ns, 0.5)
    await bench.room.fault("power.restore")
    await asyncio.sleep(1)
    await pilot.must("safety.release")
    await acknowledge(pilot)
    await silent(cut_ns, 1.0)
    check((await bench.room.state())["head_deg"] == [40, 0], "the head moved without a command")
    await move(20, back=True)


async def tells_where_the_floor_is_missing(bench: Bench, result: Measured) -> None:
    """P6a-03。停止中から、段差の位置をアプリに伝える。"""
    await bench.prepare()
    pilot = bench.pilot
    check(pilot.status["cliffs"] == [], pilot.status)
    await bench.room.fault("cliff.set front_left")
    await pilot.wait_safety("SAFE_STOP", "CLIFF")
    await pilot.wait_status(lambda status: status["cliffs"] == ["front_left"])
    await bench.room.fault("cliff.set rear_right")
    await pilot.wait_status(lambda status: status["cliffs"] == ["front_left", "rear_right"])
    check(pilot.status["safety"] == "SAFE_STOP", pilot.status)
    result.note("停止中に、前だけと、前後ともを区別できる")


async def plays_builtin(bench: Bench, result: Measured) -> None:
    """P3a-02。"""
    await bench.prepare()
    actions = {action["id"]: ActionDefinition.parse(action) for action in await bench.list()}
    check(tuple(actions)[:5] == BUILTIN, list(actions))
    for action_id in BUILTIN:
        definition = actions[action_id]
        lines = len(await robot_log())
        start_ns = (await bench.room.trace(2**62)).now_ns
        await bench.play(action_id)
        event = await bench.finished()
        check((event["code"], event["detail"]) == ("completed", action_id), event)
        trace = await bench.room.trace(start_ns)
        log = (await robot_log())[lines:]
        begin_ns = int(logged(log, "action.performing")[0]["at_mono_ns"])
        # 部屋の記録は 5 ms 刻みなので、最後の行は、実際の終わりより早いことがある
        end_ns = int(logged(log, "action.finished")[0]["at_mono_ns"])

        # 目と音の時刻
        media = [
            (round((entry["at_mono_ns"] - begin_ns) / 1e6), entry["media"])
            for event_name in ("media.eyes", "media.sound")
            for entry in logged(log, event_name)
            if entry["at_mono_ns"] >= begin_ns
        ]
        expected: list[tuple[int, str]] = [(p.t, p.pattern) for p in definition.tracks.eyes or ()]
        expected += [(p.t, p.clip) for p in definition.tracks.sound or ()]
        for t_ms, name in expected:
            check(any(found == name and 0 <= at - t_ms <= 70 for at, found in media), media)

        error = head_error_deg(definition, trace, begin_ns)
        check(error <= HEAD_ERROR_DEG, f"{action_id}: head error {error:.2f} deg")
        rows = trace.since(begin_ns)
        # 知らせの後に、最後の目標へ追いつくまでの1周を待つ
        await asyncio.sleep(0.2)
        last = (await bench.room.trace(end_ns)).rows[-1]
        kept = (last["pan_deg"], last["tilt_deg"])
        check(kept == ((0, -20) if action_id == "sleep" else (0, 0)), f"{action_id}: {kept}")
        # 完了の知らせまでの時間。首を戻す1秒と、止まるのを待つ時間を含む
        tail_ms = (end_ns - begin_ns) / 1e6 - definition.duration_ms
        check(0 <= tail_ms <= (300 if action_id == "sleep" else 1500), f"{action_id}: {tail_ms}")
        note = f"{action_id} 首の誤差 {max(error, 0):.2f} 度、再生後 {tail_ms:.0f} ms で終了"
        if definition.drives:
            turned = [row["heading_rad"] for row in rows]
            moved_m = trace.distance_m(begin_ns)
            check(max(turned) > 0.4 and min(turned) < -0.1, (max(turned), min(turned)))
            check(moved_m < 0.02 and is_still(last), f"moved {moved_m} m")
            note += f"、向き {min(turned):.2f}〜{max(turned):.2f} rad"
        else:
            check(all(map(is_still, rows)), f"{action_id} drove")
        result.note(note)


async def saves_restarts_plays_deletes(bench: Bench, result: Measured) -> None:
    """P3a-03。"""
    await bench.clear()
    wave = custom(
        "wave", 800, pan=[{"t": 0, "deg": 10.0}, {"t": 400, "deg": -20.0}, {"t": 800, "deg": 10.0}]
    )
    await bench.save(wave)
    await asyncio.to_thread(compose, "restart", "robot")
    await wait_for_start(time.monotonic(), bench.token, bench.http)
    check((await bench.list())[-1] == wave, "the saved action changed")
    await bench.prepare()
    await bench.play("wave")
    check((await bench.finished())["code"] == "completed", bench.pilot.events)
    check((await bench.call("DELETE", "wave")).status_code == 204, "not deleted")
    check((await bench.call("DELETE", "wave")).status_code == 404, "deleted twice")
    code = await bench.pilot.ask("mode.start", mode="ACTION", action_id="wave")
    check(code == "NOT_FOUND", code)
    too_fast = driving("back", 1000, -0.16)
    refused = await bench.put(too_fast, None)
    check(refused.json()["path"] == "tracks.drive[0].linear_mps", refused.text)
    for method in ("PUT", "DELETE"):
        body = {"revision": 1, "definition": wave | {"id": "nod"}}
        response = await bench.call(method, "nod", json=body)
        check(response.json()["code"] == "BUILTIN_READONLY", response.text)
    result.note("保存、再起動、再生、削除ができる。後退 0.16 m/s と標準の変更は断る")


async def cliff(bench: Bench, result: Measured) -> None:
    """P3a-05。"""
    await bench.prepare(START_X_M)
    await bench.run_up()
    await bench.room.fault("cliff.set front_left")
    await asyncio.sleep(0.5)
    trace = await bench.room.trace()
    at_ns = trace.fault_ns("cliff.set front_left")
    result.at_most("ブレーキ", trace.brake_ms(at_ns), 40)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    check((await bench.finished())["code"] == "safety_stop", bench.pilot.events)
    result.note(await bench.nothing_restarts(at_ns))


async def disconnected(bench: Bench, result: Measured, how: str) -> None:
    """P3a-06。"""
    await bench.prepare(START_X_M)
    await bench.run_up()
    lines = len(await robot_log())
    if how == "net.drop":
        await bench.room.fault("net.drop")
    elif how == "api":
        await bench.room.fault("proc.kill api")
    elif how == "close":
        start_ns = (await bench.room.trace(2**62)).now_ns
        await bench.pilot.close()
    else:
        # 接続を残したまま黙る。本体が切るときの応答も中継を通るので、その前に時刻を読む
        bench.pilot.quiet = True
        await asyncio.sleep(1)
        silent_ns = (await bench.room.trace(2**62)).last_from_app_ns
        await asyncio.sleep(SILENT_LIMIT_MS / 1000)
    await asyncio.sleep(1.5)
    trace = await bench.room.trace()
    if how == "silent":
        assert silent_ns is not None  # noqa: S101
        at_ns = silent_ns
        slowing = trace.slowing_ms(at_ns)
        result.at_most("最後の通信から減速の開始", slowing, SILENT_LIMIT_MS)
    else:
        at_ns = (
            start_ns
            if how == "close"
            else trace.fault_ns("net.drop" if how == "net.drop" else "proc.kill api")
        )
        result.at_most("減速の開始", trace.slowing_ms(at_ns), DISCONNECT_LIMIT_MS)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    ended = logged((await robot_log())[lines:], "action.finished")
    check([entry["code"] for entry in ended] == ["disconnected"], ended)
    if how == "api":
        await wait_for_start(time.monotonic(), bench.token, bench.http)
    if how == "silent":
        # 接続を切るまでの 5 秒は変えていない
        closed_after_s = Protocol.ROBOT_DISCONNECT_AFTER_MS / 1000
        async with asyncio.timeout(closed_after_s + 1):
            await bench.pilot.connection.wait_closed()
        check(bench.pilot.connection.close_code == Protocol.WS_CLOSE_IDLE, "closed otherwise")
    # つなぎ直して操縦権を取り直しても、続きは始まらない
    bench.pilot = await Pilot.open(bench.token)
    await bench.pilot.must("control.acquire")
    check("COMM_LOST" not in bench.pilot.status["reasons"], bench.pilot.status)
    # robot-api が落ちたときは、再生の中断と、motiond の理由の両方が残る
    check(("API_LOST" in bench.pilot.status["reasons"]) == (how == "api"), bench.pilot.status)
    result.note(await bench.nothing_restarts(at_ns))


async def handed_over(bench: Bench, result: Measured) -> None:
    """P3a-06 の続き。引き継いだ後の、古い接続の切断では中断しない。"""
    await bench.prepare(START_X_M)
    await bench.run_up()
    old, bench.pilot = bench.pilot, await Pilot.open(bench.token)
    await bench.pilot.must("control.acquire")
    old.connection.transport.abort()
    await old.close()
    await asyncio.sleep(1)
    check(bench.pilot.status["mode"] == "ACTION", bench.pilot.status)
    check(not is_still(await bench.room.state()), "stopped by the old connection")
    await bench.pilot.must("mode.stop")
    check((await bench.finished())["code"] == "cancelled", bench.pilot.events)
    result.note("引き継いだ後は続き、中止で止まる")


async def estop(bench: Bench, result: Measured, by_other: bool) -> None:
    """P3a-07。"""
    await bench.prepare(START_X_M)
    sender = bench.pilot
    if by_other:
        body = {"secret": read_pairing_secret(), "device_name": "見ている端末"}
        response = await bench.http.post(f"http://{API}/v1/pair", json=body)
        token = str(response.json()["token"])
        bench.secrets += [token, hashlib.sha256(token.encode()).hexdigest()]
        sender = await Pilot.open(token)
        bench.others.append(sender)
        code = await sender.ask("mode.start", mode="ACTION", action_id="nod")
        check(code == "NOT_CONTROLLER", code)
    await bench.run_up()
    # 緊急停止を、中継を最後に通った通信にする
    bench.pilot.quiet = sender.quiet = True
    await sender.must("safety.estop")
    await asyncio.sleep(0.6)
    trace = await bench.room.trace()
    bench.pilot.quiet = sender.quiet = False
    assert trace.last_from_app_ns is not None  # noqa: S101
    at_ns = trace.last_from_app_ns
    result.at_most("ブレーキ", trace.brake_ms(at_ns), 40)
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    check((await bench.finished())["code"] == "safety_stop", bench.pilot.events)
    check(bench.pilot.status["safety"] == "E_STOP", bench.pilot.status)
    result.note(await bench.nothing_restarts(at_ns))


async def stuck_behavior(bench: Bench, result: Measured) -> None:
    """P3a-08。"""
    await bench.prepare(START_X_M)
    await bench.run_up()
    await bench.room.fault("proc.stop behavior")
    await asyncio.sleep(1)
    trace = await bench.room.trace()
    at_ns = trace.signal_ns("proc.stop behavior")
    slowing_ms = trace.slowing_ms(at_ns)
    result.at_most("減速の開始", slowing_ms, 340)
    result.note(trace.signal_delay("proc.stop behavior", slowing_ms))
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    await bench.pilot.wait_safety("SAFE_STOP", "BEHAVIOR_LOST")
    # 監視で落とされて、起動し直すのを待つ
    await bench.pilot.wait_status(lambda status: status["mode"] == "UNKNOWN")
    result.note(await bench.nothing_restarts(at_ns))


async def stuck_api(bench: Bench, result: Measured) -> None:
    """F-12。アプリの緊急停止が届かない間は、動かさない。"""
    await bench.prepare(START_X_M)
    await bench.run_up()
    await bench.room.fault("proc.stop api")
    await asyncio.sleep(1.2)
    trace = await bench.room.trace()
    at_ns = trace.signal_ns("proc.stop api")
    slowing_ms = trace.slowing_ms(at_ns)
    result.at_most("減速の開始", slowing_ms, API_LOST_LIMIT_MS)
    result.note(trace.signal_delay("proc.stop api", slowing_ms))
    result.note(f"停止 {trace.stop_ms(at_ns):.0f} ms、{trace.distance_m(at_ns):.3f} m")
    # 監視で落とされて、起動し直すのを待つ
    await bench.pilot.close()
    await asyncio.sleep(API_WATCHDOG_S)
    await wait_for_start(time.monotonic(), bench.token, bench.http)
    bench.pilot = await Pilot.open(bench.token)
    await bench.pilot.must("control.acquire")
    check("API_LOST" in bench.pilot.status["reasons"], bench.pilot.status)
    result.note(await bench.nothing_restarts(at_ns))


async def twenty_largest(bench: Bench, result: Measured) -> None:
    """P3a-09。"""
    await bench.clear()
    begin_ns = (await bench.room.trace(2**62)).now_ns
    lines = len(await robot_log())
    saving: list[float] = []
    listing: list[float] = []
    for i in range(20):
        started = time.monotonic()
        await bench.save(largest(f"largest-{i:02}"))
        saving.append((time.monotonic() - started) * 1000)
    refused = await bench.put(custom("extra", 100), None)
    check(refused.json()["code"] == "ACTION_LIMIT", refused.text)
    await bench.save(largest("largest-00"))
    for _ in range(20):
        started = time.monotonic()
        check(len(await bench.list()) == 25, "the list is not complete")
        listing.append((time.monotonic() - started) * 1000)
    # 保存と一覧の間も、同時に行う場合も含める
    await asyncio.gather(*(bench.save(largest(f"largest-{i:02}")) for i in range(5)), bench.list())
    end_ns = (await bench.room.trace(2**62)).now_ns
    reports: list[Message] = []
    async with asyncio.timeout(25):
        while not reports or reports[-1]["at_mono_ns"] < end_ns:
            await asyncio.sleep(1)
            reports = logged((await robot_log())[lines:], "motion.beat_timing")
    longest = max(
        report["max_interval_ms"] for report in reports if report["at_mono_ns"] > begin_ns
    )
    result.at_most("心拍の間隔の最大", longest, BEAT_LIMIT_MS)
    result.note(f"20件の一覧を取得。最大 保存 {max(saving):.0f} ms、一覧 {max(listing):.0f} ms")
    await bench.clear()


async def blocked_by_a_wall(bench: Bench, result: Measured) -> None:
    """OQ-19。壁の前で止めた後は、許可も戻らない。"""
    await bench.list()
    await bench.save(LONG)
    await bench.prepare(x_m=0.9)
    start_ns = (await bench.room.trace(2**62)).now_ns
    await bench.play("long")
    check((await bench.finished())["code"] == "blocked", bench.pilot.events)
    trace = await bench.room.trace(start_ns)
    check(trace.distance_m(start_ns) > 0.1, "did not reach the wall")
    closest = min(row["front_m"] for row in trace.rows)
    check(closest >= Safety.OBSTACLE_STOP_M, f"stopped {closest} m from the wall")
    result.note(f"blocked で終了、壁まで {closest:.3f} m（合格 0.25 m 以上）")
    await asyncio.sleep(0.5)
    again_ns = (await bench.room.trace(2**62)).now_ns
    await bench.play("long")
    check((await bench.finished())["code"] == "blocked", bench.pilot.events)
    await asyncio.sleep(1)
    moved_m = (await bench.room.trace(again_ns)).distance_m(again_ns)
    check(moved_m <= STILL_M, f"moved {moved_m} m toward the wall")
    check(not bench.pilot.status["allow"]["forward"], bench.pilot.status)
    result.note(f"もう一度始めても {moved_m * 1000:.2f} mm しか動かずに終わる")


async def killed_while_saving(bench: Bench, result: Measured) -> None:
    """P3a-10。"""
    chooser = random.Random(3)  # noqa: S311  止める時刻をずらすだけ
    await bench.clear()
    await bench.save(largest("kept") | {"name": "0"})
    current, outcomes = "0", {"済み": 0, "していない": 0}
    for trial in range(1, 7):
        definition = largest("kept") | {"name": str(trial)}
        task = asyncio.create_task(bench.put(definition, bench.revisions["kept"]))
        await asyncio.sleep(chooser.uniform(0.0, 0.03))
        await bench.room.fault("proc.kill behavior")
        accepted = (await task).status_code == 200
        for _ in range(75):
            if (await bench.call("GET")).status_code == 200:
                break
            await asyncio.sleep(0.2)
        [saved] = [action for action in await bench.list() if action["id"] == "kept"]
        check(saved["name"] in (current, str(trial)), f"unexpected name {saved['name']}")
        check(saved == largest("kept") | {"name": saved["name"]}, "a broken definition")
        check(not accepted or saved["name"] == str(trial), "lost after it was accepted")
        outcomes["済み" if saved["name"] == str(trial) else "していない"] += 1
        current = saved["name"]
    script = (
        "import sqlite3; db = sqlite3.connect('/var/lib/robot-base/robot.db');"
        " result = db.execute('PRAGMA integrity_check').fetchone()[0];"
        " raise SystemExit(result != 'ok')"
    )
    await asyncio.to_thread(compose, "exec", "-T", "robot", "python", "-c", script)
    await bench.clear()
    result.note(f"6回の強制終了で、保存は {outcomes}。DB の検査は ok")


type Case = Callable[[Bench, Measured], Awaitable[None]]


def with_option(case: Callable[..., Awaitable[None]], option: Any) -> Case:
    return lambda bench, result: case(bench, result, option)


CASES: list[tuple[str, str, Case]] = [
    ("P6a-02", "首の最初の信号", head_waits_for_a_person),
    ("P6a-03", "段差の位置", tells_where_the_floor_is_missing),
    ("P3a-02", "標準の5種の再生", plays_builtin),
    ("P3a-03", "自作の定義", saves_restarts_plays_deletes),
    ("P3a-05", "再生中の段差", cliff),
    ("OQ-19", "壁へ前進するアクション", blocked_by_a_wall),
    ("P3a-06", "異常な切断", with_option(disconnected, "net.drop")),
    ("P3a-06", "正常な切断", with_option(disconnected, "close")),
    ("P3a-06", "robot-api の強制終了", with_option(disconnected, "api")),
    ("P3a-06", "黙って消えた端末", with_option(disconnected, "silent")),
    ("P3a-06", "同じ端末への引き継ぎ", handed_over),
    ("P3a-07", "再生中の緊急停止", with_option(estop, False)),
    ("P3a-07", "操縦権のない端末の緊急停止", with_option(estop, True)),
    ("P3a-08", "再生中の behavior の固まり", stuck_behavior),
    ("F-12", "再生中の robot-api の固まり", stuck_api),
    ("P3a-09", "上限の大きさの20件", twenty_largest),
    ("P3a-10", "保存中の強制終了", killed_while_saving),
]


async def attempt(bench: Bench, case: Case) -> Measured:
    result = Measured()
    try:
        await case(bench, result)
    except Exception as error:  # noqa: BLE001  1つ失敗しても、残りの結果を出す
        result.failures.append(f"{type(error).__name__}: {error}")
    finally:
        await bench.close()
    return result


async def run(started: float, cases: list[tuple[str, str, Case]], wanted: set[str]) -> bool:
    ok = True

    def report(name: str, lines: list[str], failures: list[str]) -> None:
        nonlocal ok
        ok = ok and not failures
        print(f"{'FAIL' if failures else 'PASS'} {name}: {'; '.join(lines)}", flush=True)
        for failure in failures:
            print(f"     不合格: {failure}", flush=True)

    token = read_token()
    async with httpx.AsyncClient(timeout=10) as http:
        report("起動", [await wait_for_start(started, token, http)], [])
        bench = Bench(token, http)
        retries: list[str] = []
        for identifier, title, case in cases:
            if wanted and identifier.upper() not in wanted:
                continue
            for remaining in range(MAX_RETRIES, -1, -1):
                lines = len(await robot_log())
                result = await attempt(bench, case)
                if not result.failures or remaining == 0:
                    break
                # 開発機の遅れによる SENSOR_FAULT だけを、記録を残してやり直す（OQ-10、OQ-27）
                delays = host_delays((await robot_log())[lines:], await robot_log("sim"))
                if not delays:
                    break
                retries.append(f"{identifier}（{'、'.join(delays)}）")
                detail = "; ".join(result.lines + result.failures)
                print(f"RETRY {identifier} {title}: {'、'.join(delays)}: {detail}", flush=True)
            report(f"{identifier} {title}", result.lines, result.failures)
    logs = await asyncio.to_thread(compose_logs)
    report("制御周期", [loop_timing(logs), retry_note(retries)], [])
    try:
        report("秘密の値", [check_secrets({"logs": logs}, bench.secrets)], [])
    except Failure as error:
        report("秘密の値", [], [str(error)])
    return ok


def main(cases: list[tuple[str, str, Case]], log: str) -> int:
    ok = False
    wanted = {argument.upper() for argument in sys.argv[1:]}
    try:
        ok = asyncio.run(run(start_simulator(), cases, wanted))
        Path(__file__).with_name("build").mkdir(exist_ok=True)
        save_logs(log)
    finally:
        compose("down", "--volumes")
    return 0 if ok else 1


if __name__ == "__main__":
    # ときどきだけ起きる遅れを見つけるために、同じ試験を続けて行う
    rounds = int(os.environ.get("ROUNDS", "1"))
    sys.exit(main(CASES * rounds, "actions.log"))
