import asyncio
import json
import os
import random
import signal
import sqlite3
import subprocess
import sys
import time
from collections.abc import Iterator
from contextlib import closing
from pathlib import Path
from typing import Any

import action_samples
import pytest
from robot_base_behavior.action.definition import ActionDefinition
from robot_base_behavior.store import MIGRATIONS, RobotStore, StoreError
from robot_base_behavior.store import Refused as StoreRefused
from robot_base_common.constants import Protocol
from robot_base_common.database import DatabaseError, open_database

BUILTIN = ["nod", "shake", "joy", "warn", "sleep"]
STOP = {"t": 100, "linear_mps": 0, "angular_rps": 0}


@pytest.fixture
def store(tmp_path: Path) -> Iterator[RobotStore]:
    opened = RobotStore(tmp_path / "robot.db")
    yield opened
    opened.close()


def custom(action_id: str, name: str = "自作", **tracks: Any) -> ActionDefinition:
    data = {"schema": 1, "id": action_id, "name": name, "duration_ms": 1000, "tracks": tracks}
    return ActionDefinition.parse(data)


def largest(action_id: str) -> ActionDefinition:
    return ActionDefinition.parse(action_samples.largest(action_id))


async def put(store: RobotStore, definition: ActionDefinition) -> int:
    """今の版を読んでから保存する。"""
    revisions = {item["definition"]["id"]: item["revision"] for item in await store.actions()}
    return await store.put_action(definition, revisions.get(definition.id))


async def ids(store: RobotStore) -> list[str]:
    return [item["definition"]["id"] for item in await store.actions()]


async def refused(work: Any) -> str:
    with pytest.raises(StoreRefused) as error:
        await work
    return error.value.code


async def test_builtin_actions_pass_the_validation(store: RobotStore) -> None:
    actions = await store.actions()
    assert await ids(store) == BUILTIN
    assert {item["revision"] for item in actions} == {1}
    parsed = {
        item["definition"]["id"]: ActionDefinition.parse(item["definition"]) for item in actions
    }
    assert {name: item.duration_ms for name, item in parsed.items()} == {
        "nod": 1200,
        "shake": 1600,
        "joy": 3000,
        "warn": 4000,
        "sleep": 3000,
    }
    assert not parsed["warn"].drives
    for action_id in BUILTIN:
        assert await refused(put(store, custom(action_id))) == "BUILTIN_READONLY"
        assert await refused(store.delete_action(action_id)) == "BUILTIN_READONLY"
    assert await store.actions() == actions


async def test_custom_actions_are_kept_in_order(tmp_path: Path) -> None:
    store = RobotStore(tmp_path / "robot.db")
    await put(store, custom("b"))
    await put(store, custom("a"))
    await put(store, custom("b", "新しい名前"))
    store.close()
    store = RobotStore(tmp_path / "robot.db")
    assert await ids(store) == [*BUILTIN, "b", "a"]
    saved = await store.action("b")
    assert saved == custom("b", "新しい名前").dump()
    await store.delete_action("b")
    assert await store.action("b") is None
    assert await refused(store.delete_action("b")) == "NOT_FOUND"
    store.close()
    assert (tmp_path / "robot.db").stat().st_mode & 0o777 == 0o600


async def test_at_most_20_of_the_largest_actions_fit_in_one_message(store: RobotStore) -> None:
    for i in range(20):
        await put(store, largest(f"action-{i:02}"))
    assert await refused(put(store, custom("one-more"))) == "ACTION_LIMIT"
    await put(store, largest("action-19"))  # 上書きはできる
    actions = await store.actions()
    assert len(actions) == 25
    size = len(json.dumps(actions, ensure_ascii=False, separators=(",", ":")).encode())
    assert 800_000 < size < Protocol.IPC_MAX_MESSAGE_BYTES
    await store.delete_action("action-00")
    await put(store, custom("one-more"))


async def test_the_list_never_becomes_too_large(store: RobotStore) -> None:
    # 検証に合格する定義では届かない大きさなので、検証を通さずに作る
    long_id = "x" * 60_000
    saved = 0
    while True:
        too_long = custom("x").model_copy(update={"id": f"{long_id}{saved}"})
        try:
            await put(store, too_long)
        except StoreRefused as error:
            assert error.code == "ACTIONS_TOO_LARGE"
            break
        saved += 1
    assert saved == 17
    await put(store, custom("small"))
    # 上書きで大きくする場合も断る
    assert await refused(put(store, largest("small"))) == "ACTIONS_TOO_LARGE"
    text = json.dumps(await store.actions(), ensure_ascii=False, separators=(",", ":"))
    assert len(text.encode()) < Protocol.IPC_MAX_MESSAGE_BYTES


async def test_actions_used_as_a_warning_are_protected(store: RobotStore) -> None:
    await put(store, custom("wave"))
    await put(store, custom("other"))
    store.db.execute(
        "INSERT INTO waypoints (id, name, marker_id, position, warn_action_id)"
        " VALUES ('w', '玄関', 1, 1, 'wave')"
    )
    assert await refused(store.delete_action("wave")) == "ACTION_IN_USE"
    assert await refused(put(store, custom("wave", drive=[STOP]))) == "ACTION_IN_USE"
    await put(store, custom("wave", "走らない"))
    await put(store, custom("other", drive=[STOP]))
    assert await store.action("wave") == custom("wave", "走らない").dump()


async def test_a_stale_revision_is_refused(store: RobotStore) -> None:
    first = await store.put_action(custom("wave", "最初"), None)
    second = await store.put_action(custom("wave", "先に保存"), first)
    assert second > first
    assert await refused(store.put_action(custom("wave", "後から"), first)) == "REVISION_CONFLICT"
    assert (
        await refused(store.put_action(custom("wave", "新しいもの"), None)) == "REVISION_CONFLICT"
    )
    assert await store.action("wave") == custom("wave", "先に保存").dump()
    # 応答だけが失われて送り直した場合は、版が変わらず成功する
    assert await store.put_action(custom("wave", "先に保存"), first) == second
    # 消して作り直したものは、前の版では書き換えられない
    await store.delete_action("wave")
    assert await refused(store.put_action(custom("wave", "後から"), second)) == "REVISION_CONFLICT"
    again = await store.put_action(custom("wave", "作り直し"), None)
    assert again > second
    assert await refused(store.put_action(custom("wave", "後から"), second)) == "REVISION_CONFLICT"


async def test_custom_actions_survive_the_upgrade(tmp_path: Path) -> None:
    path, old = tmp_path / "robot.db", tmp_path / "old"
    old.mkdir()
    for file in sorted(MIGRATIONS.glob("000[12]_*.sql")):
        (old / file.name).write_text(file.read_text())
    saved = json.dumps(largest("wave").dump(), ensure_ascii=False, separators=(",", ":"))
    with closing(open_database(path, old)) as before:
        before.execute(
            "INSERT INTO actions (id, name, definition, updated_at) VALUES ('wave', '自作', ?, 7)",
            (saved,),
        )
        before.execute(
            "INSERT INTO waypoints (id, name, marker_id, position, warn_action_id)"
            " VALUES ('w', '玄関', 1, 1, 'wave')"
        )
    store = RobotStore(path)
    assert await ids(store) == [*BUILTIN, "wave"]
    assert (await store.actions())[-1] == {"revision": 1, "definition": largest("wave").dump()}
    assert await refused(store.delete_action("wave")) == "ACTION_IN_USE"
    assert await store.put_action(custom("wave", "変更"), 1) == 2
    store.close()
    # 前の版は、写しとして残る
    with closing(sqlite3.connect(tmp_path / "robot.db.bak")) as copy:
        assert copy.execute("SELECT definition FROM actions WHERE id = 'wave'").fetchone() == (
            saved,
        )


async def test_events_and_failures(store: RobotStore) -> None:
    await store.add_event(5, "action.finished", "completed", "nod")
    rows = store.db.execute("SELECT at, kind, code, detail FROM events").fetchall()
    assert rows == [(5, "action.finished", "completed", "nod")]
    store.db.execute("DROP TABLE actions")
    for work in (store.actions(), store.action("nod"), store.put_action(custom("a"), None)):
        with pytest.raises(StoreError):
            await work
    assert not store.db.in_transaction


def test_other_schema_rules(store: RobotStore) -> None:
    """35章で確かめた制約が、版上げの SQL にも残っている。"""
    for sql in (
        "INSERT INTO waypoints (id, name, marker_id, is_home, position) VALUES ('a','a',1,1,1)",
        "INSERT INTO waypoints (id, name, marker_id, position, warn_action_id)"
        " VALUES ('a','a',1,1,'none')",
        "INSERT INTO actions VALUES ('a', 'a', 'not json', 0, 0, 1)",
        "INSERT INTO actions VALUES ('a', 'a', '{}', 0, 0, 0)",
    ):
        with pytest.raises(sqlite3.IntegrityError):
            store.db.execute(sql)


def test_broken_database_stops_startup(tmp_path: Path) -> None:
    path = tmp_path / "robot.db"
    path.write_bytes(b"not a database, but long enough to be read as one" * 100)
    with pytest.raises(DatabaseError):
        RobotStore(path)


WRITER = """
import asyncio, sys
from pathlib import Path
from action_samples import largest
from robot_base_behavior.action.definition import ActionDefinition
from robot_base_behavior.store import RobotStore

async def main():
    store = RobotStore(Path(sys.argv[1]))
    print("ready", flush=True)
    i = 0
    saved = {item["definition"]["id"]: item["revision"] for item in await store.actions()}
    revision = saved.get("wave")
    while True:
        definition = ActionDefinition.parse(largest("wave") | {"name": str(i)})
        revision = await store.put_action(definition, revision)
        print(i, flush=True)
        i += 1

asyncio.run(main())
"""


async def test_killed_while_saving(tmp_path: Path) -> None:
    """P3a-10。保存は「済み」か「していない」のどちらかになる。"""
    path = tmp_path / "robot.db"
    chooser = random.Random(1)  # noqa: S311
    env = os.environ | {"PYTHONPATH": os.pathsep.join(sys.path)}
    for _ in range(8):
        process = subprocess.Popen(  # noqa: S603, ASYNC220
            [sys.executable, "-c", WRITER, str(path)], stdout=subprocess.PIPE, text=True, env=env
        )
        assert process.stdout is not None
        assert process.stdout.readline() == "ready\n"
        process.stdout.readline()
        await asyncio.sleep(chooser.uniform(0, 0.05))
        process.send_signal(signal.SIGKILL)
        lines = process.stdout.read().split()
        process.wait()
        process.stdout.close()
        store = RobotStore(path)
        assert store.db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
        saved = await store.action("wave")
        store.close()
        assert saved is not None
        finished = int(lines[-1]) if lines else 0
        # 書き終えて、知らせる前に止められた1件までは、どちらでもよい
        assert int(saved["name"]) in (finished, finished + 1)
        assert saved == largest("wave").dump() | {"name": saved["name"]}


async def test_slow_disk_does_not_stop_the_loop(tmp_path: Path) -> None:
    store = RobotStore(tmp_path / "robot.db")
    with closing(sqlite3.connect(tmp_path / "robot.db", isolation_level=None)) as other:
        other.execute("BEGIN IMMEDIATE")  # 書き込みを待たせる
        task = asyncio.create_task(store.put_action(custom("wave"), None))
        longest = 0.0
        for _ in range(20):
            started = time.monotonic()
            await asyncio.sleep(0.01)
            longest = max(longest, time.monotonic() - started)
        assert not task.done()
        assert longest < 0.1
        other.execute("COMMIT")
    await task
    assert await store.action("wave") is not None
    store.close()
