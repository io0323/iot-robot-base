"""映像の結合試験（E-10、P4c-04〜P4c-08、P4c-10、P4c-11 と、P4c-09 の本体の側）。

停止までの時間の合格の値は、故障の試験と同じ設計書の値を使う。
引数に E-10 のように書くと、その試験だけを行う。
"""

import asyncio
import contextlib
import itertools
import json
import statistics
import sys
import time
from typing import Self

import fault_tests
from action_tests import SILENT_LIMIT_MS, START_X_M, Case, logged, main
from action_tests import Bench as ActionBench
from fault_tests import Measured, estop_as_the_last_message, robot_log
from patrol_tests import Bench as PatrolBench
from patrol_tests import in_the_room, until, whole
from robot_base_common.constants import Drive, Protocol, Video
from robot_base_common.video import VideoFrame, unpack
from sim_client import API, SIM, Trace, check, compose_output, is_still
from websockets.asyncio.client import ClientConnection, connect
from websockets.exceptions import ConnectionClosed

LONG_WATCH_S = 180
MIN_FPS = 14.0
MANY = 5
OPERATION_LIMIT_MS = 150
# アプリは、スティックが動いてもこの間隔より早くは送らない。測れない分として、いちばん長い待ちを足す
SEND_WAIT_MS = Drive.MIN_INTERVAL_MS
OPERATIONS = 20
MOVING_MPS = 0.005
SLOWER_LIMIT = 1.1
MEMORY_S = 600
MEMORY_EVERY_S = 30
# 起動した直後の増え方を除き、最初と最後の2分の中央値を比べる
MEMORY_WARM_UP_S = 60
MEMORY_COMPARED = 4
# 遅い端末1台のために溜めうるのは、送信の溜めと画像の数枚で 1 MB に満たない。
# そこに、測定のばらつきを足した値
MEMORY_GROWTH_KB = 4096
PROCESSES = ("robot_base_api", "robot_base_behavior")


class Viewer:
    """映像を見る端末の代わり。"""

    def __init__(self, connection: ClientConnection, every_s: float) -> None:
        self.connection = connection
        self.frames: list[tuple[float, VideoFrame]] = []
        # 緊急停止を、中継を最後に通った通信にする間は送らない
        self.quiet = False
        self._every_s = every_s
        self._tasks = [asyncio.create_task(self._receive()), asyncio.create_task(self._ping())]

    @classmethod
    async def open(cls, token: str, every_s: float = 0.0) -> Self:
        """every_s を長くすると、受け取りの遅い端末になる。"""
        headers = {"X-Protocol-Version": "1", "Authorization": f"Bearer {token}"}
        connection = await connect(
            f"ws://{API}/v1/video",
            additional_headers=headers,
            max_size=Video.MAX_FRAME_BYTES,
            max_queue=1 if every_s else 16,
            ping_interval=None,
        )
        return cls(connection, every_s)

    async def close(self) -> None:
        for task in self._tasks:
            task.cancel()
        await asyncio.gather(*self._tasks, return_exceptions=True)
        self.connection.transport.abort()

    async def _receive(self) -> None:
        with contextlib.suppress(ConnectionClosed):
            async for data in self.connection:
                if isinstance(data, bytes):
                    # 時刻は、この開発機の壁時計。撮影時刻と比べるときに、ずれを引く
                    self.frames.append((time.time() * 1000, unpack(data)))
                if self._every_s:
                    await asyncio.sleep(self._every_s)

    async def _ping(self) -> None:
        with contextlib.suppress(ConnectionClosed):
            while True:
                if not self.quiet:
                    await self.connection.send(json.dumps({"v": 1, "type": "ping", "t": 0}))
                await asyncio.sleep(Protocol.PING_INTERVAL_MS / 1000)

    async def next_frame(self, limit_s: float = 5) -> None:
        count = len(self.frames)

        async def arrived() -> bool:
            return len(self.frames) > count

        await until(arrived, limit_s, 0.01)


class SlowViewers:
    """受け取りの遅い2台。1台は毎秒2枚だけ、もう1台は受け取らずに黙り、切られたらつなぎ直す。"""

    def __init__(self, token: str) -> None:
        self._token = token
        self.viewers: list[Viewer] = []
        self.quiet = False
        self.opened = 0
        self._tasks = [
            asyncio.create_task(self._keep(every_s, renew_s))
            for every_s, renew_s in ((0.5, None), (3600.0, 8.0))
        ]

    async def __aenter__(self) -> Self:
        await asyncio.sleep(2)
        return self

    async def __aexit__(self, *_error: object) -> None:
        for task in self._tasks:
            task.cancel()
        await asyncio.gather(*self._tasks, return_exceptions=True)

    def silence(self) -> None:
        self.quiet = True
        for viewer in self.viewers:
            viewer.quiet = True

    async def _keep(self, every_s: float, renew_s: float | None) -> None:
        while True:
            if self.quiet:
                await asyncio.sleep(0.1)
                continue
            viewer = await Viewer.open(self._token, every_s)
            self.viewers.append(viewer)
            self.opened += 1
            try:
                async with asyncio.timeout(renew_s):
                    await viewer.connection.wait_closed()
            except TimeoutError:
                pass
            finally:
                self.viewers.remove(viewer)
                await viewer.close()
            await asyncio.sleep(0.5)


async def clock_offset_ms(bench: ActionBench) -> float:
    """本体の壁時計から、開発機の壁時計を引いた値。往復がいちばん短かった問い合わせから見積もる。"""
    best = (float("inf"), 0.0)
    for _ in range(20):
        sent = time.time() * 1000
        wall_ms = (await bench.http.get(f"{SIM}/trace", params={"since_ns": 2**62})).json()[
            "wall_ms"
        ]
        received = time.time() * 1000
        best = min(best, (received - sent, wall_ms - (sent + received) / 2))
    return best[1]


async def three_minutes(bench: ActionBench, result: Measured) -> None:
    """P4c-04。"""
    offsets = [await clock_offset_ms(bench)]
    viewer = await Viewer.open(bench.token)
    try:
        await viewer.next_frame()
        await asyncio.sleep(LONG_WATCH_S)
        check(viewer.connection.close_code is None, "closed")
    finally:
        await viewer.close()
    offsets.append(await clock_offset_ms(bench))
    frames = viewer.frames
    spent_s = (frames[-1][0] - frames[0][0]) / 1000
    fps = (len(frames) - 1) / spent_s
    result.note(f"{spent_s:.0f} 秒で平均 {fps:.2f} fps（合格 {MIN_FPS:g} fps 以上）")
    check(spent_s >= LONG_WATCH_S - 1, f"stopped after {spent_s:.0f} s")
    if fps < MIN_FPS:
        result.failures.append(f"{fps:.2f} fps")
    sequences = [frame.seq for _, frame in frames]
    check(all(a < b for a, b in itertools.pairwise(sequences)), "out of order")
    delays = [at_ms - frame.captured_at_ms + offsets[0] for at_ms, frame in frames]
    gaps = [after[0] - before[0] for before, after in itertools.pairwise(frames)]
    size = statistics.median(len(frame.jpeg) for _, frame in frames)
    result.note(
        f"撮影から受信まで 中央値 {statistics.median(delays):.0f} ms、最大 {max(delays):.0f} ms"
        f"（時計のずれの見積もりの変化 {abs(offsets[1] - offsets[0]):.0f} ms）"
    )
    result.note(f"届く間隔の最大 {max(gaps):.0f} ms、1枚の中央値 {size / 1000:.0f} kB")


async def operation_ms(bench: fault_tests.Bench) -> float:
    """操縦中に1つだけ指令を送り、中継を通ってから、車輪が動き出すまで。"""
    pilot = bench.pilot
    pilot.command = (0.0, 0.0)
    await asyncio.sleep(1.2)
    pilot.quiet = True
    pilot.command = None
    await asyncio.sleep(Drive.PERIOD_MS / 1000)
    await pilot.drive(0.2, 0.0)
    await asyncio.sleep(0.15)
    at_ns = (await bench.room.trace(2**62)).last_from_app_ns
    # 記録の全部を読む間に指令が途切れると、通信断で止まる。先に送り始める
    pilot.command = (0.0, 0.0)
    pilot.quiet = False
    assert at_ns is not None  # noqa: S101
    trace = await bench.room.trace(at_ns)
    check(pilot.status["mode"] == "MANUAL", pilot.status)
    return trace.first_ms(at_ns, lambda row: row["left_mps"] >= MOVING_MPS)


async def with_slow_viewers(bench: ActionBench, result: Measured) -> None:
    """E-10。"""
    faults = fault_tests.Bench(bench.token, bench.http)
    try:
        await faults.prepare()
        await faults.manual()
        alone = [await operation_ms(faults) for _ in range(OPERATIONS)]
        async with SlowViewers(bench.token) as slow:
            slowed = []
            for _ in range(OPERATIONS):
                # 遅い端末の ping が、最後に通った通信にならないようにする
                for viewer in slow.viewers:
                    viewer.quiet = True
                slowed.append(await operation_ms(faults))
                for viewer in slow.viewers:
                    viewer.quiet = False
            result.note(
                f"遅い端末がないとき 中央値 {statistics.median(alone):.0f} ms、"
                f"最大 {max(alone):.0f} ms。あるとき 中央値 {statistics.median(slowed):.0f} ms"
                f"（遅い端末の接続は {slow.opened} 回）"
            )
            result.at_most(
                f"操作の遅延の最大（送るまでの待ち {SEND_WAIT_MS} ms を含む）",
                max(slowed) + SEND_WAIT_MS,
                OPERATION_LIMIT_MS,
            )
            await faults.pilot.must("mode.stop")
            await faults.room.place()
            await faults.run_up()
            slow.silence()
            trace, at_ns = await estop_as_the_last_message(faults)
            result.at_most("緊急停止のブレーキ", trace.brake_ms(at_ns), 40)
    finally:
        if hasattr(faults, "pilot"):
            await faults.pilot.close()


async def patrol_with_many(bench: PatrolBench, result: Measured) -> None:
    """P4c-06、P4c-07。同じ巡回を、配らないときと、5台へ配るときで比べる。"""
    periods = []
    for count in (0, MANY):
        viewers = [await Viewer.open(bench.token) for _ in range(count)]
        lines = len(await robot_log())
        try:
            result.note(f"{count} 台へ配る巡回")
            await whole(bench, result)
            for viewer in viewers:
                check(viewer.connection.close_code is None, "closed during the patrol")
                await viewer.next_frame()
        finally:
            for viewer in viewers:
                await viewer.close()
        log = (await robot_log())[lines:]
        timings = logged(log, "vision.timing")
        frames = sum(entry["count"] for entry in timings)
        check(frames > 0, "no detection")
        periods.append(sum(e["mean_ms"] * e["count"] for e in timings) / frames)
        beats = [entry["max_interval_ms"] for entry in logged(log, "gateway.beat_timing")]
        check(bool(beats), "no beats of robot-api")
        result.at_most("robot-api の心拍の間隔の最大", max(beats), 200)
        if viewers:
            spans = [(v.frames[-1][0] - v.frames[0][0]) / 1000 for v in viewers]
            rates = [(len(v.frames) - 1) / span for v, span in zip(viewers, spans, strict=True)]
            result.note(f"いちばん遅い端末で {min(rates):.1f} fps")
        await bench.pilot.close()
    result.note(f"検出の周期の平均 {periods[0]:.1f} ms → {periods[1]:.1f} ms")
    ratio = periods[1] / periods[0]
    if ratio >= SLOWER_LIMIT:
        result.failures.append(f"検出の周期が {ratio:.2f} 倍")


async def memory_kb() -> dict[str, int]:
    """Python の2つのプロセスの、実際に使っている大きさ。"""
    script = (
        "for p in /proc/[0-9]*; do "
        'echo "$(tr "\\0" " " < $p/cmdline 2>/dev/null)|$(grep VmRSS $p/status 2>/dev/null)"; done'
    )
    output = await asyncio.to_thread(compose_output, "exec", "-T", "robot", "sh", "-c", script)
    found = {}
    for line in output.splitlines():
        command, _, rss = line.partition("|")
        for name in PROCESSES:
            if f"-m {name}" in command and "VmRSS" in rss:
                found[name] = int(rss.split()[1])
    check(set(found) == set(PROCESSES), output)
    return found


async def ten_minutes(bench: ActionBench, result: Measured) -> None:
    """P4c-08。"""
    samples: list[dict[str, int]] = []
    fast = await Viewer.open(bench.token)
    try:
        async with SlowViewers(bench.token) as slow:
            await asyncio.sleep(MEMORY_WARM_UP_S)
            until_s = time.monotonic() + MEMORY_S - MEMORY_WARM_UP_S
            while time.monotonic() < until_s:
                samples.append(await memory_kb())
                fast.frames = fast.frames[-1:]
                await asyncio.sleep(MEMORY_EVERY_S)
            samples.append(await memory_kb())
            result.note(f"{MEMORY_S // 60} 分間、遅い端末の接続は {slow.opened} 回")
            await fast.next_frame()
    finally:
        await fast.close()
    for name in PROCESSES:
        values = [sample[name] for sample in samples]
        first = statistics.median(values[:MEMORY_COMPARED])
        last = statistics.median(values[-MEMORY_COMPARED:])
        result.note(
            f"{name} 最初 {first / 1024:.1f} MB、最後 {last / 1024:.1f} MB、"
            f"最大 {max(values) / 1024:.1f} MB"
            f"（{MEMORY_EVERY_S} 秒ごとに {' '.join(f'{value / 1024:.1f}' for value in values)}）"
        )
        result.at_most(f"{name} の増え方", last - first, MEMORY_GROWTH_KB, "kB")


async def drives_without_the_video(bench: ActionBench, result: Measured) -> None:
    """P4c-09 の本体の側。表示は、アプリの試験で確かめる。"""
    faults = fault_tests.Bench(bench.token, bench.http)
    viewer = await Viewer.open(bench.token)
    try:
        await faults.prepare(-1.4)
        await viewer.next_frame()
        await faults.manual()
        faults.pilot.command = (0.2, 0.0)
        await asyncio.sleep(1.3)
        begin_ns = (await faults.room.trace(2**62)).now_ns
        await faults.room.fault("camera.freeze")
        await asyncio.sleep(1.5)
        count = len(viewer.frames)
        await asyncio.sleep(1)
        check(len(viewer.frames) == count, "the frozen camera still gives frames")
        await faults.room.fault("camera.thaw")
        await viewer.next_frame()
        await viewer.close()
        await asyncio.sleep(1.5)
        trace = await faults.room.trace(begin_ns)
        check(faults.pilot.status["mode"] == "MANUAL", faults.pilot.status)
        slowest = min(row["left_mps"] for row in trace.rows)
        check(slowest > 0.15, f"slowed to {slowest} m/s")
        result.note(f"カメラの停止と切断の間も走り続ける（最低 {slowest:.2f} m/s）")
    finally:
        await faults.room.fault("camera.thaw")
        await viewer.close()
        if hasattr(faults, "pilot"):
            await faults.pilot.close()


async def made_only_while_watched(bench: ActionBench, result: Measured) -> None:
    """P4c-10 の本体の側。"""
    lines = len(await robot_log())
    await asyncio.sleep(1)
    check(not logged((await robot_log())[lines:], "video.opened"), "made without a viewer")
    viewers = [await Viewer.open(bench.token) for _ in range(2)]
    try:
        for viewer in viewers:
            await viewer.next_frame()
        await viewers[0].close()
        await viewers[1].next_frame()
        check(not logged((await robot_log())[lines:], "video.closed"), "stopped for the other")
    finally:
        for viewer in viewers:
            await viewer.close()

    async def stopped() -> bool:
        return bool(logged((await robot_log())[lines:], "video.closed"))

    await until(stopped, 5, 0.2)
    opened = logged((await robot_log())[lines:], "video.opened")
    check(len(opened) == 1, opened)
    result.note("最後の1台が離れると、作るのをやめる")


async def only_the_control_is_silent(bench: ActionBench, result: Measured) -> None:
    """P4c-11。映像の接続が生きていても、操作用が黙れば中断する（OQ-23）。"""
    viewer = await Viewer.open(bench.token)
    try:
        await bench.prepare(START_X_M)
        await viewer.next_frame()
        await bench.run_up()
        lines = len(await robot_log())
        # 操作用の最後の通信の時刻を読むまでは、映像の側も黙らせる
        bench.pilot.quiet = viewer.quiet = True
        await asyncio.sleep(0.5)
        at_ns = (await bench.room.trace(2**62)).last_from_app_ns
        assert at_ns is not None  # noqa: S101
        viewer.quiet = False
        await asyncio.sleep(SILENT_LIMIT_MS / 1000 + 1)
        trace: Trace = await bench.room.trace()
        result.at_most("最後の通信から減速の開始", trace.slowing_ms(at_ns), SILENT_LIMIT_MS)
        ended = logged((await robot_log())[lines:], "action.finished")
        check([entry["code"] for entry in ended] == ["disconnected"], ended)
        check(is_still(await bench.room.state()), "still moving")
        # 映像は届き続けている
        await viewer.next_frame()
        result.note("その間も映像は届く")
    finally:
        await viewer.close()


CASES: list[tuple[str, str, Case]] = [
    ("P4c-10", "見る端末がある間だけ作る", made_only_while_watched),
    ("P4c-09", "カメラの停止と、映像だけの切断", drives_without_the_video),
    ("P4c-11", "操作用の接続だけの沈黙", only_the_control_is_silent),
    ("E-10", "受け取りの遅い端末", with_slow_viewers),
    ("P4c-04", "3分間の受信", three_minutes),
    ("P4c-06", "5台へ配りながらの巡回", in_the_room(patrol_with_many)),
    ("P4c-08", "遅い端末とメモリー", ten_minutes),
]

if __name__ == "__main__":
    sys.exit(main(CASES, "video.log"))
