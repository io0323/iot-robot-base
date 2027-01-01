import asyncio
import json
from itertools import pairwise

import httpx
import pytest
from harness import SECRET, TOKEN, Robot, ask, receive, send
from robot_base_common.constants import Protocol
from robot_base_common.framing import Message
from robot_base_common.messages import Reply


async def pair(robot: Robot) -> httpx.Response:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        return await client.post("/v1/pair", json={"secret": SECRET, "device_name": "端末"})


def lost(robot: Robot) -> int:
    return [message["type"] for message in robot.backend.to_behavior].count("controller.lost")


async def test_losing_the_controller_is_reported_only_for_the_current_connection(
    robot: Robot,
) -> None:
    first = await robot.connect()
    await ask(first, "control.acquire")
    async with robot.connect() as second:
        assert await ask(second, "control.acquire") == "OK"
        first.transport.abort()  # 引き継いだ後の、古い接続
        await asyncio.sleep(0.1)
        assert lost(robot) == 0
        await ask(second, "control.release")
    await asyncio.sleep(0.1)
    assert lost(robot) == 0  # 手放した後の切断


async def test_a_silent_controller_is_reported_before_it_is_closed(robot: Robot) -> None:
    async with robot.connect() as quiet, robot.connect() as watcher:
        await ask(quiet, "control.acquire")
        for _ in range(3):
            await asyncio.sleep(0.8)
            for connection in (quiet, watcher):
                await send(connection, {"type": "ping", "t": 1})
        assert lost(robot) == 0
        await asyncio.sleep(1.8)
        assert lost(robot) == 0
        await asyncio.sleep(0.4)
        # 操縦していない端末が黙っても、伝えない
        assert lost(robot) == 1
        # 接続は残っていて、操縦権も失わない
        assert await ask(quiet, "mode.stop") == "OK"


async def test_the_api_beats_to_motiond_even_when_idle(robot: Robot) -> None:
    robot.backend.api_beats.clear()
    await asyncio.sleep(1.05)
    beats = robot.backend.api_beats
    assert len(beats) >= 9
    assert max(after - before for before, after in pairwise(beats)) < 0.2


async def test_unpairing_the_controller_is_reported(robot: Robot) -> None:
    token = (await pair(robot)).json()["token"]
    headers = {"Authorization": f"Bearer {token}"}
    async with (
        robot.connect(token=token) as control,
        httpx.AsyncClient(base_url=robot.http, headers=headers) as client,
    ):
        await ask(control, "control.acquire")
        assert (await client.delete("/v1/clients/self")).status_code == 204
        await asyncio.sleep(0.1)
        assert lost(robot) == 1


async def test_releasing_the_lease_stops_an_action(robot: Robot) -> None:
    async with robot.connect() as connection:
        await ask(connection, "control.acquire")
        robot.backend.state["mode"] = "ACTION"
        await receive(connection, "status", mode="ACTION")
        assert await ask(connection, "control.release") == "OK"
    assert [message["type"] for message in robot.backend.to_behavior] == ["mode.stop"]


@pytest.mark.parametrize(
    "event",
    [
        {"at_ms": 5, "kind": "action.finished", "code": "blocked", "detail": "joy"},
        {"at_ms": 5, "kind": "power.shutdown", "code": None, "detail": None},
    ],
)
async def test_events_reach_every_device(robot: Robot, event: Message) -> None:
    async with robot.connect() as first, robot.connect() as second:
        await receive(first, "status")
        await receive(second, "status")
        robot.backend.send_event(**{**event, "kind": "unknown"})
        robot.backend.send_event(**event)
        for connection in (first, second):
            received = await receive(connection, "event")
            assert received == {"v": 1, "type": "event", **event}


WAVE = {"schema": 1, "id": "wave", "name": "自作", "duration_ms": 1000, "tracks": {}}
SAVED = {"revision": 2, "definition": WAVE}


async def test_actions_are_passed_to_behavior_without_the_lease(robot: Robot) -> None:
    headers = {"Authorization": f"Bearer {TOKEN}"}
    async with httpx.AsyncClient(base_url=robot.http) as client:
        for method, path in (
            ("GET", "/v1/actions"),
            ("PUT", "/v1/actions/wave"),
            ("DELETE", "/v1/actions/wave"),
        ):
            response = await client.request(method, path)
            assert (response.status_code, response.json()["code"]) == (401, "UNAUTHORIZED")
        assert robot.backend.to_behavior == []

        client.headers.update(headers)
        robot.backend.store_reply = Reply(body={"actions": [SAVED]})
        response = await client.get("/v1/actions")
        assert (response.status_code, response.json()) == (200, {"actions": [SAVED]})
        robot.backend.store_reply = Reply(body=SAVED)
        response = await client.put("/v1/actions/wave", json=SAVED)
        assert (response.status_code, response.json()) == (200, SAVED)
        robot.backend.store_reply = Reply()
        response = await client.delete("/v1/actions/wave")
        assert (response.status_code, response.content) == (204, b"")
        put = robot.backend.to_behavior[1]
        assert (put["revision"], put["definition"]) == (2, WAVE)
        assert robot.backend.to_behavior[2]["action_id"] == "wave"

        robot.backend.store_reply = Reply("ACTION_INVALID", "head.pan[3] slope", "tracks.head.pan")
        response = await client.put("/v1/actions/wave", json=SAVED)
        assert (response.status_code, response.json()) == (
            422,
            {"code": "ACTION_INVALID", "message": "head.pan[3] slope", "path": "tracks.head.pan"},
        )
        for code, status in (
            ("BUILTIN_READONLY", 403),
            ("NOT_FOUND", 404),
            ("INVALID_STATE", 409),
            ("REVISION_CONFLICT", 409),
            ("ACTION_LIMIT", 409),
            ("ACTIONS_TOO_LARGE", 409),
            ("ACTION_IN_USE", 409),
            ("BACKEND_UNAVAILABLE", 503),
        ):
            robot.backend.store_reply = Reply(code)  # type: ignore[arg-type]
            response = await client.delete("/v1/actions/wave")
            assert (response.status_code, response.json()["code"]) == (status, code)


async def test_bad_action_bodies_do_not_reach_behavior(robot: Robot) -> None:
    headers = {"Authorization": f"Bearer {TOKEN}"}
    text = json.dumps(SAVED)
    limit = Protocol.HTTP_MAX_BODY_BYTES
    async with httpx.AsyncClient(base_url=robot.http, headers=headers) as client:
        for body in (
            b"{",
            b"[]",
            b"{}",
            json.dumps(WAVE).encode(),
            json.dumps({"definition": WAVE}).encode(),
            json.dumps(SAVED | {"revision": 0}).encode(),
            json.dumps(SAVED | {"revision": True}).encode(),
            json.dumps(SAVED | {"revision": "2"}).encode(),
            json.dumps(SAVED | {"definition": [WAVE]}).encode(),
            json.dumps(SAVED | {"definition": WAVE | {"id": "other"}}).encode(),
            json.dumps(SAVED | {"definition": WAVE | {"name": "\ud800"}}).encode(),
            b"\xff",
            b'{"revision":null,"a":' + b"[" * 30000 + b"]" * 30000 + b"}",
            text.encode() + b" " * (limit + 1 - len(text)),
        ):
            response = await client.put("/v1/actions/wave", content=body)
            assert (response.status_code, response.json()["code"]) == (422, "INVALID_REQUEST")
        assert robot.backend.to_behavior == []
        robot.backend.store_reply = Reply(body=SAVED)
        content = text.encode() + b" " * (limit - len(text))
        assert (await client.put("/v1/actions/wave", content=content)).status_code == 200
        response = await client.put("/v1/actions/wave", json=SAVED | {"revision": None})
        assert response.status_code == 200
        assert robot.backend.to_behavior[-1]["revision"] is None


async def test_the_reason_of_an_invalid_action_is_in_the_ack(robot: Robot) -> None:
    robot.backend.start_code = "ACTION_INVALID"
    async with robot.connect() as connection:
        await ask(connection, "control.acquire")
        request = {"type": "mode.start", "request_id": "m", "mode": "ACTION", "action_id": "x"}
        await send(connection, request)
        ack = await receive(connection, "ack", request_id="m")
        assert ack["error"]["code"] == "ACTION_INVALID"
        assert ack["error"]["message"] == "drive[0] too fast"
