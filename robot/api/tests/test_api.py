import asyncio
import hashlib
import json
import logging
import time
from typing import Any

import httpx
import pytest
from harness import SECRET, TOKEN, Robot, ask, drain, of_type, receive, send
from robot_base_common import jsonlog
from robot_base_common.constants import Protocol
from websockets.exceptions import ConnectionClosed


async def close_code(robot: Robot, **options: str | None) -> int | None:
    async with robot.connect(**options) as connection:  # type: ignore[arg-type]
        with pytest.raises(ConnectionClosed):
            await asyncio.wait_for(connection.recv(), 2)
        return connection.close_code


async def test_info_and_unknown_paths(robot: Robot) -> None:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        assert (await client.get("/v1/info")).json() == {
            "robot_id": "robot-base-01",
            "name": "ミマワリ",
            "version": "0.9.0",
            "protocol": 1,
            "pairing_open": True,
        }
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


async def test_cliff_positions_are_passed_on_only_when_known(robot: Robot) -> None:
    async with robot.connect() as connection:
        assert "cliffs" not in await receive(connection, "status", safety="SAFE_STOP")
        robot.backend.cliffs = ["front_left", "rear_left"]
        status = await receive(connection, "status", cliffs=["front_left", "rear_left"])
        assert status["safety"] == "SAFE_STOP"
        robot.backend.cliffs = []
        await receive(connection, "status", cliffs=[])


async def test_estop_bypasses_a_stuck_behavior(robot: Robot) -> None:
    robot.backend.behavior_alive = False
    async with robot.connect() as connection:
        assert await ask(connection, "control.acquire") == "OK"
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
    robot.backend.start_code = "SAFETY_NOT_OK"
    request = {"type": "mode.start", "request_id": "m", "mode": "MANUAL"}
    async with robot.connect() as first, robot.connect() as second:
        assert await ask(first, "control.acquire") == "OK"
        await send(first, request)
        await send(second, request)
        acks = [await receive(first, "ack"), await receive(second, "ack")]
        await send(first, request)
        acks.append(await receive(first, "ack"))
        assert acks[0] == acks[1] == acks[2]
        assert acks[0]["error"]["code"] == "SAFETY_NOT_OK"
        for _ in range(2):
            await send(first, {"type": "safety.estop", "request_id": "e"})
            assert (await receive(first, "ack"))["ok"] is True
        # 閉じた後は、切断の知らせも behavior に届く
        assert len(robot.backend.to_behavior) == 1
        assert len(robot.backend.to_motiond) == 2


async def test_only_the_controller_can_operate_but_anyone_can_stop(robot: Robot) -> None:
    drive = {"type": "drive", "linear_mps": 0.3, "angular_rps": 0.0, "ttl_ms": 300}
    requests: list[tuple[str, dict[str, Any]]] = [
        ("mode.start", {"mode": "MANUAL"}),
        ("mode.stop", {}),
        ("safety.ack", {"reasons": ["RESTARTED"]}),
        ("safety.release", {}),
        ("control.release", {}),
    ]
    async with robot.connect() as connection:
        for kind, extra in requests:
            assert await ask(connection, kind, **extra) == "NOT_CONTROLLER"
        await send(connection, {**drive, "seq": 1})
        assert robot.backend.to_behavior == robot.backend.to_motiond == []
        assert await ask(connection, "safety.estop") == "OK"
        await receive(connection, "status", controller="none")

        assert await ask(connection, "control.acquire") == "OK"
        await receive(connection, "status", controller="self")
        for kind, extra in requests:
            assert await ask(connection, kind, **extra) == "OK"
        await receive(connection, "status", controller="none")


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


async def test_drive_and_head_are_forwarded_with_the_receipt_time(robot: Robot) -> None:
    async with robot.connect() as connection:
        await ask(connection, "control.acquire")
        before = time.monotonic_ns()
        drive = {"type": "drive", "linear_mps": 0.3, "angular_rps": -0.5, "ttl_ms": 300}
        await send(connection, {**drive, "seq": 2})
        await send(connection, {**drive, "seq": 2})  # 前回以下の番号は捨てる
        await send(connection, {**drive, "seq": 3, "linear_mps": 0.51})
        await send(connection, {"type": "head", "seq": 1, "pan_deg": 10, "tilt_deg": -5})
        await send(connection, {"type": "ping", "t": 1})
        await receive(connection, "pong")
        await asyncio.sleep(0.05)
    forwarded = [m for m in robot.backend.to_behavior if m["type"] in ("drive", "head")]
    assert [message.pop("client_id") for message in forwarded] == ["dev", "dev"]
    assert all(before < message.pop("recv_mono_ns") < time.monotonic_ns() for message in forwarded)
    assert forwarded == [
        {**drive, "seq": 2},
        {"type": "head", "seq": 1, "pan_deg": 10, "tilt_deg": -5},
    ]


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


async def pair(robot: Robot, secret: str = SECRET, name: str = "試験の端末") -> httpx.Response:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        return await client.post("/v1/pair", json={"secret": secret, "device_name": name})


async def pairing_open(robot: Robot) -> bool:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        return bool((await client.get("/v1/info")).json()["pairing_open"])


async def test_e01_pairing_closes_after_10_minutes(robot: Robot) -> None:
    robot.clock.ahead_s = 590
    response = await pair(robot)
    assert response.status_code == 200
    async with robot.connect(token=response.json()["token"]) as connection:
        await receive(connection, "status")
    robot.clock.ahead_s = 600
    assert not await pairing_open(robot)
    response = await pair(robot)
    assert (response.status_code, response.json()["code"]) == (403, "PAIRING_CLOSED")


async def test_e01_pairing_closes_after_5_failures(robot: Robot) -> None:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        for body in (b"{", b"[]", b'{"secret":"x"}', b'{"secret":"x","device_name":1}'):
            response = await client.post("/v1/pair", content=body)
            assert (response.status_code, response.json()["code"]) == (422, "INVALID_REQUEST")
        big = await client.post("/v1/pair", content=b" " * 70000)
        assert big.status_code == 422
    for _ in range(5):  # 形式の誤りは、失敗に数えない
        assert await pairing_open(robot)
        response = await pair(robot, "wrong-value")
        assert (response.status_code, response.json()["code"]) == (403, "PAIRING_FAILED")
        assert "wrong-value" not in response.text
    assert not await pairing_open(robot)
    assert (await pair(robot)).json()["code"] == "PAIRING_CLOSED"


async def test_e02_one_of_two_devices_controls_and_both_can_stop(robot: Robot) -> None:
    tokens = [(await pair(robot, name=name)).json()["token"] for name in ("1台目", "2台目")]
    async with robot.connect(token=tokens[0]) as first, robot.connect(token=tokens[1]) as second:
        assert await ask(first, "control.acquire") == "OK"
        assert await ask(second, "control.acquire") == "CONTROL_BUSY"
        assert await ask(second, "mode.start", mode="MANUAL") == "NOT_CONTROLLER"
        assert await ask(first, "mode.start", mode="MANUAL") == "OK"
        await receive(first, "status", controller="self")
        await receive(second, "status", controller="other")
        for connection in (first, second):
            assert await ask(connection, "safety.estop") == "OK"
        assert await ask(first, "control.release") == "OK"
        assert await ask(second, "control.acquire") == "OK"
    kinds = [message["type"] for message in robot.backend.to_behavior]
    assert kinds[:2] == ["mode.start", "mode.stop"]  # 手放す前に操縦を終える
    assert [message["type"] for message in robot.backend.to_motiond] == ["estop", "estop"]


async def test_release_is_refused_while_the_robot_may_be_moving(robot: Robot) -> None:
    async with robot.connect() as connection:
        await ask(connection, "control.acquire")
        robot.backend.behavior_alive = False
        assert await ask(connection, "control.release") == "BACKEND_UNAVAILABLE"
        await receive(connection, "status", controller="self")


@pytest.mark.parametrize(
    ("code", "mode", "stops"),
    [
        (1000, "MANUAL", True),
        (1001, "MANUAL", False),
        (None, "MANUAL", False),
        (1000, "PATROL", True),
    ],
)
async def test_only_a_normal_close_ends_manual(
    robot: Robot, code: int | None, mode: str, stops: bool
) -> None:
    async with robot.connect() as watcher:
        connection = await robot.connect()
        await ask(connection, "control.acquire")
        robot.backend.state["mode"] = mode
        await receive(watcher, "status", mode=mode)
        if code is None:
            connection.transport.abort()
        else:
            await connection.close(code)
        await asyncio.sleep(0.2)
        # 切れたことは必ず先に伝え、操縦を終える要求は、正常な切断のときだけ送る
        expected = ["controller.lost"] + ["mode.stop"] * stops
        assert [m["type"] for m in robot.backend.to_behavior] == expected
        # 巡回を止めるかは behavior が決める。ここの状態は遅れているので、送るかどうかでは決めない
        assert all(m["keep_patrol"] for m in robot.backend.to_behavior[1:])
        assert robot.backend.state["mode"] == ("IDLE" if stops and mode == "MANUAL" else mode)
        # watcher は同じ端末なので、待たずに取り直せる
        await receive(watcher, "status", controller="none")


@pytest.mark.parametrize("mode", ["PATROL", "MANUAL", "ACTION"])
@pytest.mark.parametrize("shown", ["IDLE", "PATROL"])
@pytest.mark.parametrize("leave", ["release", "close"])
async def test_leaving_right_after_the_start_keeps_only_a_patrol(
    robot: Robot, mode: str, shown: str, leave: str
) -> None:
    """始めた直後は、behavior の古い状態しか届いていない。"""
    robot.backend.stale_state = robot.backend.state | {"mode": shown}
    every: dict[str, dict[str, Any]] = {
        "PATROL": {"route_revision": 1},
        "ACTION": {"action_id": "nod"},
    }
    fields = every.get(mode, {})
    async with robot.connect() as watcher:
        connection = await robot.connect()
        await receive(watcher, "status", mode=shown)
        await ask(connection, "control.acquire")
        assert await ask(connection, "mode.start", mode=mode, **fields) == "OK"
        if leave == "release":
            assert await ask(connection, "control.release") == "OK"
        await connection.close()
        await asyncio.sleep(0.1)
        await receive(watcher, "status", controller="none")
    assert robot.backend.state["mode"] == ("PATROL" if mode == "PATROL" else "IDLE")


async def test_close_without_the_lease_does_not_stop_the_other(robot: Robot) -> None:
    async with robot.connect() as first:
        await ask(first, "control.acquire")
        await (await robot.connect()).close()
        await asyncio.sleep(0.1)
    # 閉じた後の1件は、操縦していた接続の分
    await asyncio.sleep(0.1)
    kinds = [message["type"] for message in robot.backend.to_behavior]
    assert kinds == ["controller.lost", "mode.stop"]


async def test_lease_is_kept_10_seconds_for_the_same_device(robot: Robot) -> None:
    token = (await pair(robot)).json()["token"]
    first = await robot.connect()
    await ask(first, "control.acquire")
    first.transport.abort()
    async with robot.connect(token=token) as other, robot.connect() as again:
        assert await ask(other, "control.acquire") == "CONTROL_BUSY"
        assert await ask(again, "mode.start", mode="MANUAL") == "NOT_CONTROLLER"
        assert await ask(again, "control.acquire") == "OK"
        # 同じ端末の別の接続へは、すぐに移る
        async with robot.connect() as moved:
            assert await ask(moved, "control.acquire") == "OK"
            assert await ask(again, "mode.stop") == "NOT_CONTROLLER"
            moved.transport.abort()
            await asyncio.sleep(0.05)
        robot.clock.ahead_s += 9
        assert await ask(other, "control.acquire") == "CONTROL_BUSY"
        robot.clock.ahead_s += 1
        assert await ask(other, "control.acquire") == "OK"


async def test_controller_tells_each_device_whether_it_can_take_the_lease(robot: Robot) -> None:
    token = (await pair(robot)).json()["token"]
    first = await robot.connect()
    async with robot.connect() as same, robot.connect(token=token) as other:
        await ask(first, "control.acquire")
        await receive(first, "status", controller="self")
        # 持っている接続が生きている間は、同じ端末の別の接続にも other
        await receive(same, "status", controller="other")
        await receive(other, "status", controller="other")

        first.transport.abort()
        await receive(same, "status", controller="none")
        async with robot.connect() as again, robot.connect(token=token) as other_again:
            assert (await receive(again, "status"))["controller"] == "none"
            assert (await receive(other_again, "status"))["controller"] == "other"
        assert await ask(other, "control.acquire") == "CONTROL_BUSY"

        robot.clock.ahead_s += 10
        await receive(other, "status", controller="none")


async def test_unpairing_closes_every_connection_of_the_device(robot: Robot) -> None:
    token = (await pair(robot)).json()["token"]
    headers = {"Authorization": f"Bearer {token}"}
    async with (
        robot.connect(token=token) as control,
        robot.connect("/v1/video", token=token) as video,
        robot.connect() as other,
        httpx.AsyncClient(base_url=robot.http) as client,
    ):
        await ask(control, "control.acquire")
        assert (await client.delete("/v1/clients/self")).status_code == 401
        development = {"Authorization": f"Bearer {TOKEN}"}
        assert (await client.delete("/v1/clients/self", headers=development)).status_code == 409
        response = await client.delete("/v1/clients/self", headers=headers)
        assert (response.status_code, response.content) == (204, b"")
        for connection in (control, video):
            with pytest.raises(ConnectionClosed):
                await receive(connection, "never")
            assert connection.close_code == 4401
        assert await ask(other, "control.acquire") == "OK"  # 10秒待たない
        assert (await client.delete("/v1/clients/self", headers=headers)).status_code == 401
    assert await close_code(robot, token=token) == 4401


async def test_safety_changes_are_sent_as_events(robot: Robot) -> None:
    async with robot.connect() as connection:
        await receive(connection, "status")
        await ask(connection, "control.acquire")
        await send(connection, {"type": "safety.ack", "request_id": "a", "reasons": ["RESTARTED"]})
        event = await receive(connection, "event")
        assert abs(event.pop("at_ms") - time.time() * 1000) < 2000
        assert event == {
            "v": 1,
            "type": "event",
            "kind": "safety.changed",
            "code": "OK",
            "detail": None,
        }
        robot.backend.set_safety("SAFE_STOP", "CLIFF", "TILT")
        event = await receive(connection, "event")
        assert (event["code"], event["detail"]) == ("SAFE_STOP", "CLIFF,TILT")
        robot.backend.motiond_alive = False
        event = await receive(connection, "event")
        assert (event["code"], event["detail"]) == ("UNKNOWN", None)


async def test_secrets_never_appear_in_logs_or_errors(
    robot: Robot, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.DEBUG)
    jsonlog.quiet_libraries()  # 本番と同じ設定にする
    token = (await pair(robot)).json()["token"]
    texts = [(await pair(robot, "wrong-secret-value")).text]
    async with httpx.AsyncClient(base_url=robot.http) as client:
        for body in (f'{{"secret":"{SECRET}"}}', f'{{"secret":"{SECRET}"', f'"{SECRET}"'):
            texts.append((await client.post("/v1/pair", content=body)).text)
        await client.delete("/v1/clients/self", headers={"Authorization": f"Bearer {token}"})
    await close_code(robot, token=token)
    await close_code(robot, token="wrong-token-value")
    formatter = jsonlog.JsonFormatter("test")
    texts += [formatter.format(record) for record in caplog.records]
    assert any("pair.accepted" in text for text in texts)
    digest = hashlib.sha256(token.encode()).hexdigest()
    for secret in (token, digest, SECRET, "wrong-secret-value", "wrong-token-value"):
        assert not [text for text in texts if secret in text]
