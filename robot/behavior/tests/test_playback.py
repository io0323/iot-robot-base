"""再生と、その終わり方。首と車体は、指令のとおりに動くものとして計算する。"""

import asyncio
import json
import os
import signal
import sys
import tempfile
import threading
import time
from collections.abc import AsyncIterator, Coroutine
from itertools import pairwise
from pathlib import Path
from typing import Any

import pytest
from action_samples import largest
from robot_base_behavior.action.definition import ActionDefinition, EyePattern, SoundClip
from robot_base_behavior.action.interpolate import angle_at
from robot_base_behavior.action.player import Playback
from robot_base_behavior.action.service import ActionService
from robot_base_behavior.control_server import ControlServer
from robot_base_behavior.media import LogMedia, ThreadedMedia
from robot_base_behavior.mode import ModeManager
from robot_base_behavior.settings import DriveLimits
from robot_base_behavior.store import RobotStore
from robot_base_common.framing import Message
from robot_base_common.ipc import IpcClient, IpcPeer, IpcServer
from robot_base_common.messages import FinishCode, ModeName, Reply, Source, Telemetry

CONFIG = Path(__file__).parents[2] / "deploy/robot.toml"
LIMITS = DriveLimits(0.3, 0.15, 1.0)
FREE = {"forward": True, "backward": True, "rotate": True, "limit_mps": 0.3}


class Body:
    """motiond の代わり。最後の指令のとおりに、すぐ動く。"""

    def __init__(self, pan_deg: float | None = 0.0, tilt_deg: float | None = 0.0) -> None:
        self.head: tuple[float | None, float | None] = (pan_deg, tilt_deg)
        self.safety = "OK"
        self.allow: dict[str, Any] = dict(FREE)
        self.lost = False
        # None でなければ、指令に関係なくこの速さで動き続ける
        self.coasting_mps: float | None = None
        self.yaw_deg = 0.0
        self.beats: list[str] = []
        self.heads: list[tuple[float, float, float]] = []
        self.velocities: list[tuple[float, float, float]] = []
        self.sources: set[str] = set()

    @property
    def telemetry(self) -> Telemetry | None:
        if self.lost:
            return None
        speed, turn = self.velocities[-1][1:] if self.velocities else (0.0, 0.0)
        self.yaw_deg += turn
        return Telemetry.model_validate(
            {
                "type": "telemetry",
                "safety": self.safety,
                "reasons": [],
                "allow": self.allow,
                "speed_mps": speed if self.coasting_mps is None else self.coasting_mps,
                "yaw_deg": self.yaw_deg,
                "pan_deg": self.head[0],
                "tilt_deg": self.head[1],
                "battery_v": 7.8,
            }
        )

    def send_beat(self, mode: ModeName) -> None:
        self.beats.append(mode)

    def send_velocity(
        self,
        linear_mps: float,
        angular_rps: float,
        expires_mono_ns: int,
        source: Source = "MANUAL",
    ) -> None:
        assert 0 < expires_mono_ns - time.monotonic_ns() <= 300_000_000
        self.sources.add(source)
        self.velocities.append((time.monotonic(), linear_mps, angular_rps))

    def send_head(self, pan_deg: float, tilt_deg: float) -> None:
        self.head = (pan_deg, tilt_deg)
        self.heads.append((time.monotonic(), pan_deg, tilt_deg))


class Recorder:
    def __init__(self) -> None:
        self.calls: list[tuple[float, str]] = []

    @property
    def names(self) -> list[str]:
        return [name for _, name in self.calls]

    def show_eyes(self, pattern: EyePattern) -> None:
        self.calls.append((time.monotonic(), pattern))

    def play_sound(self, clip: SoundClip) -> None:
        self.calls.append((time.monotonic(), clip))

    def stop_sound(self) -> None:
        self.calls.append((time.monotonic(), "silence"))


def definition(duration_ms: int, action_id: str = "wave", **tracks: Any) -> ActionDefinition:
    names = {"pan": "head.pan", "tilt": "head.tilt"}
    return ActionDefinition.parse(
        {
            "schema": 1,
            "id": action_id,
            "name": "自作",
            "duration_ms": duration_ms,
            "tracks": {names.get(name, name): points for name, points in tracks.items()},
        }
    )


def forward(duration_ms: int = 5000, linear_mps: float = 0.2, turn: float = 0.0) -> Any:
    start = {"t": 0, "linear_mps": linear_mps, "angular_rps": turn}
    return definition(
        duration_ms, drive=[start, {"t": duration_ms, "linear_mps": 0, "angular_rps": 0}]
    )


def playback(item: ActionDefinition, body: Body, media: Recorder) -> Playback:
    pan_deg, tilt_deg = body.head
    head = None if pan_deg is None or tilt_deg is None else (pan_deg, tilt_deg)
    return Playback(item, body, media, head)


def check_smooth(heads: list[tuple[float, float, float]], limit_dps: float = 120) -> None:
    for (t0, *before), (t1, *after) in pairwise(heads):
        for a, b in zip(before, after, strict=True):
            # 周期の揺れの分だけ余裕を見る
            assert abs(b - a) <= limit_dps * max(t1 - t0, 0.05) * 1.3


async def test_plays_the_head_the_eyes_and_the_sound_on_time() -> None:
    body, media = Body(pan_deg=-10, tilt_deg=5), Recorder()
    item = definition(
        600,
        pan=[{"t": 0, "deg": 20}, {"t": 300, "deg": 0}, {"t": 600, "deg": 30}],
        eyes=[{"t": 100, "pattern": "happy"}, {"t": 400, "pattern": "alert"}],
        sound=[{"t": 200, "clip": "beep_ok"}],
    )
    started = time.monotonic()
    assert await playback(item, body, media).run() == "completed"
    # 首を30度動かす 0.25 秒、再生 0.6 秒、戻す 1 秒
    assert 1.8 <= time.monotonic() - started < 2.3
    check_smooth(body.heads)
    first = next(i for i, (_, pan, _) in enumerate(body.heads) if pan == 20)
    begin = next(at for at, pan, _ in body.heads[first + 1 :] if pan <= 20)
    assert begin - started == pytest.approx(0.25, abs=0.12)
    last = next(i for i, (_, pan, _) in enumerate(body.heads) if pan == 30)
    pan = item.tracks.pan
    assert pan is not None
    for at, angle, tilt_deg in body.heads[first + 1 : last]:
        assert angle == pytest.approx(angle_at(pan, (at - begin) * 1000), abs=3)
        assert tilt_deg == 5  # 帯のない方は動かさない
    assert body.heads[-1][1:] == (0, 0)
    assert body.velocities == []
    assert media.names == ["happy", "beep_ok", "alert", "normal"]
    for (at, _), expected in zip(media.calls, (0.1, 0.2, 0.4), strict=False):
        assert at - begin == pytest.approx(expected, abs=0.06)


async def test_sends_targets_at_20_hz() -> None:
    body = Body()
    await playback(forward(1000), body, Recorder()).run()
    moving = [at for at, linear, _ in body.velocities if linear]
    assert 18 <= len(moving) <= 21
    assert body.sources == {"ACTION"}
    assert all(linear in (0.2, 0) for _, linear, _ in body.velocities)
    assert body.velocities[-1][1:] == (0, 0)
    assert body.heads == []  # 首の帯がなければ、首を動かさない


async def test_does_not_send_missed_cycles_together() -> None:
    body = Body()
    item = definition(
        600,
        pan=[{"t": 0, "deg": 0}, {"t": 600, "deg": 60}],
        sound=[{"t": 200, "clip": "beep_ok"}, {"t": 250, "clip": "beep_error"}],
    )
    media = Recorder()
    task = asyncio.create_task(playback(item, body, media).run())
    await asyncio.sleep(0.12)
    before = len(body.heads)
    time.sleep(0.3)  # noqa: ASYNC251  ループが固まった場合
    await asyncio.sleep(0.02)
    assert len(body.heads) - before <= 2
    await task
    assert media.names == ["beep_error", "normal"]  # 過ぎた音は鳴らさない


async def test_sleep_keeps_the_head_and_the_eyes() -> None:
    body, media = Body(), Recorder()
    item = definition(
        200,
        "sleep",
        tilt=[{"t": 0, "deg": 0}, {"t": 200, "deg": -20}],
        eyes=[{"t": 0, "pattern": "sleepy"}],
    )
    assert await playback(item, body, media).run() == "completed"
    assert body.head == (0, -20)
    assert media.names == ["sleepy"]


async def test_an_empty_action_only_waits() -> None:
    body, media = Body(None, None), Recorder()
    started = time.monotonic()
    assert await playback(definition(300), body, media).run() == "completed"
    assert 0.3 <= time.monotonic() - started < 0.4
    assert body.heads == body.velocities == []


def test_unknown_head_angle_is_refused() -> None:
    item = definition(300, pan=[{"t": 0, "deg": 0}])
    with pytest.raises(ValueError, match="unknown"):
        playback(item, Body(None, 0), Recorder())


@pytest.mark.parametrize("code", ["cancelled", "disconnected"])
async def test_interrupt_stops_at_once_and_stays(code: FinishCode) -> None:
    body, media = Body(), Recorder()
    item = definition(
        5000,
        pan=[{"t": 0, "deg": 0}, {"t": 5000, "deg": 80}],
        drive=[
            {"t": 0, "linear_mps": 0.2, "angular_rps": 0},
            {"t": 5000, "linear_mps": 0, "angular_rps": 0},
        ],
        eyes=[{"t": 0, "pattern": "happy"}],
    )
    play = playback(item, body, media)
    task = asyncio.create_task(play.run())
    await asyncio.sleep(0.33)
    at = time.monotonic()
    head = body.head
    play.interrupt(code)
    play.interrupt("safety_stop")  # 最初の理由を残す
    assert await task == code
    after = [velocity for velocity in body.velocities if velocity[0] >= at]
    assert after[0][0] - at < 0.02  # 次の周期を待たない
    assert all(velocity[1:] == (0, 0) for velocity in after)
    assert body.head == head  # 中央へ戻さない
    assert media.names == ["happy", "silence", "normal"]


async def test_interrupt_before_the_start_sends_nothing() -> None:
    body, media = Body(), Recorder()
    play = playback(definition(500, pan=[{"t": 0, "deg": 0}]), body, media)
    play.interrupt("disconnected")
    assert await play.run() == "disconnected"
    assert body.heads == []


async def test_interrupt_while_moving_to_the_first_point_or_back() -> None:
    item = definition(100, pan=[{"t": 0, "deg": 60}])
    for wait_s in (0.2, 1.0):
        body, media = Body(), Recorder()
        play = playback(item, body, media)
        task = asyncio.create_task(play.run())
        await asyncio.sleep(wait_s)
        play.interrupt("cancelled")
        assert await task == "cancelled"
        assert 0 < (body.head[0] or 0) < 60
        assert body.velocities == []


async def test_stops_when_not_safe() -> None:
    for change in ("SAFE_STOP", "E_STOP", "lost"):
        body = Body()
        play = playback(forward(), body, Recorder())
        task = asyncio.create_task(play.run())
        await asyncio.sleep(0.1)
        if change == "lost":
            body.lost = True
        else:
            body.safety = change
        play.observe()
        assert await task == "safety_stop"
        assert body.velocities[-1][1:] == (0, 0)


@pytest.mark.parametrize(
    ("linear_mps", "turn", "allow"),
    [
        (0.2, 0.0, {"forward": False}),
        (-0.15, 0.0, {"backward": False}),
        (0.0, 0.5, {"rotate": False}),
        (0.0, -0.5, {"rotate": False}),
        (0.2, 0.0, {"limit_mps": 0.08}),
        (-0.15, 0.0, {"limit_mps": 0.08}),
    ],
)
async def test_blocked_directions(linear_mps: float, turn: float, allow: dict[str, Any]) -> None:
    item = forward(2000, linear_mps, turn)
    body = Body()
    body.allow |= allow
    assert await playback(item, body, Recorder()).run() == "blocked"
    assert all(velocity[1:] == (0, 0) for velocity in body.velocities)  # 一度も走らせない

    body = Body()
    play = playback(item, body, Recorder())
    task = asyncio.create_task(play.run())
    await asyncio.sleep(0.1)
    body.allow |= allow
    play.observe()
    assert await task == "blocked"
    # 走らない向きが禁止されていても、続ける
    body = Body()
    body.allow |= {"forward": True, "backward": True, "rotate": True, "limit_mps": 0.3}
    body.allow |= {"backward": False} if linear_mps >= 0 else {"forward": False}
    assert await playback(forward(200, linear_mps, turn), body, Recorder()).run() == "completed"


async def test_waits_until_the_robot_is_still_at_most_one_second() -> None:
    for speed_mps, shortest, longest in ((0.1, 1.2, 1.5), (-0.019, 0.2, 0.6)):
        body = Body()
        body.coasting_mps = speed_mps
        started = time.monotonic()
        assert await playback(forward(200), body, Recorder()).run() == "completed"
        assert shortest <= time.monotonic() - started < longest


# --- 目と音 ---


async def test_broken_media_does_not_stop_the_playback(caplog: pytest.LogCaptureFixture) -> None:
    release = threading.Event()

    class Broken(Recorder):
        def show_eyes(self, pattern: EyePattern) -> None:
            raise OSError("no LED")

        def play_sound(self, clip: SoundClip) -> None:
            release.wait(5)

    device = Broken()
    media = ThreadedMedia(device)
    points = [{"t": 0, "pattern": "happy"}]
    item = definition(200, eyes=points, sound=[{"t": 0, "clip": "beep_ok"}])
    started = time.monotonic()
    assert await Playback(item, Body(), media, None).run() == "completed"
    assert time.monotonic() - started < 0.4
    for _ in range(200):
        media.stop_sound()  # 固まっていても待たない
    release.set()
    await asyncio.sleep(0.1)
    assert "media.failed" in caplog.text and "media.dropped" in caplog.text
    assert device.names.count("silence") >= 90


# --- モードと受付 ---


class Service:
    """control.sock につないだ robot-api の代わり。"""

    def __init__(self, directory: Path, body: Body) -> None:
        self.body = body
        self.media = Recorder()
        self.store = RobotStore(directory / "robot.db")
        self.modes = ModeManager(body)
        self.actions = ActionService(self.store, body, self.media, LIMITS)
        self.server = ControlServer(
            directory / "control.sock",
            self.modes,
            body,  # type: ignore[arg-type]
            self.store,
            self.actions,
        )
        self.received: list[Message] = []
        self.client = IpcClient(directory / "control.sock", self.received.append)
        self.tasks: list[asyncio.Task[None]] = []
        self._count = 0

    async def start(self) -> None:
        self.tasks = [
            asyncio.create_task(self.server.run(self.modes.finish_self_check)),
            asyncio.create_task(self.client.run()),
            asyncio.create_task(self._watch()),
        ]
        while not self.client.connected:
            await asyncio.sleep(0.01)

    async def _watch(self) -> None:
        while True:
            self.modes.check_safety()
            await asyncio.sleep(0.05)

    async def stop(self) -> None:
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        self.store.close()

    def send(self, kind: str, **fields: Any) -> None:
        common = {"client_id": "dev", "recv_mono_ns": time.monotonic_ns()}
        self.client.send({"type": kind, **common, **fields})

    async def ask(self, kind: str, **fields: Any) -> Message:
        self._count += 1
        request_id = str(self._count)
        self.send(kind, request_id=request_id, **fields)
        async with asyncio.timeout(3):
            while True:
                for message in self.received:
                    if message["type"] == "result" and message["request_id"] == request_id:
                        return message
                await asyncio.sleep(0.005)

    async def play(self, action_id: str) -> str | None:
        reply = await self.ask("mode.start", mode="ACTION", action_id=action_id)
        code: str | None = reply["code"]
        return code

    async def finished(self, count: int = 1) -> list[Message]:
        async with asyncio.timeout(6):
            while len(self.events) < count:
                await asyncio.sleep(0.01)
        return self.events

    async def saved_events(self) -> list[tuple[str, str, str]]:
        """終わりの記録は IDLE に戻った後に別のスレッドで書くので、書かれるまで待つ。"""
        query = "SELECT kind, code, detail FROM events"
        async with asyncio.timeout(2):
            while not (rows := self.store._db.execute(query).fetchall()):
                await asyncio.sleep(0.01)
        return rows

    @property
    def events(self) -> list[Message]:
        return [message for message in self.received if message["type"] == "event"]

    def mode(self) -> str:
        return self.modes.mode


@pytest.fixture
async def service() -> AsyncIterator[Service]:
    # ソケットのパスには長さの上限があるので、短い場所に置く
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        service = Service(Path(path), Body())
        await service.start()
        yield service
        await service.stop()


async def test_an_action_runs_and_returns_to_idle(service: Service) -> None:
    started = time.monotonic()
    assert await service.play("nod") is None
    assert time.monotonic() - started < 0.3  # 終わりを待たずに返す
    assert service.mode() == "ACTION"
    assert await service.play("nod") == "INVALID_STATE"
    assert (await service.ask("mode.start", mode="MANUAL"))["code"] == "INVALID_STATE"
    [event] = await service.finished()
    assert abs(event.pop("at_ms") - time.time() * 1000) < 1000
    assert event == {
        "type": "event",
        "kind": "action.finished",
        "code": "completed",
        "detail": "nod",
    }
    assert service.mode() == "IDLE"
    assert service.body.beats == ["IDLE", "ACTION", "IDLE"]
    before_event = service.received[: service.received.index(service.events[0])]
    states = [message["mode"] for message in before_event if message["type"] == "state"]
    assert states[-1] == "IDLE"
    assert await service.saved_events() == [("action.finished", "completed", "nod")]


async def test_reasons_not_to_start(service: Service) -> None:
    assert await service.play("missing") == "NOT_FOUND"
    service.body.safety = "SAFE_STOP"
    assert await service.play("nod") == "SAFETY_NOT_OK"
    service.body.safety = "OK"
    service.body.head = (None, None)
    assert await service.play("nod") == "INVALID_STATE"
    service.body.head = (0.0, 0.0)

    # 応答を待つ時間が過ぎた要求
    old = time.monotonic_ns() - 1_600_000_000
    reply = await service.ask("mode.start", mode="ACTION", action_id="nod", recv_mono_ns=old)
    assert reply["code"] == "BACKEND_UNAVAILABLE"

    # 保存した後に決まりが変わった定義と、設定の上限より速い定義
    db = service.store._db
    db.execute("UPDATE actions SET definition = replace(definition, '25', '90')")
    reply = await service.ask("mode.start", mode="ACTION", action_id="shake")
    assert (reply["code"], reply["path"]) == ("ACTION_INVALID", "tracks.head.pan[1].deg")
    service.actions._limits = DriveLimits(0.3, 0.15, 0.9)
    reply = await service.ask("mode.start", mode="ACTION", action_id="joy")
    assert reply["message"] == "drive[0] angular 1 exceeds 0.9 in config"
    db.execute("DROP TABLE waypoints")
    db.execute("DROP TABLE actions")
    assert await service.play("nod") == "BACKEND_UNAVAILABLE"
    assert service.mode() == "IDLE"
    assert service.body.heads == []
    assert service.body.velocities == []
    assert service.events == []


async def test_safety_lost_while_reading_does_not_start(service: Service) -> None:
    async def prepare() -> Playback | Reply:
        service.body.safety = "E_STOP"
        return playback(definition(100), service.body, service.media)

    def spawn(work: Coroutine[None, None, None]) -> None:
        work.close()
        pytest.fail("started")

    reply = await service.modes.start_action(prepare, spawn, lambda _code: None)
    assert (reply.code, service.mode()) == ("SAFETY_NOT_OK", "IDLE")


async def test_mode_stop_waits_and_nothing_restarts(service: Service) -> None:
    assert await service.play("joy") is None
    await asyncio.sleep(0.2)
    assert (await service.ask("mode.stop"))["code"] is None
    assert service.mode() == "IDLE"
    assert [event["code"] for event in service.events] == ["cancelled"]
    assert (await service.ask("mode.stop"))["code"] == "INVALID_STATE"
    count = len(service.body.velocities)
    await asyncio.sleep(0.2)
    assert len(service.body.velocities) == count


async def test_losing_the_controller_depends_on_the_mode(service: Service) -> None:
    await service.play("joy")
    service.send("controller.lost")
    assert (await service.finished())[0]["code"] == "disconnected"
    assert (await service.ask("mode.start", mode="MANUAL"))["code"] is None
    sent = len(service.body.velocities)
    service.send("controller.lost")
    await asyncio.sleep(0.2)
    # 操縦では何も送らず、motiond の COMM_LOST に任せる
    assert (service.mode(), len(service.body.velocities)) == ("MANUAL", sent)


async def test_losing_robot_api_interrupts(service: Service) -> None:
    await service.play("joy")
    await asyncio.sleep(0.1)
    service.tasks[1].cancel()
    started = time.monotonic()
    while service.mode() == "ACTION":
        await asyncio.sleep(0.01)
    assert time.monotonic() - started < 0.5
    assert await service.saved_events() == [("action.finished", "disconnected", "joy")]


async def test_safety_stop_is_not_resumed_after_acknowledging(service: Service) -> None:
    await service.play("joy")
    await asyncio.sleep(0.1)
    service.body.safety = "SAFE_STOP"
    assert (await service.finished())[0]["code"] == "safety_stop"
    service.body.safety = "OK"
    sent = len(service.body.velocities)
    await asyncio.sleep(0.4)
    assert (service.mode(), len(service.body.velocities)) == ("IDLE", sent)


async def test_the_next_operation_wakes_the_robot(service: Service) -> None:
    await service.play("sleep")
    await service.finished()
    assert service.media.names[-1] == "sleepy"
    assert (await service.ask("mode.start", mode="MANUAL"))["code"] is None
    assert service.media.names[-1] == "normal"


async def test_store_requests(service: Service) -> None:
    wave = definition(500).dump()
    reply = await service.ask("store.actions.put", revision=None, definition=wave)
    assert (reply["ok"], reply["body"]) == (True, {"revision": 2, "definition": wave})
    reply = await service.ask("store.actions.put", revision=1, definition=wave | {"name": "x"})
    assert reply["code"] == "INVALID_STATE"
    reply = await service.ask(
        "store.actions.put", revision=None, definition=wave | {"duration_ms": 1}
    )
    assert (reply["code"], reply["path"]) == ("ACTION_INVALID", "duration_ms")
    reply = await service.ask("store.actions.put", revision=None, definition=wave | {"id": "nod"})
    assert reply["code"] == "BUILTIN_READONLY"
    reply = await service.ask("store.actions.list")
    assert [item["definition"]["id"] for item in reply["body"]["actions"]][-2:] == ["sleep", "wave"]
    assert (await service.ask("store.actions.delete", action_id="wave"))["ok"]
    assert (await service.ask("store.actions.delete", action_id="wave"))["code"] == "NOT_FOUND"


async def test_a_slow_save_does_not_delay_driving(service: Service, tmp_path: Path) -> None:
    service.store._thread.submit(time.sleep, 0.5)
    service.send(
        "store.actions.put", request_id="slow", revision=None, definition=definition(500).dump()
    )
    assert (await service.ask("mode.start", mode="MANUAL"))["code"] is None
    drive = {"seq": 1, "linear_mps": 0.1, "angular_rps": 0.0, "ttl_ms": 300}
    service.send("drive", **drive)
    await asyncio.sleep(0.1)
    assert [velocity[1:] for velocity in service.body.velocities] == [(0.1, 0.0)]
    assert not [message for message in service.received if message.get("request_id") == "slow"]


async def test_log_media_records_the_time(caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level("INFO")
    media = LogMedia()
    media.show_eyes("happy")
    media.play_sound("beep_ok")
    media.stop_sound()
    assert [record.__dict__["media"] for record in caplog.records] == ["happy", "beep_ok", None]
    assert all(record.__dict__["at_mono_ns"] > 0 for record in caplog.records)


# --- プロセス全体 ---


async def test_the_process_keeps_the_beat_while_saving_and_listing() -> None:
    """P3a-09 の、開発機での確認。本物の behavior を動かし、心拍の間隔を測る。"""
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        directory = Path(path)
        beats: list[float] = []

        async def on_motion(peer: IpcPeer, message: Message) -> None:
            if message["type"] == "beat":
                beats.append(time.monotonic())

        received: list[Message] = []
        client = IpcClient(directory / "control.sock", received.append)
        tasks = [
            asyncio.create_task(IpcServer(directory / "motion.sock", on_motion).run()),
            asyncio.create_task(client.run()),
        ]
        env = os.environ | {
            "PYTHONPATH": os.pathsep.join(sys.path),
            "ROBOT_BASE_CONFIG": str(CONFIG),
            "ROBOT_BASE_RUNTIME_DIR": path,
            "ROBOT_BASE_DATA_DIR": path,
        }
        process = await asyncio.create_subprocess_exec(
            sys.executable, "-m", "robot_base_behavior", env=env, stdout=asyncio.subprocess.PIPE
        )

        async def ask(kind: str, **fields: Any) -> Message:
            count = len(received)
            common = {"request_id": "r", "client_id": "c", "recv_mono_ns": 1}
            client.send({"type": kind, **common, **fields})
            async with asyncio.timeout(5):
                while True:
                    for message in received[count:]:
                        if message["type"] == "result":
                            return message
                    await asyncio.sleep(0.002)

        try:
            async with asyncio.timeout(10):
                while len(beats) < 3:
                    await asyncio.sleep(0.05)
                while not client.connected:
                    await asyncio.sleep(0.05)
            begin = len(beats)
            for i in range(20):
                assert (await ask("store.actions.put", revision=None, definition=largest(str(i))))[
                    "ok"
                ]
            for _ in range(20):
                assert len((await ask("store.actions.list"))["body"]["actions"]) == 25
            await asyncio.sleep(0.2)
            gaps = [b - a for a, b in zip(beats[begin:], beats[begin + 1 :], strict=False)]
            assert max(gaps) <= 0.2
        finally:
            process.send_signal(signal.SIGTERM)
            output, _ = await process.communicate()
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
        assert process.returncode == 0
        assert json.loads(output.splitlines()[-1])["event"] == "behavior.stopped"


async def test_the_process_does_not_start_with_a_bad_config(tmp_path: Path) -> None:
    env = os.environ | {"PYTHONPATH": os.pathsep.join(sys.path), "ROBOT_BASE_CONFIG": "/missing"}
    process = await asyncio.create_subprocess_exec(
        sys.executable, "-m", "robot_base_behavior", env=env, stdout=asyncio.subprocess.PIPE
    )
    output, _ = await process.communicate()
    assert process.returncode == 1
    assert b"behavior.cannot_start" in output
