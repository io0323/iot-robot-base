import asyncio
import shutil
import sqlite3
from contextlib import closing
from pathlib import Path

import pytest
from robot_base_api.auth import Authenticator, PairingWindow
from robot_base_api.clients import MIGRATIONS, ClientStore, ClientStoreError
from robot_base_api.gateway import battery_level
from robot_base_api.idempotency import IdempotencyStore
from robot_base_api.limits import RateLimiter, SequenceGate
from robot_base_api.session import Outbox
from robot_base_api.settings import SettingsError, load
from robot_base_common.messages import ErrorCode

CONFIG = str(Path(__file__).parents[2] / "deploy/robot.toml")


def test_dev_token_is_refused_outside_the_simulator() -> None:
    for hal in ({}, {"ROBOT_BASE_HAL": "rpi"}):
        with pytest.raises(SettingsError, match="DEV_TOKEN") as error:
            load({"ROBOT_BASE_CONFIG": CONFIG, "ROBOT_BASE_DEV_TOKEN": "value-1", **hal})
        assert "value-1" not in str(error.value)


def test_loads_the_example_config() -> None:
    settings = load(
        {
            "ROBOT_BASE_CONFIG": CONFIG,
            "ROBOT_BASE_HAL": "sim",
            "ROBOT_BASE_DEV_TOKEN": "value-1",
        }
    )
    assert settings.robot_id == "robot-base-01"
    assert settings.max_linear_mps == 0.3
    assert "value-1" not in repr(settings)
    assert load({"ROBOT_BASE_CONFIG": CONFIG}).dev_token is None


@pytest.mark.parametrize("limit", ["0.51", "0", "-0.1", '"0.3"', "true", "nan"])
def test_speed_limit_outside_the_range_stops_startup(limit: str, tmp_path: Path) -> None:
    path = tmp_path / "robot.toml"
    path.write_text(f'[robot]\nid = "a"\n[limits]\nforward_mps = {limit}\n')
    with pytest.raises(SettingsError):
        load({"ROBOT_BASE_CONFIG": str(path)})


async def test_authenticator(tmp_path: Path) -> None:
    clients = ClientStore(tmp_path / "clients.db")
    client_id, token = await clients.add("端末")
    auth = Authenticator(clients, "abc")
    assert auth.client_id("Bearer abc") == "dev"
    assert auth.client_id(f"bearer {token}") == client_id
    for header in (None, "", "abc", "Bearer", "Bearer ", "Bearer abcd", "Basic abc", "Bearer あ"):
        assert auth.client_id(header) is None
    without_dev = Authenticator(clients, None)
    assert without_dev.client_id("Bearer abc") is None
    assert without_dev.client_id("Bearer ") is None
    clients.close()


async def test_clients_survive_a_restart_and_only_the_digest_is_saved(tmp_path: Path) -> None:
    path = tmp_path / "clients.db"
    clients = ClientStore(path)
    kept, token = await clients.add("残す端末")
    removed, old_token = await clients.add("消す端末")
    assert len(kept) == len(removed) == 26
    assert kept[:10] <= removed[:10]  # 作った順に並ぶ
    assert await clients.remove(removed)
    assert not await clients.remove(removed)
    clients.close()
    assert path.stat().st_mode & 0o077 == 0
    saved = b"".join(file.read_bytes() for file in tmp_path.iterdir())  # noqa: ASYNC240
    assert token.encode() not in saved
    clients = ClientStore(path)
    assert clients.find(token) == kept
    assert clients.find(old_token) is None
    clients.close()
    with closing(sqlite3.connect(path)) as db:
        assert db.execute("PRAGMA journal_mode").fetchone() == ("wal",)
        assert db.execute("PRAGMA user_version").fetchone() == (1,)
        with pytest.raises(sqlite3.IntegrityError):
            db.execute("INSERT INTO clients VALUES ('x', 'n', x'00', 0)")


async def test_migrations_are_applied_in_order_with_one_backup(tmp_path: Path) -> None:
    path, scripts = tmp_path / "clients.db", tmp_path / "migrations"
    shutil.copytree(MIGRATIONS, scripts)
    first = ClientStore(path, scripts)
    client_id, token = await first.add("端末")
    first.close()
    assert not (tmp_path / "clients.db.bak").exists()

    # 途中で失敗したら、版も表も元のまま残して起動を止める
    script = scripts / "0002_note.sql"
    script.write_text("ALTER TABLE clients ADD COLUMN note TEXT; ALTER TABLE missing ADD x TEXT;")
    with pytest.raises(ClientStoreError):
        ClientStore(path, scripts)
    script.write_text("ALTER TABLE clients ADD COLUMN note TEXT;")
    second = ClientStore(path, scripts)
    assert second.find(token) == client_id
    second.close()
    with closing(sqlite3.connect(tmp_path / "clients.db.bak")) as backup:
        assert backup.execute("PRAGMA user_version").fetchone() == (1,)
        assert backup.execute("SELECT id FROM clients").fetchall() == [(client_id,)]
    with pytest.raises(ClientStoreError, match="newer"):
        ClientStore(path, MIGRATIONS)


def test_broken_database_stops_startup(tmp_path: Path) -> None:
    path = tmp_path / "clients.db"
    path.write_bytes(b"not a database, but long enough to be read as one" * 100)
    with pytest.raises(ClientStoreError):
        ClientStore(path)
    with pytest.raises(ClientStoreError):
        ClientStore(tmp_path / "missing" / "clients.db")


@pytest.mark.parametrize("mode", [0o640, 0o604, 0o620, 0o610])
def test_secret_readable_by_others_stops_startup(mode: int, tmp_path: Path) -> None:
    path = tmp_path / "pairing.secret"
    secret = "s" * 32
    path.write_text(secret + "\n")
    env = {"ROBOT_BASE_CONFIG": CONFIG, "ROBOT_BASE_PAIRING_SECRET_FILE": str(path)}
    path.chmod(mode)
    with pytest.raises(SettingsError, match="chmod 600") as error:
        load(env)
    assert secret not in str(error.value)
    path.chmod(0o600)
    settings = load(env)
    assert settings.pairing_secret == secret
    assert secret not in repr(settings)


def test_a_secret_passed_by_systemd_may_show_group_bits(tmp_path: Path) -> None:
    folder = tmp_path / "credentials"
    folder.mkdir()
    path = folder / "pairing.secret"
    path.write_text("s" * 32)
    path.chmod(0o440)
    env = {"ROBOT_BASE_CONFIG": CONFIG, "ROBOT_BASE_PAIRING_SECRET_FILE": str(path)}
    with pytest.raises(SettingsError, match="chmod 600"):
        load(env)
    with pytest.raises(SettingsError, match="chmod 600"):
        load(env | {"CREDENTIALS_DIRECTORY": str(tmp_path)})
    assert load(env | {"CREDENTIALS_DIRECTORY": str(folder)}).pairing_secret == "s" * 32
    path.chmod(0o444)
    with pytest.raises(SettingsError, match="chmod 600"):
        load(env | {"CREDENTIALS_DIRECTORY": str(folder)})


@pytest.mark.parametrize("content", [None, b"", b"\n", b"short-value", b"\xff" * 40])
def test_missing_or_bad_secret_stops_startup(content: bytes | None, tmp_path: Path) -> None:
    path = tmp_path / "pairing.secret"
    if content is not None:
        path.write_bytes(content)
        path.chmod(0o600)
    with pytest.raises(SettingsError) as error:
        load({"ROBOT_BASE_CONFIG": CONFIG, "ROBOT_BASE_PAIRING_SECRET_FILE": str(path)})
    assert "short-value" not in str(error.value) and "xff" not in str(error.value)


def test_pairing_window_boundaries() -> None:
    now = [100.0]
    window = PairingWindow("value", lambda: now[0])
    now[0] = 699.999
    assert window.open
    assert window.check("value") is None
    now[0] = 700.0
    assert not window.open
    assert window.check("value") == "PAIRING_CLOSED"
    window = PairingWindow("value", lambda: now[0])
    assert [window.check("あ") for _ in range(6)] == ["PAIRING_FAILED"] * 5 + ["PAIRING_CLOSED"]
    assert window.check("value") == "PAIRING_CLOSED"
    assert PairingWindow(None).check("") == "PAIRING_CLOSED"


def test_event_queue_drops_the_oldest() -> None:
    async def first() -> object:
        outbox = Outbox()
        for i in range(101):
            outbox.put_event({"i": i})
        outbox.put_reply({"reply": True})
        return [await outbox.get(), await outbox.get()]

    assert asyncio.run(first()) == [{"reply": True}, {"i": 1}]


def test_rate_limit_is_40_per_second() -> None:
    limiter = RateLimiter()
    assert [limiter.allow(0.01 * i) for i in range(50)].count(True) == 40
    assert not limiter.allow(0.99)
    assert limiter.allow(1.0)


def test_sequence_is_counted_per_kind() -> None:
    gate = SequenceGate()
    assert gate.accept("drive", 1)
    assert not gate.accept("drive", 1)
    assert gate.accept("head", 1)
    assert gate.accept("drive", 5)
    assert not gate.accept("drive", 4)


def test_battery_level_boundaries() -> None:
    assert [battery_level(v) for v in (7.0, 6.99, 6.8, 6.79, 0.0, None)] == [
        "normal",
        "low",
        "low",
        "critical",
        "critical",
        "unknown",
    ]


async def test_same_request_runs_once_even_while_running() -> None:
    now = [0.0]
    store = IdempotencyStore(lambda: now[0])
    calls = 0
    gate = asyncio.Event()

    async def execute() -> ErrorCode | None:
        nonlocal calls
        calls += 1
        await gate.wait()
        return "INVALID_STATE"

    first = asyncio.create_task(store.run(("a", "1"), execute))
    second = asyncio.create_task(store.run(("a", "1"), execute))
    await asyncio.sleep(0)
    first.cancel()
    gate.set()
    assert await second == "INVALID_STATE"
    assert await store.run(("a", "1"), execute) == "INVALID_STATE"
    assert calls == 1
    await store.run(("b", "1"), execute)
    assert calls == 2
    now[0] = 299.9
    await store.run(("a", "1"), execute)
    assert calls == 2
    now[0] = 300.1
    await store.run(("a", "1"), execute)
    assert calls == 3


async def test_keeps_at_most_256_results() -> None:
    store = IdempotencyStore()

    async def execute() -> ErrorCode | None:
        return None

    for i in range(300):
        await store.run(("a", str(i)), execute)
    assert len(store) == 256
