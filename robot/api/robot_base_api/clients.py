"""ペアリングした端末の保存。clients.db を開くのは robot-api だけ。"""

import asyncio
import contextlib
import hashlib
import hmac
import logging
import os
import secrets
import sqlite3
import time
from pathlib import Path

logger = logging.getLogger(__name__)

MIGRATIONS = Path(__file__).parent / "migrations"
_ULID_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


class ClientStoreError(Exception):
    pass


def new_ulid(at_ms: int) -> str:
    number = (at_ms << 80) | secrets.randbits(80)
    return "".join(_ULID_ALPHABET[(number >> shift) & 31] for shift in range(125, -1, -5))


def _digest(token: str) -> bytes:
    return hashlib.sha256(token.encode()).digest()


def _migrate(connection: sqlite3.Connection, path: Path, directory: Path) -> None:
    current: int = connection.execute("PRAGMA user_version").fetchone()[0]
    files = {int(file.name.split("_")[0]): file for file in directory.glob("*.sql")}
    newest = max(files)
    if current > newest:
        raise ClientStoreError(f"{path.name} is newer than this program ({current} > {newest})")
    if current == newest:
        return
    if current > 0:
        backup = path.with_name(path.name + ".bak")
        _create_private(backup)
        with contextlib.closing(sqlite3.connect(backup)) as copy:
            connection.backup(copy)
    for version in range(current + 1, newest + 1):
        script = files[version].read_text(encoding="utf-8")
        try:
            # user_version も同じトランザクションに入れ、途中までの版を残さない
            connection.executescript(f"BEGIN; {script}; PRAGMA user_version={version}; COMMIT;")
        except sqlite3.Error:
            if connection.in_transaction:
                connection.rollback()
            raise


def _create_private(path: Path) -> None:
    # sqlite に作らせると、ほかの利用者も読める権限になることがある
    os.close(os.open(path, os.O_CREAT | os.O_RDWR, 0o600))
    path.chmod(0o600)


class ClientStore:
    """照合は読み込んだ値で行い、書き込みだけを別のスレッドで行う。

    SD カードへの書き込みを待つ間も、緊急停止を中継できるようにするため。
    """

    def __init__(self, path: Path, migrations: Path = MIGRATIONS) -> None:
        self._write_lock = asyncio.Lock()
        try:
            _create_private(path)
            self._db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
            for pragma in (
                "foreign_keys=ON",
                "journal_mode=WAL",
                "synchronous=FULL",
                "busy_timeout=3000",
            ):
                self._db.execute(f"PRAGMA {pragma}")
            _migrate(self._db, path, migrations)
            rows = self._db.execute("SELECT id, token_sha256 FROM clients").fetchall()
        except (OSError, sqlite3.Error) as error:
            raise ClientStoreError(f"cannot open {path}: {error!r}") from error
        self._digests: dict[str, bytes] = dict(rows)

    def close(self) -> None:
        self._db.close()

    def find(self, token: str) -> str | None:
        """トークンの持ち主。時間差から値を推測されないように、途中で打ち切らない。"""
        digest = _digest(token)
        found = None
        for client_id, saved in self._digests.items():
            if hmac.compare_digest(saved, digest):
                found = client_id
        return found

    async def add(self, device_name: str) -> tuple[str, str]:
        """端末を登録し、ID とトークンを返す。トークンはここでしか手に入らない。"""
        now_ms = time.time_ns() // 1_000_000
        client_id, token = new_ulid(now_ms), secrets.token_urlsafe(32)
        digest = _digest(token)
        async with self._write_lock:
            await asyncio.to_thread(
                self._db.execute,
                "INSERT INTO clients (id, device_name, token_sha256, created_at)"
                " VALUES (?, ?, ?, ?)",
                (client_id, device_name, digest, now_ms),
            )
            self._digests[client_id] = digest
        return client_id, token

    async def remove(self, client_id: str) -> bool:
        async with self._write_lock:
            if client_id not in self._digests:
                return False
            await asyncio.to_thread(
                self._db.execute, "DELETE FROM clients WHERE id = ?", (client_id,)
            )
            del self._digests[client_id]
        return True
