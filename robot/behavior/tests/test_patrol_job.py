"""巡回の開始、実行、終わり方、記録。control.sock から頼む。"""

import asyncio
import tempfile
import time
from collections.abc import AsyncIterator
from pathlib import Path
from typing import Any

import pytest
from behavior_harness import Body, Service
from patrol_samples import route, waypoint
from robot_base_behavior.patrol import machine
from robot_base_behavior.patrol.machine import Capture, Visit
from robot_base_behavior.patrol.records import KEEP_MS, Recorder
from robot_base_behavior.patrol.route import Waypoint
from robot_base_behavior.store import RobotStore, StoreError
from robot_base_behavior.ulid import new_ulid
from robot_base_common.framing import Message
from robot_base_common.messages import State

DAY_MS = 24 * 60 * 60 * 1000
NOW_MS = 1_800_000_000_000


@pytest.fixture
async def service(monkeypatch: pytest.MonkeyPatch) -> AsyncIterator[Service]:
    # 静止と探す時間は状態機械の試験で確かめているので、ここでは短くする
    monkeypatch.setattr(machine, "STILL_NS", 100_000_000)
    monkeypatch.setattr(machine, "SEARCH_NS", 300_000_000)
    with tempfile.TemporaryDirectory(prefix="rb") as path:
        service = Service(Path(path), Body())
        await service.start()
        yield service
        await service.stop()


async def save(service: Service, value: Message) -> Message:
    return await service.ask("store.route.put", route=value)


async def begin(service: Service) -> str | None:
    """今の版で始める。"""
    revision = (await service.ask("store.route.get"))["body"]["revision"]
    reply = await service.ask("mode.start", mode="PATROL", route_revision=revision)
    code: str | None = reply["code"]
    return code


async def start(service: Service, count: int = 2) -> None:
    assert (await save(service, route(count)))["code"] is None
    await asyncio.sleep(0.1)  # 電池の値を受け取るまで
    assert await begin(service) is None


async def ended(service: Service) -> Message:
    async with asyncio.timeout(20):
        while not (found := [e for e in service.events if e["kind"] == "patrol.finished"]):
            await asyncio.sleep(0.01)
    return found[0]


async def latest(service: Service) -> Message:
    [newest, *_] = (await service.ask("store.runs.list", before=None, limit=50))["body"]["runs"]
    details: Message = (await service.ask("store.runs.get", run_id=newest["id"]))["body"]
    return details


def files(directory: Path) -> list[str]:
    return [path.name for path in directory.iterdir()]


def states(service: Service) -> list[Message]:
    return [message for message in service.received if message["type"] == "state"]


# --- 設定 ---


async def test_the_route_is_saved_with_its_revision(service: Service) -> None:
    empty: Message = {"revision": 0, "home": None, "waypoints": []}
    assert (await service.ask("store.route.get"))["body"] == empty
    assert (await save(service, route()))["body"] == {"revision": 1}
    assert (await service.ask("store.route.get"))["body"] == route() | {"revision": 1}
    # 応答だけが失われた後の送り直し
    assert (await save(service, route()))["body"] == {"revision": 1}
    changed = route(2)
    assert (await save(service, changed))["code"] == "REVISION_CONFLICT"
    assert (await save(service, changed | {"revision": 1}))["body"] == {"revision": 2}
    assert (await save(service, empty | {"revision": 2}))["body"] == {"revision": 3}
    assert (await service.ask("store.route.get"))["body"] == empty | {"revision": 3}


async def test_a_wrong_route_changes_nothing(service: Service) -> None:
    drives = {
        "schema": 1,
        "id": "go",
        "name": "進む",
        "duration_ms": 1000,
        "tracks": {
            "drive": [
                {"t": 0, "linear_mps": 0.1, "angular_rps": 0},
                {"t": 1000, "linear_mps": 0, "angular_rps": 0},
            ]
        },
    }
    assert (await service.ask("store.actions.put", definition=drives, revision=None))["ok"]
    await save(service, route(1))
    for action_id in ("go", "joy", "none"):
        points = [waypoint(1), waypoint(2, warn_action_id=action_id)]
        reply = await save(service, route() | {"revision": 1, "waypoints": points})
        assert reply["code"] == "INVALID_REQUEST"
        assert reply["path"] == "waypoints[1].warn_action_id"
    reply = await save(service, {"revision": 1})
    assert (reply["code"], reply["path"]) == ("INVALID_REQUEST", "home")
    assert (await service.ask("store.route.get"))["body"] == route(1) | {"revision": 1}


# --- 始める条件 ---


async def test_refuses_to_start_without_what_it_needs(service: Service) -> None:
    await asyncio.sleep(0.1)
    assert await begin(service) == "ROUTE_INCOMPLETE"
    await save(service, route() | {"waypoints": []})
    assert await begin(service) == "ROUTE_INCOMPLETE"
    await save(service, route() | {"revision": 1})
    service.camera.broken = True
    assert await begin(service) == "BACKEND_UNAVAILABLE"
    service.camera.broken = False
    service.body.battery_v = 6.99
    await asyncio.sleep(1.2)
    assert await begin(service) == "BATTERY_LOW"
    service.body.battery_v = None
    await asyncio.sleep(1.2)
    assert await begin(service) == "BATTERY_LOW"
    service.body.battery_v = 7.0
    service.body.safety = "SAFE_STOP"
    await asyncio.sleep(0.1)
    assert await begin(service) == "SAFETY_NOT_OK"
    assert service.body.velocities == []
    assert (await service.ask("store.runs.list", before=None, limit=1))["body"]["runs"] == []


async def test_does_not_start_when_stopped_while_preparing(
    service: Service, monkeypatch: pytest.MonkeyPatch
) -> None:
    await save(service, route())
    await asyncio.sleep(0.1)
    original = service.records.begin

    async def unsafe() -> str:
        run_id = await original()
        service.body.safety = "E_STOP"
        return run_id

    monkeypatch.setattr(service.records, "begin", unsafe)
    assert await begin(service) == "SAFETY_NOT_OK"
    assert (await service.ask("store.runs.list", before=None, limit=1))["body"]["runs"] == []


async def test_does_not_start_when_the_record_cannot_be_written(service: Service) -> None:
    await save(service, route())
    await asyncio.sleep(0.1)
    service.store.db.execute("DROP TABLE patrol_runs")
    assert await begin(service) == "BACKEND_UNAVAILABLE"
    assert service.mode() == "IDLE"


async def test_does_not_start_after_the_app_gave_up(service: Service) -> None:
    await save(service, route())
    await asyncio.sleep(0.1)
    late_ns = time.monotonic_ns() - 1_600_000_000
    reply = await service.ask("mode.start", mode="PATROL", route_revision=1, recv_mono_ns=late_ns)
    assert reply["code"] == "BACKEND_UNAVAILABLE"


async def test_only_the_route_on_the_screen_is_started(service: Service) -> None:
    await save(service, route())
    await asyncio.sleep(0.1)
    # 端末が確かめた後に、ほかの端末が保存した
    assert (await save(service, route(2) | {"revision": 1}))["body"] == {"revision": 2}
    for revision in (0, 1, 3):
        reply = await service.ask("mode.start", mode="PATROL", route_revision=revision)
        assert reply["code"] == "REVISION_CONFLICT"
    assert (await service.ask("mode.start", mode="PATROL"))["code"] == "INVALID_REQUEST"
    assert service.mode() == "IDLE"
    assert service.body.velocities == []
    assert (await service.ask("store.runs.list", before=None, limit=1))["body"]["runs"] == []
    reply = await service.ask("mode.start", mode="PATROL", route_revision=2)
    assert (reply["code"], service.mode()) == (None, "PATROL")


async def test_a_save_cannot_slip_in_while_starting(service: Service) -> None:
    """版を確かめた後に保存されると、画面と違うルートで走る。"""
    await save(service, route())
    await asyncio.sleep(0.1)
    late = [
        asyncio.create_task(service.ask("mode.start", mode="PATROL", route_revision=1)),
        *(
            asyncio.create_task(save(service, route(count) | {"revision": 1}))
            for count in (1, 2, 3)
        ),
    ]
    started, *saves = await asyncio.gather(*late)
    assert started["code"] is None
    assert {reply["code"] for reply in saves} == {"INVALID_STATE"}
    kept = (await service.ask("store.route.get"))["body"]
    assert kept == route() | {"revision": 1}
    assert service.server.state()["patrol"]["total"] == 4


async def test_leaving_a_patrol_does_not_stop_it(service: Service) -> None:
    await start(service)
    assert (await service.ask("mode.stop", keep_patrol=True))["code"] is None
    assert service.mode() == "PATROL"
    assert (await service.ask("mode.stop"))["code"] is None
    assert service.mode() == "IDLE"


# --- 実行 ---


async def test_patrols_and_records_each_waypoint(service: Service) -> None:
    await start(service)
    assert service.mode() == "PATROL"
    event = await ended(service)
    assert event["code"] == "completed"
    run = await latest(service)
    assert event["detail"] == run["id"]
    assert (run["result"], run["early_return"], run["clock_synced"]) == ("completed", False, True)
    assert run["ended_at"] >= run["started_at"]
    assert run["duration_ms"] > 0
    assert [visit["waypoint_name"] for visit in run["visits"]] == ["玄関", "キッチン"]
    for seq, visit in enumerate(run["visits"]):
        assert (visit["seq"], visit["result"], visit["reason"]) == (seq, "reached", None)
        assert (visit["temp_c"], visit["humid_pct"], visit["abnormal"]) == (24.0, 45.0, False)
        reply = await service.ask("store.photos.get", photo_id=visit["photo_id"])
        path = service.directory / "photos" / reply["body"]["file_name"]
        assert path.read_bytes()[:3] == b"\xff\xd8\xff"
        assert path.stat().st_mode & 0o777 == 0o600
    kinds = [(e["kind"], e["code"], e["detail"]) for e in service.events]
    assert kinds == [("patrol.visit", "reached", run["id"])] * 2 + [
        ("patrol.finished", "completed", run["id"])
    ]
    assert service.body.sources == {"PATROL"}
    assert not service.vision.watching_now


async def test_status_shows_the_progress(service: Service) -> None:
    # 帰りが短いと、5 Hz の状態に写らない。写るまで出発点を隠す
    service.vision.hidden = {0}
    await start(service)
    async with asyncio.timeout(10):
        while not any((s["patrol"] or {}).get("phase") == "returning" for s in states(service)):
            await asyncio.sleep(0.01)
    service.vision.hidden = set()
    await ended(service)
    shown = [state["patrol"] for state in states(service) if state["patrol"] is not None]
    for state in states(service):
        State.model_validate(state)
        assert (state["patrol"] is not None) == (state["mode"] == "PATROL")
    assert shown[0] | {"run_id": ""} == {
        "run_id": "",
        "phase": "outbound",
        "index": 1,
        "total": 2,
        "waypoint_name": "玄関",
    }
    assert (shown[-1]["phase"], shown[-1]["waypoint_name"]) == ("returning", "出発点")
    # 終わったことを受け取ったときには、もう IDLE に見える
    before_event = service.received[: service.received.index(service.events[-1])]
    assert [m for m in before_event if m["type"] == "state"][-1]["mode"] == "IDLE"


async def test_a_lost_controller_does_not_stop_the_patrol(service: Service) -> None:
    await start(service)
    service.send("controller.lost")
    assert (await ended(service))["code"] == "completed"


async def test_mode_stop_ends_it_where_it_is(service: Service) -> None:
    service.vision.hidden = {2}
    await start(service)
    while not service.events:
        await asyncio.sleep(0.01)
    assert (await service.ask("mode.stop"))["code"] is None
    assert service.mode() == "IDLE"
    assert (await ended(service))["code"] == "cancelled"
    run = await latest(service)
    assert run["result"] == "cancelled"
    assert len(run["visits"]) == 1
    count = len(service.body.velocities)
    assert service.body.velocities[-1][1:] == (0.0, 0.0)
    await asyncio.sleep(0.3)
    assert len(service.body.velocities) == count


async def test_a_safety_stop_ends_it_and_it_never_resumes(service: Service) -> None:
    service.vision.hidden = {2}
    await start(service)
    while not service.events:
        await asyncio.sleep(0.01)
    service.body.safety = "SAFE_STOP"
    assert (await ended(service))["code"] == "safety_stop"
    assert (await latest(service))["result"] == "safety_stop"
    service.body.safety = "OK"
    count = len(service.body.velocities)
    await asyncio.sleep(0.4)
    assert (service.mode(), len(service.body.velocities)) == ("IDLE", count)


async def test_an_abnormal_waypoint_plays_the_warning_in_between(service: Service) -> None:
    service.body.temp_c = 35.0
    await start(service, 1)
    assert (await ended(service))["code"] == "completed"
    [visit] = (await latest(service))["visits"]
    assert visit["abnormal"] is True
    assert "alert" in service.media.names
    assert max(pan for _, pan, _ in service.body.heads) > 25
    # 警告は巡回の一部で、アクションの終わりは知らせない
    assert all(event["kind"] != "action.finished" for event in service.events)


@pytest.mark.parametrize("how", ["stop", "safety"])
async def test_stopping_works_during_the_warning(service: Service, how: str) -> None:
    service.body.temp_c = 35.0
    await start(service)
    while "beep_alert" not in service.media.names:
        await asyncio.sleep(0.01)
    started = time.monotonic()
    if how == "stop":
        assert (await service.ask("mode.stop"))["code"] is None
    else:
        service.body.safety = "E_STOP"
    code = (await ended(service))["code"]
    assert time.monotonic() - started < 1.5
    assert code == ("cancelled" if how == "stop" else "safety_stop")
    # 測り終えた地点は残る
    [visit] = (await latest(service))["visits"]
    assert visit["abnormal"] is True
    assert service.media.names[-1] == "normal"


async def test_a_warning_that_drives_is_not_played(service: Service) -> None:
    """保存のときの確認をすり抜けても、直前に断る。異常の記録は残す。"""
    service.body.temp_c = 35.0
    assert (await save(service, route(1)))["ok"]
    service.store.db.execute("UPDATE waypoints SET warn_action_id = 'joy' WHERE position = 1")
    await asyncio.sleep(0.1)
    assert await begin(service) is None
    assert (await ended(service))["code"] == "completed"
    assert (await latest(service))["visits"][0]["abnormal"] is True
    assert service.body.sources == {"PATROL"}
    assert "melody_happy" not in service.media.names


async def test_a_waypoint_without_a_photo_keeps_the_values(service: Service) -> None:
    await save(service, route(1))
    await asyncio.sleep(0.1)
    assert await begin(service) is None
    service.camera.broken = True
    assert (await ended(service))["code"] == "completed"
    [visit] = (await latest(service))["visits"]
    assert (visit["photo_id"], visit["temp_c"]) == (None, 24.0)


async def test_an_unsaved_waypoint_is_reported(service: Service) -> None:
    await save(service, route(2))
    await asyncio.sleep(0.1)
    service.store.db.execute(
        "CREATE TRIGGER full BEFORE INSERT ON visits WHEN NEW.seq = 0"
        " BEGIN SELECT RAISE(ABORT, 'disk is full'); END"
    )
    assert await begin(service) is None
    assert (await ended(service))["code"] == "completed"
    run = await latest(service)
    assert [(e["kind"], e["code"], e["detail"]) for e in service.events] == [
        ("patrol.visit", "not_saved", run["id"]),
        ("patrol.visit", "reached", run["id"]),
        ("patrol.finished", "completed", run["id"]),
    ]
    assert [visit["seq"] for visit in run["visits"]] == [1]
    # 登録できなかった写真も残さない
    assert len(files(service.directory / "photos")) == 1


async def test_an_early_return_is_recorded(
    service: Service, monkeypatch: pytest.MonkeyPatch
) -> None:
    # 電池の1秒平均が下がるまで、2番を探し続けさせる
    monkeypatch.setattr(machine, "SEARCH_NS", 5_000_000_000)
    service.vision.hidden = {2}
    await start(service, 3)
    while not service.events:
        await asyncio.sleep(0.01)
    service.body.battery_v = 6.0
    assert (await ended(service))["code"] == "completed"
    run = await latest(service)
    assert run["early_return"] is True
    assert run["visits"][-1]["reason"] == "low_battery"


async def test_the_route_and_the_history_are_locked_while_patrolling(service: Service) -> None:
    await start(service)
    changed = route(1) | {"revision": 1}
    assert (await save(service, changed))["code"] == "INVALID_STATE"
    assert (await service.ask("store.runs.delete"))["code"] == "INVALID_STATE"
    running = await latest(service)
    assert (running["result"], running["ended_at"]) == (None, None)
    await ended(service)
    assert (await save(service, changed))["ok"]
    assert (await service.ask("store.runs.delete"))["body"] == {"deleted": 1}
    assert files(service.directory / "photos") == []
    reply = await service.ask("store.runs.get", run_id=running["id"])
    assert reply["code"] == "NOT_FOUND"
    assert (await service.ask("store.photos.get", photo_id="../robot"))["code"] == "NOT_FOUND"


async def test_broken_storage_is_reported(service: Service) -> None:
    service.store.db.execute("DROP TABLE visits")
    service.store.db.execute("DROP TABLE patrol_runs")
    reply = await service.ask("store.runs.list", before=None, limit=1)
    assert reply["code"] == "BACKEND_UNAVAILABLE"


# --- 記録 ---


class Disk:
    """記録だけを動かす。時刻と空きを外から決める。"""

    def __init__(self, directory: Path) -> None:
        self.photos = directory / "photos"
        self.now_ms = NOW_MS
        self.synced = True
        self.free = 1.0
        self.store = RobotStore(directory / "robot.db")
        self.recorder = Recorder(
            self.store,
            self.photos,
            lambda: self.synced,
            lambda _path: self.free,
            lambda: self.now_ms,
        )

    async def run(self, at_ms: int, finish: bool = True) -> str:
        self.now_ms = at_ms
        run_id = await self.recorder.begin()
        assert await self.recorder.add_visit(run_id, visit(0))
        if finish:
            await self.recorder.finish(run_id, "completed", False, 1)
        return run_id

    async def ids(self) -> list[str]:
        return [run["id"] for run in (await self.recorder.runs(None, 50))["runs"]]


def visit(seq: int, **changes: Any) -> Visit:
    point = Waypoint.model_validate(waypoint(1))
    values: dict[str, Any] = {"reason": None, "capture": Capture(b"jpeg", 24.0, None)}
    return Visit(seq, point, **values | changes)


@pytest.fixture
async def disk(tmp_path: Path) -> AsyncIterator[Disk]:
    disk = Disk(tmp_path)
    await disk.recorder.recover()
    yield disk
    disk.store.close()


async def test_an_unfinished_run_becomes_a_power_loss(disk: Disk, tmp_path: Path) -> None:
    run_id = await disk.run(NOW_MS, finish=False)
    disk.now_ms += 5000
    await disk.recorder.add_visit(run_id, visit(1, reason="low_battery", capture=None))
    (disk.photos / "orphan.jpg").write_bytes(b"x")
    (disk.photos / ".half.jpg.tmp").write_bytes(b"x")
    disk.store.close()

    again = Disk(tmp_path)
    again.now_ms = NOW_MS + DAY_MS
    await again.recorder.recover()
    run = await again.recorder.details(run_id)
    assert run is not None
    # 切れた時刻は分からないので、最後に確定した時刻を終わりとする
    assert (run["result"], run["ended_at"]) == ("power_loss", NOW_MS + 5000)
    assert (run["duration_ms"], run["early_return"]) == (None, True)
    assert len(run["visits"]) == 2
    name = await again.recorder.photo_file(run["visits"][0]["photo_id"])
    assert files(again.photos) == [name]
    await again.recorder.recover()  # もう一度起動しても変わらない
    assert await again.recorder.details(run_id) == run
    again.store.close()


async def test_a_run_that_could_not_be_closed_is_closed_by_the_next(disk: Disk) -> None:
    first = await disk.run(NOW_MS, finish=False)
    second = await disk.run(NOW_MS + 1000, finish=False)
    closed, running = await disk.recorder.details(first), await disk.recorder.details(second)
    assert closed is not None and running is not None
    assert (closed["result"], running["result"]) == ("power_loss", None)


async def test_runs_are_listed_from_the_newest_in_pages(disk: Disk) -> None:
    # 時刻が合う前の巡回があっても、作った順に並べる
    made = [await disk.run(at_ms) for at_ms in (NOW_MS, NOW_MS - DAY_MS, NOW_MS + 1)]
    first = await disk.recorder.runs(None, 2)
    assert [run["id"] for run in first["runs"]] == [made[2], made[1]]
    assert first["next"] == made[1]
    last = await disk.recorder.runs(first["next"], 2)
    assert ([run["id"] for run in last["runs"]], last["next"]) == ([made[0]], None)
    assert await disk.recorder.runs("gone", 2) == {"runs": [], "next": None}


async def test_records_older_than_thirty_days_are_deleted(disk: Disk) -> None:
    disk.synced = False
    unknown = await disk.run(NOW_MS + DAY_MS)  # 時刻が合っていない
    disk.synced = True
    old = await disk.run(NOW_MS - 1)
    kept = await disk.run(NOW_MS)
    disk.synced = False
    wrong = await disk.run(NOW_MS - 90 * DAY_MS)  # 日付は古いが、後から作られた
    disk.now_ms = NOW_MS + KEEP_MS
    await disk.recorder.clean(None)
    assert await disk.ids() == [wrong, kept, old, unknown]  # 時刻が合うまで消さない
    disk.synced = True
    await disk.recorder.clean(old)
    assert await disk.ids() == [wrong, kept, old]  # 巡回中のものは消さない
    await disk.recorder.clean(None)
    assert await disk.ids() == [wrong, kept]
    assert len(files(disk.photos)) == 2


async def test_the_oldest_records_are_deleted_when_the_disk_is_full(disk: Disk) -> None:
    made = [await disk.run(NOW_MS + index) for index in range(14)]
    disk.free = 0.10
    await disk.recorder.clean(None)
    assert len(await disk.ids()) == 14
    disk.recorder._free = lambda _path: 0.2 if len(files(disk.photos)) <= 12 else 0.09
    await disk.recorder.clean(None)
    assert await disk.ids() == made[:1:-1]


async def test_the_newest_ten_stay_even_if_the_disk_stays_full(
    disk: Disk, caplog: pytest.LogCaptureFixture
) -> None:
    """ほかのファイルが空きを使っていると、消しても増えない（OQ-29）。"""
    made = [await disk.run(NOW_MS + index) for index in range(13)]
    disk.free = 0.0
    for _ in range(2):  # 1時間ごとに繰り返しても、減っていかない
        caplog.clear()
        await disk.recorder.clean(None)
        assert await disk.ids() == made[:2:-1]
        assert len(files(disk.photos)) == 10
        assert [r.message for r in caplog.records].count("patrol.low_space") == 1
    for run_id in made[3:]:
        run = await disk.recorder.details(run_id)
        assert run is not None
        name = await disk.recorder.photo_file(run["visits"][0]["photo_id"])
        assert (disk.photos / str(name)).read_bytes() == b"jpeg"


async def test_ten_runs_or_less_are_not_deleted_for_space(
    disk: Disk, caplog: pytest.LogCaptureFixture
) -> None:
    made = [await disk.run(NOW_MS + index) for index in range(10)]
    disk.free = 0.0
    await disk.recorder.clean(None)
    assert await disk.ids() == made[::-1]
    assert "patrol.low_space" in [r.message for r in caplog.records]


async def test_the_newest_ten_do_not_outlive_thirty_days(disk: Disk) -> None:
    await disk.run(NOW_MS)
    disk.now_ms = NOW_MS + KEEP_MS + 1
    await disk.recorder.clean(None)
    assert await disk.ids() == []


async def test_a_photo_that_cannot_be_written_does_not_lose_the_values(disk: Disk) -> None:
    run_id = await disk.recorder.begin()
    disk.photos.rmdir()
    assert await disk.recorder.add_visit(run_id, visit(0))
    run = await disk.recorder.details(run_id)
    assert run is not None
    assert (run["visits"][0]["photo_id"], run["visits"][0]["temp_c"]) == (None, 24.0)


async def test_failures_of_the_storage_are_not_success(disk: Disk) -> None:
    run_id = await disk.run(NOW_MS)
    disk.store.db.execute("ALTER TABLE patrol_runs RENAME TO lost")
    assert not await disk.recorder.add_visit(run_id, visit(0))  # 同じ番号の地点
    await disk.recorder.finish(run_id, "completed", False, 1)
    await disk.recorder.clean(None)
    with pytest.raises(StoreError):
        await disk.recorder.begin()


def test_ids_sort_by_the_time_they_were_made() -> None:
    made = [new_ulid(at_ms) for at_ms in range(NOW_MS, NOW_MS + 50)]
    assert made == sorted(made)
    assert {len(item) for item in made} == {26}
