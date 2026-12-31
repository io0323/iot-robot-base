"""Schema、vectors、Python の実装が、同じ通信仕様になっているかを確かめる。"""

import asyncio
import json
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import httpx
import pytest
from harness import SECRET, TOKEN, Robot, receive, send
from jsonschema import Draft202012Validator
from robot_base_behavior.action.definition import ActionDefinition, ActionInvalid
from robot_base_behavior.action.interpolate import angle_at
from robot_base_behavior.patrol.route import Route, RouteInvalid
from robot_base_behavior.patrol.storage import RouteStore
from robot_base_behavior.store import Refused, RobotStore
from robot_base_common import messages
from robot_base_common.framing import parse_object
from robot_base_common.video import VideoFrame, pack, unpack
from schema_check import CONSTANTS, LIMIT_RULES, PROTOCOL, SCHEMAS, constant, is_valid

VECTORS: dict[str, dict[str, Any]] = {
    path.relative_to(PROTOCOL / "vectors").as_posix(): json.loads(path.read_text())
    for path in sorted((PROTOCOL / "vectors").rglob("*.json"))
}
INTERPOLATION = [name for name, vector in VECTORS.items() if "expected" in vector]
# 見出しは JSON でないので、Schema がない
VIDEO = "video/frame.json"
CASES = [
    pytest.param(vector["schema"], kind, case, id=f"{name}:{kind}:{case['name']}")
    for name, vector in VECTORS.items()
    if name not in INTERPOLATION and name != VIDEO
    for kind in ("valid", "invalid")
    for case in vector[kind]
]


@pytest.mark.parametrize("schema", SCHEMAS.values(), ids=SCHEMAS.keys())
def test_schema_itself_is_valid(schema: dict[str, Any]) -> None:
    Draft202012Validator.check_schema(schema)
    assert schema["$schema"] == "https://json-schema.org/draft/2020-12/schema"


@pytest.mark.parametrize(("schema", "kind", "case"), CASES)
def test_vector_matches_the_schema(schema: str, kind: str, case: dict[str, Any]) -> None:
    if kind == "valid":
        assert is_valid(schema, case["message"])
        return
    match case["rejected_by"]:
        case "parser":
            with pytest.raises(ValueError):
                parse_object(case["raw"])
        case "schema":
            assert not is_valid(schema, case["message"], limits=False)
        case "limit":
            # 上限だけが理由で拒否されることも確かめる
            assert is_valid(schema, case["message"], limits=False)
            assert not is_valid(schema, case["message"])
        case "rule":
            # 点の順番や傾きは Schema では書けない。実装の検証だけが断る
            assert is_valid(schema, case["message"])
        case other:
            pytest.fail(f"unknown rejected_by: {other}")


def test_every_message_type_has_vectors() -> None:
    for file, group in (("ws.schema.json", "ws"), ("ipc.schema.json", "ipc")):
        for name, definition in SCHEMAS[file]["$defs"].items():
            if "const" not in definition.get("properties", {}).get("type", {}):
                continue
            vector = VECTORS[f"{group}/{name}.json"]
            assert vector["type"] == definition["properties"]["type"]["const"]
            assert vector["valid"] and vector["invalid"]
    for name in SCHEMAS["http.schema.json"]["$defs"]:
        if "." in name:
            assert f"http/{name}.json" in VECTORS


def walk(node: Any, path: str = "") -> Iterator[tuple[str, str, Any]]:
    if isinstance(node, dict):
        for key, value in node.items():
            yield path, key, value
            yield from walk(value, f"{path}/{key}")
    elif isinstance(node, list):
        for index, value in enumerate(node):
            yield from walk(value, f"{path}/{index}")


@pytest.mark.parametrize("name", SCHEMAS)
def test_limits_refer_to_constants(name: str) -> None:
    for path, key, value in walk(SCHEMAS[name]):
        if key in LIMIT_RULES:
            assert isinstance(constant(value), int | float), f"{path}: {value}"
        elif key.startswith("x-"):
            pytest.fail(f"{path}: unknown keyword {key}")
        # 上限の数値を Schema に直接書くと、constants.json とずれる
        assert key not in {"maximum", "exclusiveMaximum", "maxLength", "maxItems", "multipleOf"}, (
            path
        )
        if key in {"minimum", "exclusiveMinimum", "minLength", "minItems"}:
            assert value in (0, 1), path


@pytest.mark.parametrize("name", INTERPOLATION)
def test_interpolation_vector_is_within_limits(name: str) -> None:
    vector = VECTORS[name]
    assert is_valid("action.schema.json#/$defs/interpolation_vector", vector)
    head = CONSTANTS["head"]
    for point in [*vector["points"], *vector["expected"]]:
        axis = vector["track"].removeprefix("head.")
        assert head[f"{axis}_min_deg"] <= point["deg"] <= head[f"{axis}_max_deg"]


# --- Python の実装 ---

INCOMING: dict[str, type[messages.Model]] = {
    "http/pair.request.json": messages.PairRequest,
    "ipc/motion.telemetry.json": messages.Telemetry,
    "ipc/safety.safety.json": messages.Safety,
    "ipc/safety.result.json": messages.SafetyResult,
    "ipc/control.state.json": messages.State,
    "ipc/control.result.json": messages.ControlResult,
    "ipc/control.event.json": messages.ControlEvent,
}
CONTROL = tuple(
    name
    for name, vector in VECTORS.items()
    if vector.get("schema") == "ipc.schema.json#/$defs/control_to_behavior"
)
# 受信側が使わない項目の誤りと、結果とコードの組み合わせは、モデルでは確かめない
NOT_CHECKED = {
    "距離の後ろがない",
    "理由の重複",
    "段差の位置の重複",
    "失敗なのにcodeがない",
}


def python_accepts(name: str, case: dict[str, Any]) -> bool:
    try:
        message = parse_object(case["raw"] if "raw" in case else json.dumps(case["message"]))
        if name.startswith("ws/"):
            messages.parse_client(message)
        elif name in CONTROL:
            messages.parse_control(message)
        else:
            INCOMING[name].model_validate(message)
    except ValueError:
        return False
    return True


@pytest.mark.parametrize(
    ("name", "kind", "case"),
    [
        pytest.param(name, kind, case, id=f"{name}:{kind}:{case['name']}")
        for name, vector in VECTORS.items()
        if name in INCOMING
        or name in CONTROL
        or vector.get("schema") == "ws.schema.json#/$defs/client_message"
        for kind in ("valid", "invalid")
        for case in vector[kind]
        if case["name"] not in NOT_CHECKED
    ],
)
def test_python_agrees_with_the_vectors(name: str, kind: str, case: dict[str, Any]) -> None:
    assert python_accepts(name, case) is (kind == "valid")


@pytest.mark.parametrize(
    ("kind", "case"),
    [
        pytest.param(kind, case, id=f"{kind}:{case['name']}")
        for kind in ("valid", "invalid")
        for case in VECTORS["action/definition.json"][kind]
    ],
)
def test_action_validation_agrees_with_the_vectors(kind: str, case: dict[str, Any]) -> None:
    if kind == "invalid":
        with pytest.raises(ActionInvalid) as error:
            ActionDefinition.parse(case["message"])
        assert error.value.path == case["path"]
        return
    saved = ActionDefinition.parse(case["message"]).dump()
    assert is_valid("action.schema.json", saved)
    expected = {key: value for key, value in case["message"].items() if key != "future_field"}
    assert saved == expected


@pytest.mark.parametrize(
    ("kind", "case"),
    [
        pytest.param(kind, case, id=f"{kind}:{case['name']}")
        for kind in ("valid", "invalid")
        for case in VECTORS["http/route.json"][kind]
    ],
)
async def test_route_validation_agrees_with_the_vectors(
    tmp_path: Path, kind: str, case: dict[str, Any]
) -> None:
    """警告アクションは DB で確かめるので、保存するところまで行う。"""
    store = RobotStore(tmp_path / "robot.db")
    try:
        saved = [
            {"id": item["definition"]["id"], "drives": "drive" in item["definition"]["tracks"]}
            for item in await store.actions()
        ]
        assert saved == VECTORS["http/route.json"]["actions"]
        message = case["message"]
        if kind == "valid":
            route = Route.parse(message)
            await RouteStore(store).put(route.model_copy(update={"revision": 0}))
            kept = (await RouteStore(store).get()).dump()
            expected = {key: value for key, value in message.items() if key != "future_field"}
            assert kept | {"revision": message["revision"]} == expected
            return
        with pytest.raises((RouteInvalid, Refused)) as error:
            route = Route.parse(message)
            await RouteStore(store).put(route.model_copy(update={"revision": 0}))
        if "path" in case:
            assert isinstance(error.value, RouteInvalid | Refused)
            assert error.value.path == case["path"]
    finally:
        store.close()


@pytest.mark.parametrize("case", VECTORS[VIDEO]["valid"], ids=lambda case: case["name"])
def test_video_frames_agree_with_the_vectors(case: dict[str, Any]) -> None:
    data = bytes.fromhex(case["hex"])
    frame = VideoFrame(case["seq"], case["captured_at_ms"], bytes.fromhex(case["jpeg_hex"]))
    assert unpack(data) == frame
    assert unpack(pack(frame)) == frame
    # 予約の3バイトは、送るときは 0 にする
    assert pack(frame) == data[:1] + bytes(3) + data[4:]


@pytest.mark.parametrize("case", VECTORS[VIDEO]["invalid"], ids=lambda case: case["name"])
def test_broken_video_frames_are_refused(case: dict[str, Any]) -> None:
    with pytest.raises(ValueError):
        unpack(bytes.fromhex(case["hex"]))


@pytest.mark.parametrize("name", INTERPOLATION)
def test_interpolation_agrees_with_the_vectors(name: str) -> None:
    vector = VECTORS[name]
    track = [{"t": point["t"], "deg": point["deg"]} for point in vector["points"]]
    data = {"schema": 1, "id": "x", "name": "x", "duration_ms": 30000}
    tracks = ActionDefinition.parse({**data, "tracks": {vector["track"]: track}}).tracks
    points = tracks.pan or tracks.tilt
    assert points is not None
    for expected in vector["expected"]:
        difference = abs(angle_at(points, expected["t"]) - expected["deg"])
        assert difference <= CONSTANTS["action"]["interpolation_tolerance_deg"], expected


async def test_messages_sent_by_the_api_match_the_schema(robot: Robot) -> None:
    schema = "ws.schema.json#/$defs/robot_message"
    async with robot.connect() as connection:
        assert is_valid(schema, await receive(connection, "status", mode="IDLE"))
        robot.backend.behavior_alive = robot.backend.motiond_alive = False
        status = await receive(connection, "status", mode="UNKNOWN", safety="UNKNOWN")
        assert is_valid(schema, status)
        robot.backend.behavior_alive = robot.backend.motiond_alive = True
        await receive(connection, "status", mode="IDLE", safety="SAFE_STOP")
        await send(connection, {"type": "control.acquire", "request_id": "0"})
        assert is_valid(schema, await receive(connection, "ack"))
        requests: tuple[dict[str, Any], ...] = (
            {"type": "safety.estop", "request_id": "a"},
            {"type": "safety.release", "request_id": "r"},
            {"type": "safety.ack", "request_id": "k", "reasons": ["RESTARTED"]},
            {"type": "mode.start", "request_id": "b", "mode": "MANUAL"},
            {"type": "mode.stop", "request_id": "s"},
            {"type": "control.release", "request_id": "c"},
            {"type": "mode.stop", "request_id": "n"},
            {"type": "warp", "request_id": "c"},
            {"type": "warp"},
        )
        for request in requests:
            await send(connection, request)
            ack = await receive(connection, "ack")
            assert ack["request_id"] == request.get("request_id")
            assert is_valid(schema, ack)
        robot.backend.set_safety("SAFE_STOP", "CLIFF")
        event = await receive(connection, "event", code="SAFE_STOP", detail="CLIFF")
        assert is_valid(schema, event)
        await send(connection, {"type": "control.acquire", "request_id": "z"})
        await receive(connection, "ack", request_id="z")
        drive = {"linear_mps": 0.1, "angular_rps": 0.0, "ttl_ms": 300}
        await send(connection, {"type": "drive", "seq": 1, **drive})
        await send(connection, {"type": "head", "seq": 1, "pan_deg": 1, "tilt_deg": 1})
        await send(connection, {"type": "ping", "t": 1})
        assert is_valid(schema, await receive(connection, "pong"))
        robot.backend.send_event(at_ms=1, kind="action.finished", code="completed", detail="nod")
        event = await receive(connection, "event", code="completed")
        assert is_valid(schema, event)
        headers = {"Authorization": f"Bearer {TOKEN}"}
        async with httpx.AsyncClient(base_url=robot.http, headers=headers) as client:
            await client.get("/v1/actions")
            await client.put("/v1/actions/x", json={"revision": None, "definition": {"id": "x"}})
            await client.delete("/v1/actions/x")
    await asyncio.sleep(0.05)  # 偽の behavior が、切断の知らせまで受け取るのを待つ
    to_motiond = "ipc.schema.json#/$defs/safety_to_motiond"
    to_behavior = "ipc.schema.json#/$defs/control_to_behavior"
    assert all(is_valid(to_motiond, message) for message in robot.backend.to_motiond)
    assert all(is_valid(to_behavior, message) for message in robot.backend.to_behavior)
    assert is_valid(to_motiond, {"type": "beat"})
    assert robot.backend.api_beats
    assert {message["type"] for message in robot.backend.to_motiond} == {"estop", "release", "ack"}
    assert {message["type"] for message in robot.backend.to_behavior} == {
        "mode.start",
        "mode.stop",
        "drive",
        "head",
        "controller.lost",
        "store.actions.list",
        "store.actions.put",
        "store.actions.delete",
    }


async def test_http_responses_match_the_schema(robot: Robot) -> None:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        schema = "http.schema.json#/$defs/"
        assert is_valid(schema + "info.response", (await client.get("/v1/info")).json())
        body = {"secret": SECRET, "device_name": "端末"}
        assert is_valid(schema + "pair.request", body)
        response = await client.post("/v1/pair", json=body)
        assert is_valid(schema + "pair.response", response.json())
        response = await client.post("/v1/pair", json=body | {"secret": "x"})
        assert is_valid(schema + "error", response.json())
