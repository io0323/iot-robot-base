import asyncio
import json
import time

import httpx
import pytest
from harness import Robot, drain, of_type, receive, send
from robot_base_common.constants import Protocol
from websockets.exceptions import ConnectionClosed


async def close_code(robot: Robot, **options: str | None) -> int | None:
    async with robot.connect(**options) as connection:  # type: ignore[arg-type]
        with pytest.raises(ConnectionClosed):
            await asyncio.wait_for(connection.recv(), 2)
        return connection.close_code


async def test_info_and_later_apis(robot: Robot) -> None:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        assert (await client.get("/v1/info")).json() == {
            "robot_id": "robot-base-01",
            "name": "ミマワリ",
            "version": "0.1.0",
            "protocol": 1,
            "pairing_open": False,
        }
        assert (await client.get("/v1/runs")).status_code == 401
        headers = {"Authorization": "Bearer test-value"}
        for method, path in (("GET", "/v1/runs"), ("PUT", "/v1/route"), ("DELETE", "/v1/runs")):
            response = await client.request(method, path, headers=headers)
            assert (response.status_code, response.json()["code"]) == (409, "INVALID_STATE")
        assert (await client.get("/docs")).json()["code"] == "NOT_FOUND"


@pytest.mark.parametrize("path", ["/v1/control", "/v1/video"])
async def test_close_codes(robot: Robot, path: str) -> None:
    assert await close_code(robot, path=path, token=None) == 4401
    assert await close_code(robot, path=path, token="wrong") == 4401
    assert await close_code(robot, path=path, version="2") == 4409
    assert await close_code(robot, path=path, version=None) == 4409


async def test_status_is_sent_at_5_hz(robot: Robot) -> None:
    async with robot.connect() as connection:
        messages = of_type(await drain(connection, 1.1), "status")
    assert 5 <= len(messages) <= 7
    assert [message["seq"] for message in messages] == list(range(1, len(messages) + 1))
    first = messages[0]
    assert (first["mode"], first["safety"], first["reasons"]) == (
        "IDLE",
        "SAFE_STOP",
        ["RESTARTED"],
    )
    assert first["battery_level"] == "normal"


async def test_unknown_when_a_backend_goes_silent_and_recovers(robot: Robot) -> None:
    async with robot.connect() as connection:
        robot.backend.behavior_alive = False
        status = await receive(connection, "status", mode="UNKNOWN")
        assert status["safety"] == "SAFE_STOP"
        assert status["battery_level"] == "unknown"
        assert status["battery_v"] is status["speed_mps"] is status["pan_deg"] is None
        robot.backend.behavior_alive = True
        await receive(connection, "status", mode="IDLE")

        robot.backend.motiond_alive = False
        status = await receive(connection, "status", safety="UNKNOWN")
        assert status["mode"] == "IDLE"
        assert not any(status["allow"].values())
        robot.backend.motiond_alive = True
        await receive(connection, "status", safety="SAFE_STOP")


async def test_estop_bypasses_a_stuck_behavior(robot: Robot) -> None:
    robot.backend.behavior_alive = False
    async with robot.connect() as connection:
        await send(connection, {"type": "mode.start", "request_id": "m", "mode": "MANUAL"})
        started = time.monotonic()
        await send(connection, {"type": "safety.estop", "request_id": "e"})
        ack = await receive(connection, "ack")
        assert time.monotonic() - started < 0.2
        assert (ack["request_id"], ack["ok"], ack["error"]) == ("e", True, None)
        ack = await receive(connection, "ack")
        assert (ack["request_id"], ack["error"]["code"]) == ("m", "BACKEND_UNAVAILABLE")
    assert robot.backend.to_motiond == [{"type": "estop", "request_id": "e"}]


async def test_estop_fails_within_the_timeout_when_motiond_is_stuck(robot: Robot) -> None:
    robot.backend.motiond_alive = False
    async with robot.connect() as connection:
        await send(connection, {"type": "safety.estop", "request_id": "e"})
        ack = await receive(connection, "ack", timeout_s=0.5)
        assert ack["error"]["code"] == "BACKEND_UNAVAILABLE"


async def test_malformed_estop_still_stops(robot: Robot) -> None:
    async with robot.connect() as connection:
        await send(connection, {"type": "safety.estop"})
        await receive(connection, "status", safety="E_STOP")


async def test_same_request_id_runs_once_but_estop_always_runs(robot: Robot) -> None:
    robot.backend.behavior_delay_s = 0.1
    request = {"type": "mode.start", "request_id": "m", "mode": "MANUAL"}
    async with robot.connect() as first, robot.connect() as second:
        await send(first, request)
        await send(second, request)
        acks = [await receive(first, "ack"), await receive(second, "ack")]
        await send(first, request)
        acks.append(await receive(first, "ack"))
        assert acks[0] == acks[1] == acks[2]
        assert acks[0]["error"]["code"] == "INVALID_STATE"
        for _ in range(2):
            await send(first, {"type": "safety.estop", "request_id": "e"})
            assert (await receive(first, "ack"))["ok"] is True
    assert len(robot.backend.to_behavior) == 1
    assert len(robot.backend.to_motiond) == 2


async def test_refuses_what_p1_does_not_have(robot: Robot) -> None:
    async with robot.connect() as connection:
        for kind, extra in (
            ("control.acquire", {}),
            ("control.release", {}),
            ("mode.stop", {}),
            ("safety.ack", {"reasons": ["RESTARTED"]}),
            ("safety.release", {}),
        ):
            await send(connection, {"type": kind, "request_id": kind, **extra})
            ack = await receive(connection, "ack")
            assert (ack["request_id"], ack["error"]["code"]) == (kind, "INVALID_STATE")


async def test_invalid_messages_are_answered_or_dropped(robot: Robot) -> None:
    async with robot.connect() as connection:
        for text in ("not json", "[]", '{"v":1,"type":"drive","seq":1,"linear_mps":NaN}', "{}"):
            await connection.send(text)
            ack = await receive(connection, "ack")
            assert ack["request_id"] is ack["error"]["request_id"] is None
            assert ack["error"]["code"] == "INVALID_REQUEST"
        await send(connection, {"type": "warp", "request_id": "u"})
        ack = await receive(connection, "ack")
        assert (ack["request_id"], ack["error"]["code"]) == ("u", "INVALID_REQUEST")
        await send(connection, {"type": "ping", "t": 12})
        assert await receive(connection, "pong") == {"v": 1, "type": "pong", "t": 12}


async def test_drive_is_never_forwarded(robot: Robot) -> None:
    async with robot.connect() as connection:
        for seq in range(1, 11):
            command = {"seq": seq, "linear_mps": 0.3, "angular_rps": 0.0, "ttl_ms": 300}
            await send(connection, {"type": "drive", **command})
        await send(connection, {"type": "ping", "t": 1})
        await receive(connection, "pong")
    assert robot.backend.to_behavior == []


async def test_size_limit(robot: Robot) -> None:
    message = {"v": 1, "type": "ping", "t": 1, "pad": ""}
    size = Protocol.WS_MAX_MESSAGE_BYTES - len(json.dumps(message))
    async with robot.connect() as connection:
        await connection.send(json.dumps(message | {"pad": "x" * size}))
        await receive(connection, "pong")
        await connection.send(json.dumps(message | {"pad": "x" * (size + 1)}))
        with pytest.raises(ConnectionClosed):
            await receive(connection, "never")
        assert connection.close_code == 4413


async def test_silent_connection_is_closed_after_5_seconds(robot: Robot) -> None:
    async with robot.connect() as connection:
        started = time.monotonic()
        with pytest.raises(ConnectionClosed):
            await receive(connection, "never", timeout_s=8)
        assert 4.9 <= time.monotonic() - started < 6
        assert connection.close_code == 4408


async def test_at_most_5_clients(robot: Robot) -> None:
    connections = [await robot.connect() for _ in range(5)]
    # 認証に失敗した接続には、満員であることを教えない
    assert await close_code(robot, token="wrong") == 4401
    assert await close_code(robot) == 4429
    for connection in connections:
        await connection.close()
    await asyncio.sleep(0.1)
    async with robot.connect() as connection:
        await receive(connection, "status")
