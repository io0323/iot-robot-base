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
# 一覧の1件ごとに、定義の外側に付く項目と区切りの大きさ
ITEM_BYTES = 64


class StoreError(Exception):
    """読み書きできなかった。保存できたとみなさない。"""


class Refused(Exception):
    def __init__(self, code: ErrorCode, message: str, path: str | None = None) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.path = path


class RobotStore:
    def __init__(self, path: Path, migrations: Path = MIGRATIONS) -> None:
        self.db = open_database(path, migrations)
        self._thread = ThreadPoolExecutor(1, thread_name_prefix="store")

    def close(self) -> None:
        self._thread.shutdown()
        self.db.close()

    async def actions(self) -> list[Message]:
        """標準の5種、自作を追加した順。定義と、その版。"""
        return await self.run(self._read_all)

    async def action(self, action_id: str) -> Message | None:
        return await self.run(lambda: self._read_one(action_id))

    async def put_action(self, definition: ActionDefinition, revision: int | None) -> int:
        """revision は、書き換える元の版。新しいものでは None。保存した版を返す。"""
        return await self.run(lambda: self._put(definition, revision))

    async def delete_action(self, action_id: str) -> None:
        await self.run(lambda: self._delete(action_id))

    async def add_event(
        self, at_ms: int, kind: EventKind, code: str | None, detail: str | None
    ) -> None:
        await self.run(
            lambda: self.db.execute(
                "INSERT INTO events (at, kind, code, detail) VALUES (?, ?, ?, ?)",
                (at_ms, kind, code, detail),
            )
        )

    async def run[T](self, work: Callable[[], T]) -> T:
        """専用のスレッドで動かす。db に触れるのは、この中だけにする。"""
        try:
            return await asyncio.get_running_loop().run_in_executor(self._thread, work)
        except (sqlite3.Error, OSError, ValueError) as error:
            raise StoreError(repr(error)) from error

    @contextlib.contextmanager
    def transaction(self) -> Iterator[None]:
        self.db.execute("BEGIN IMMEDIATE")
        try:
            yield
            self.db.execute("COMMIT")
        except BaseException:
            if self.db.in_transaction:
                self.db.execute("ROLLBACK")
            raise

    def _read_all(self) -> list[Message]:
        rows = self.db.execute(
            "SELECT revision, definition FROM actions ORDER BY builtin DESC, rowid"
        )
        return [{"revision": revision, "definition": json.loads(text)} for revision, text in rows]

    def _read_one(self, action_id: str) -> Message | None:
        row = self.db.execute(
            "SELECT definition FROM actions WHERE id = ?", (action_id,)
        ).fetchone()
        definition: Message | None = None if row is None else json.loads(row[0])
        return definition

    def _is_used(self, action_id: str) -> bool:
        query = "SELECT 1 FROM waypoints WHERE warn_action_id = ? LIMIT 1"
        return self.db.execute(query, (action_id,)).fetchone() is not None

    def _put(self, definition: ActionDefinition, revision: int | None) -> int:
        text = json.dumps(definition.dump(), ensure_ascii=False, separators=(",", ":"))
        with self.transaction():
            row = self.db.execute(
                "SELECT builtin, revision, definition FROM actions WHERE id = ?", (definition.id,)
            ).fetchone()
            builtin, current, saved = row or (0, None, None)
            if builtin:
                raise Refused("BUILTIN_READONLY", f"{definition.id} is a built-in action")
            if current is not None and saved == text:
                # 応答だけが失われた後の送り直しを、ほかの端末の変更と取り違えない
                return int(current)
            if current != revision:
                raise Refused(
                    "REVISION_CONFLICT", f"the saved revision is {current}, not {revision}"
                )
            if definition.drives and self._is_used(definition.id):
                raise Refused("ACTION_IN_USE", "an action used as a warning must not drive")
            count, size = self.db.execute(
                "SELECT count(*) FILTER (WHERE builtin = 0),"
                " sum(length(CAST(definition AS BLOB)) + ?) FILTER (WHERE id <> ?) FROM actions",
                (ITEM_BYTES, definition.id),
            ).fetchone()
            if current is None and count >= Action.CUSTOM_MAX_COUNT:
                raise Refused("ACTION_LIMIT", f"already {count} custom actions")
            # 1件でも超えると、一覧がどの端末からも取れなくなる
            if (
                size + len(text.encode()) + ITEM_BYTES
                > Protocol.IPC_MAX_MESSAGE_BYTES - ENVELOPE_BYTES
            ):
                raise Refused("ACTIONS_TOO_LARGE", "the list of actions would be too large")
            # 番号は全体で1つ。消して作り直したものが、前と同じ版に見えないようにする
            (updated,) = self.db.execute(
                "UPDATE meta SET value = value + 1 WHERE key = 'actions_revision'"
                " RETURNING CAST(value AS INTEGER)"
            ).fetchone()
            self.db.execute(
                "INSERT INTO actions (id, name, definition, builtin, updated_at, revision)"
                " VALUES (?, ?, ?, 0, ?, ?) ON CONFLICT (id) DO UPDATE SET"
                " name = excluded.name, definition = excluded.definition,"
                " updated_at = excluded.updated_at, revision = excluded.revision",
                (definition.id, definition.name, text, time.time_ns() // 1_000_000, updated),
            )
        return int(updated)

    def _delete(self, action_id: str) -> None:
        with self.transaction():
            row = self.db.execute(
                "SELECT builtin FROM actions WHERE id = ?", (action_id,)
            ).fetchone()
            if row is None:
                raise Refused("NOT_FOUND", "no such action")
            if row[0]:
                raise Refused("BUILTIN_READONLY", f"{action_id} is a built-in action")
            if self._is_used(action_id):
                raise Refused("ACTION_IN_USE", "the action is used as a warning")
            self.db.execute("DELETE FROM actions WHERE id = ?", (action_id,))
