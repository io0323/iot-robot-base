"""アクションと出来事の保存。robot.db を開くのは behavior だけ。

読み書きは専用の1本のスレッドで順に行い、SD カードを待つ間も心拍と指令を続ける。
"""

import asyncio
import contextlib
import json
import logging
import sqlite3
import time
from collections.abc import Callable, Iterator
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from robot_base_common.constants import Action, Protocol
from robot_base_common.database import open_database
from robot_base_common.framing import Message
from robot_base_common.messages import ErrorCode, EventKind

from .action.definition import ActionDefinition

logger = logging.getLogger(__name__)

MIGRATIONS = Path(__file__).parent / "migrations"
# 一覧の応答のうち、定義のほかの部分（要求の ID など）のために空けておく大きさ
ENVELOPE_BYTES = 4096


class StoreError(Exception):
    """読み書きできなかった。保存できたとみなさない。"""


class Refused(Exception):
    def __init__(self, code: ErrorCode, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


class RobotStore:
    def __init__(self, path: Path, migrations: Path = MIGRATIONS) -> None:
        self._db = open_database(path, migrations)
        self._thread = ThreadPoolExecutor(1, thread_name_prefix="store")

    def close(self) -> None:
        self._thread.shutdown()
        self._db.close()

    async def actions(self) -> list[Message]:
        """標準の5種、自作を追加した順。"""
        return await self._run(self._read_all)

    async def action(self, action_id: str) -> Message | None:
        return await self._run(lambda: self._read_one(action_id))

    async def put_action(self, definition: ActionDefinition) -> None:
        await self._run(lambda: self._put(definition))

    async def delete_action(self, action_id: str) -> None:
        await self._run(lambda: self._delete(action_id))

    async def add_event(
        self, at_ms: int, kind: EventKind, code: str | None, detail: str | None
    ) -> None:
        await self._run(
            lambda: self._db.execute(
                "INSERT INTO events (at, kind, code, detail) VALUES (?, ?, ?, ?)",
                (at_ms, kind, code, detail),
            )
        )

    async def _run[T](self, work: Callable[[], T]) -> T:
        try:
            return await asyncio.get_running_loop().run_in_executor(self._thread, work)
        except (sqlite3.Error, ValueError) as error:
            raise StoreError(repr(error)) from error

    @contextlib.contextmanager
    def _transaction(self) -> Iterator[None]:
        self._db.execute("BEGIN IMMEDIATE")
        try:
            yield
            self._db.execute("COMMIT")
        except BaseException:
            if self._db.in_transaction:
                self._db.execute("ROLLBACK")
            raise

    def _read_all(self) -> list[Message]:
        rows = self._db.execute("SELECT definition FROM actions ORDER BY builtin DESC, rowid")
        return [json.loads(text) for (text,) in rows]

    def _read_one(self, action_id: str) -> Message | None:
        row = self._db.execute(
            "SELECT definition FROM actions WHERE id = ?", (action_id,)
        ).fetchone()
        definition: Message | None = None if row is None else json.loads(row[0])
        return definition

    def _builtin(self, action_id: str) -> bool | None:
        """標準のアクションか。なければ None。"""
        row = self._db.execute("SELECT builtin FROM actions WHERE id = ?", (action_id,)).fetchone()
        return None if row is None else bool(row[0])

    def _is_used(self, action_id: str) -> bool:
        query = "SELECT 1 FROM waypoints WHERE warn_action_id = ? LIMIT 1"
        return self._db.execute(query, (action_id,)).fetchone() is not None

    def _put(self, definition: ActionDefinition) -> None:
        text = json.dumps(definition.dump(), ensure_ascii=False, separators=(",", ":"))
        with self._transaction():
            builtin = self._builtin(definition.id)
            if builtin:
                raise Refused("BUILTIN_READONLY", f"{definition.id} is a built-in action")
            if definition.drives and self._is_used(definition.id):
                raise Refused("INVALID_STATE", "an action used as a warning must not drive")
            count, size = self._db.execute(
                "SELECT count(*) FILTER (WHERE builtin = 0),"
                " sum(length(CAST(definition AS BLOB)) + 1) FILTER (WHERE id <> ?) FROM actions",
                (definition.id,),
            ).fetchone()
            if builtin is None and count >= Action.CUSTOM_MAX_COUNT:
                raise Refused("INVALID_STATE", f"already {count} custom actions")
            # 1件でも超えると、一覧がどの端末からも取れなくなる
            if size + len(text.encode()) > Protocol.IPC_MAX_MESSAGE_BYTES - ENVELOPE_BYTES:
                raise Refused("INVALID_STATE", "the list of actions would be too large")
            self._db.execute(
                "INSERT INTO actions (id, name, definition, builtin, updated_at)"
                " VALUES (?, ?, ?, 0, ?) ON CONFLICT (id) DO UPDATE SET"
                " name = excluded.name, definition = excluded.definition,"
                " updated_at = excluded.updated_at",
                (definition.id, definition.name, text, time.time_ns() // 1_000_000),
            )

    def _delete(self, action_id: str) -> None:
        with self._transaction():
            builtin = self._builtin(action_id)
            if builtin is None:
                raise Refused("NOT_FOUND", "no such action")
            if builtin:
                raise Refused("BUILTIN_READONLY", f"{action_id} is a built-in action")
            if self._is_used(action_id):
                raise Refused("INVALID_STATE", "the action is used as a warning")
            self._db.execute("DELETE FROM actions WHERE id = ?", (action_id,))
