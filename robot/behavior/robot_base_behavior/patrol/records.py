"""巡回の記録と写真。地点ごとに確定し、いつ電源が切れても、確定した分が残るようにする。"""

import logging
import os
import shutil
import sqlite3
import time
from collections.abc import Callable
from pathlib import Path

from robot_base_common.constants import Patrol
from robot_base_common.framing import Message
from robot_base_common.messages import RunResult

from ..store import RobotStore, StoreError
from ..ulid import new_ulid
from .machine import Visit

logger = logging.getLogger(__name__)

KEEP_MS = 30 * 24 * 60 * 60 * 1000
MIN_FREE = 0.10
# ほかのファイルが空きを使っていると、消しても増えない。新しい記録まで失わないようにする
KEEP_RUNS = 10
RUN_COLUMNS = (
    "id",
    "started_at",
    "ended_at",
    "duration_ms",
    "result",
    "early_return",
    "clock_synced",
)
VISIT_COLUMNS = (
    "id",
    "seq",
    "waypoint_name",
    "marker_id",
    "result",
    "reason",
    "temp_c",
    "humid_pct",
    "abnormal",
    "photo_id",
    "visited_at",
)


def free_share(path: Path) -> float:
    usage = shutil.disk_usage(path)
    return usage.free / usage.total


def wall_ms() -> int:
    return time.time_ns() // 1_000_000


class Recorder:
    def __init__(
        self,
        store: RobotStore,
        photos: Path,
        is_clock_synced: Callable[[], bool],
        free: Callable[[Path], float] = free_share,
        now_ms: Callable[[], int] = wall_ms,
    ) -> None:
        self._store = store
        self._photos = photos
        self._is_clock_synced = is_clock_synced
        self._free = free
        self._now_ms = now_ms

    # --- 書く ---

    async def recover(self) -> None:
        """起動時に1回。前の巡回の終わりを決め、登録のない写真を消す。"""
        await self._store.run(self._recover)

    async def begin(self) -> str:
        """始まりを確定して、巡回の id を返す。できなければ StoreError。"""
        return await self._store.run(self._begin)

    async def add_visit(self, run_id: str, visit: Visit) -> bool:
        """確定できたら True。できなければ、保存できたとみなさない。"""
        try:
            await self._store.run(lambda: self._add_visit(run_id, visit))
        except StoreError as error:
            logger.error("patrol.visit_not_saved", extra={"seq": visit.seq, "detail": str(error)})
            return False
        return True

    async def finish(
        self, run_id: str, result: RunResult, early_return: bool, duration_ms: int
    ) -> None:
        def write() -> None:
            self._store.db.execute(
                "UPDATE patrol_runs SET ended_at = ?, duration_ms = ?, result = ?,"
                " early_return = ? WHERE id = ?",
                (self._now_ms(), duration_ms, result, early_return, run_id),
            )

        try:
            await self._store.run(write)
        except StoreError as error:
            # 終わりのないまま残る。次の巡回か起動のときに、電源断として閉じる
            logger.error("patrol.finish_not_saved", extra={"run_id": run_id, "detail": str(error)})

    async def clean(self, active: str | None) -> None:
        """古い記録を消す。active は、消してはいけない巡回。"""
        try:
            await self._store.run(lambda: self._clean(active))
        except StoreError as error:
            logger.error("patrol.not_cleaned", extra={"detail": str(error)})

    async def discard(self, run_id: str) -> None:
        """始められなかった巡回を、なかったことにする。"""
        await self._store.run(lambda: self._delete("id = ?", (run_id,)))

    async def delete_all(self) -> int:
        """消した巡回の件数。巡回中は呼ばない。"""
        return await self._store.run(lambda: self._delete("1 = 1", ()))

    # --- 読む ---

    async def runs(self, before: str | None, limit: int) -> Message:
        return await self._store.run(lambda: self._runs(before, limit))

    async def details(self, run_id: str) -> Message | None:
        return await self._store.run(lambda: self._details(run_id))

    async def photo_file(self, photo_id: str) -> str | None:
        def read() -> str | None:
            query = "SELECT file_name FROM photos WHERE id = ?"
            row = self._store.db.execute(query, (photo_id,)).fetchone()
            return None if row is None else str(row[0])

        return await self._store.run(read)

    # --- 専用のスレッドの中 ---

    def _close_unfinished(self) -> None:
        # 切れた時刻は分からない。最後に確定した時刻を終わりとし、かかった時間は空のままにする
        closed = self._store.db.execute(
            "UPDATE patrol_runs SET result = 'power_loss', ended_at = max(started_at,"
            " coalesce((SELECT max(visited_at) FROM visits WHERE run_id = patrol_runs.id), 0)),"
            " early_return = EXISTS (SELECT 1 FROM visits WHERE run_id = patrol_runs.id"
            " AND reason = 'low_battery') WHERE ended_at IS NULL"
        ).rowcount
        if closed:
            logger.warning("patrol.power_loss", extra={"count": closed})

    def _recover(self) -> None:
        self._photos.mkdir(mode=0o700, exist_ok=True)
        self._close_unfinished()
        known = {name for (name,) in self._store.db.execute("SELECT file_name FROM photos")}
        for path in self._photos.iterdir():
            if path.name not in known:
                logger.info("patrol.orphan_deleted")
                path.unlink()

    def _begin(self) -> str:
        started_ms = self._now_ms()
        run_id = new_ulid(started_ms)
        with self._store.transaction():
            self._close_unfinished()
            self._store.db.execute(
                "INSERT INTO patrol_runs (id, started_at, clock_synced) VALUES (?, ?, ?)",
                (run_id, started_ms, self._is_clock_synced()),
            )
        return run_id

    def _add_visit(self, run_id: str, visit: Visit) -> None:
        now_ms = self._now_ms()
        capture = visit.capture
        photo: tuple[str, str, int, int] | None = None
        if capture is not None and capture.jpeg is not None:
            photo_id = new_ulid(now_ms)
            name = f"{photo_id}.jpg"
            try:
                _write_durably(self._photos, name, capture.jpeg)
                photo = (photo_id, name, len(capture.jpeg), now_ms)
            except OSError as error:
                # 写真を書けなくても、測った値は残す
                logger.error("patrol.photo_not_saved", extra={"detail": repr(error)})
        try:
            with self._store.transaction():
                if photo is not None:
                    self._store.db.execute(
                        "INSERT INTO photos (id, file_name, bytes, taken_at) VALUES (?, ?, ?, ?)",
                        photo,
                    )
                self._store.db.execute(
                    "INSERT INTO visits (id, run_id, seq, waypoint_name, marker_id, result, reason,"
                    " temp_c, humid_pct, abnormal, photo_id, visited_at)"
                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    (
                        new_ulid(now_ms),
                        run_id,
                        visit.seq,
                        visit.waypoint.name,
                        visit.waypoint.marker_id,
                        "reached" if visit.reason is None else "unreached",
                        visit.reason,
                        capture.temp_c if capture else None,
                        capture.humid_pct if capture else None,
                        visit.abnormal,
                        photo[0] if photo else None,
                        now_ms,
                    ),
                )
        except sqlite3.Error:
            if photo is not None:
                (self._photos / photo[1]).unlink(missing_ok=True)
            raise

    def _clean(self, active: str | None) -> None:
        if self._is_clock_synced():
            oldest_ms = self._now_ms() - KEEP_MS
            # 時刻が合っていなかった巡回の日付は信じない。後から作られた記録が古ければ、それも古い
            self._delete(
                "rowid <= (SELECT max(rowid) FROM patrol_runs"
                " WHERE clock_synced = 1 AND started_at < ?) AND id IS NOT ?",
                (oldest_ms, active),
            )
            self._store.db.execute("DELETE FROM events WHERE at < ?", (oldest_ms,))
        while self._free(self._photos) < MIN_FREE:
            deleted = self._delete(
                "rowid = (SELECT min(rowid) FROM patrol_runs WHERE id IS NOT ? AND rowid NOT IN"
                " (SELECT rowid FROM patrol_runs ORDER BY rowid DESC LIMIT ?))",
                (active, KEEP_RUNS),
            )
            if not deleted:
                logger.warning("patrol.low_space", extra={"kept_runs": KEEP_RUNS})
                break
            logger.warning("patrol.deleted_for_space")

    def _delete(self, condition: str, values: tuple[object, ...]) -> int:
        """条件に合う巡回を、地点と写真ごと消す。"""
        db = self._store.db
        with self._store.transaction():
            query = f"SELECT id FROM patrol_runs WHERE {condition}"  # noqa: S608  条件は固定の文
            runs = [row[0] for row in db.execute(query, values)]
            files = []
            for run_id in runs:
                photos = db.execute(
                    "SELECT id, file_name FROM photos WHERE id IN"
                    " (SELECT photo_id FROM visits WHERE run_id = ?)",
                    (run_id,),
                ).fetchall()
                db.execute("DELETE FROM patrol_runs WHERE id = ?", (run_id,))
                for photo_id, name in photos:
                    db.execute("DELETE FROM photos WHERE id = ?", (photo_id,))
                    files.append(name)
        # DB から消した後に消す。途中で切れても、残ったファイルは次の起動で消える
        for name in files:
            (self._photos / name).unlink(missing_ok=True)
        return len(runs)

    def _runs(self, before: str | None, limit: int) -> Message:
        """新しい順。時刻の合っていない巡回があるので、日付ではなく作った順で並べる。"""
        db = self._store.db
        limit = min(limit, Patrol.RUNS_PAGE_MAX)
        # before の巡回が消えていたら、それより古いものも消えている
        rows = db.execute(
            f"SELECT {', '.join(RUN_COLUMNS)} FROM patrol_runs"  # noqa: S608
            " WHERE ? IS NULL OR rowid < (SELECT rowid FROM patrol_runs WHERE id = ?)"
            " ORDER BY rowid DESC LIMIT ?",
            (before, before, limit + 1),
        ).fetchall()
        runs = [_run(row) for row in rows[:limit]]
        return {"runs": runs, "next": runs[-1]["id"] if len(rows) > limit else None}

    def _details(self, run_id: str) -> Message | None:
        db = self._store.db
        row = db.execute(
            f"SELECT {', '.join(RUN_COLUMNS)} FROM patrol_runs WHERE id = ?",  # noqa: S608
            (run_id,),
        ).fetchone()
        if row is None:
            return None
        visits = db.execute(
            f"SELECT {', '.join(VISIT_COLUMNS)} FROM visits WHERE run_id = ? ORDER BY seq",  # noqa: S608
            (run_id,),
        )
        return _run(row) | {
            "visits": [_flags(dict(zip(VISIT_COLUMNS, v, strict=True)), "abnormal") for v in visits]
        }


def _run(row: tuple[object, ...]) -> Message:
    return _flags(dict(zip(RUN_COLUMNS, row, strict=True)), "early_return", "clock_synced")


def _flags(message: Message, *names: str) -> Message:
    return message | {name: bool(message[name]) for name in names}


def _write_durably(folder: Path, name: str, data: bytes) -> None:
    """途中までのファイルが、登録した名前で残らないようにする。"""
    temporary = folder / f".{name}.tmp"
    try:
        with open(temporary, "wb", opener=_private) as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        temporary.replace(folder / name)
    except OSError:
        temporary.unlink(missing_ok=True)
        raise
    # 名前の変更も、ディスクに書けたことを確かめる
    descriptor = os.open(folder, os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def _private(path: str, flags: int) -> int:
    return os.open(path, flags, 0o600)
