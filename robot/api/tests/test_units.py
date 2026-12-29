import asyncio
from pathlib import Path

import pytest
from robot_base_api.auth import Authenticator
from robot_base_api.gateway import battery_level
from robot_base_api.idempotency import IdempotencyStore
from robot_base_api.limits import RateLimiter, SequenceGate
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


def test_authenticator() -> None:
    auth = Authenticator("abc")
    assert auth.client_id("Bearer abc") == "dev"
    for header in (None, "", "abc", "Bearer", "Bearer ", "Bearer abcd", "Basic abc", "Bearer あ"):
        assert auth.client_id(header) is None
    assert Authenticator(None).client_id("Bearer ") is None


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
