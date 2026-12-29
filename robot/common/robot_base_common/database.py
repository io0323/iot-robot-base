"""SQLite のファイルを開き、版上げをする。1つの DB を開くのは、1つのプロセスだけにする。"""

import contextlib
import os
import sqlite3
from pathlib import Path


class DatabaseError(Exception):
    """起動を止める。版が合わない DB を使い続けない。"""


def _create_private(path: Path) -> None:
    # sqlite に作らせると、ほかの利用者も読める権限になることがある
    os.close(os.open(path, os.O_CREAT | os.O_RDWR, 0o600))
    path.chmod(0o600)


def _migrate(connection: sqlite3.Connection, path: Path, directory: Path) -> None:
    current: int = connection.execute("PRAGMA user_version").fetchone()[0]
    files = {int(file.name.split("_")[0]): file for file in directory.glob("*.sql")}
    newest = max(files)
    if current > newest:
        raise DatabaseError(f"{path.name} is newer than this program ({current} > {newest})")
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


def open_database(path: Path, migrations: Path) -> sqlite3.Connection:
    """開いて版を上げる。接続は、作ったのと別のスレッドでも使える。同時には使わない。"""
    connection: sqlite3.Connection | None = None
    try:
        _create_private(path)
        connection = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        for pragma in (
            "foreign_keys=ON",
            "journal_mode=WAL",
            "synchronous=FULL",
            "busy_timeout=3000",
        ):
            connection.execute(f"PRAGMA {pragma}")
        _migrate(connection, path, migrations)
    except (OSError, sqlite3.Error, DatabaseError) as error:
        if connection is not None:
            connection.close()
        raise DatabaseError(f"cannot open {path}: {error!r}") from error
    return connection
