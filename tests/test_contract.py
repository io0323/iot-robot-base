"""Schema、vectors、Python の実装が、同じ通信仕様になっているかを確かめる。"""

import json
from collections.abc import Iterator
from typing import Any

import pytest
from harness import Robot, receive, send
from jsonschema import Draft202012Validator
from robot_base_common import messages
from robot_base_common.framing import parse_object
from schema_check import CONSTANTS, LIMIT_RULES, PROTOCOL, SCHEMAS, constant, is_valid

VECTORS: dict[str, dict[str, Any]] = {
    path.relative_to(PROTOCOL / "vectors").as_posix(): json.loads(path.read_text())
    for path in sorted((PROTOCOL / "vectors").rglob("*.json"))
}
INTERPOLATION = "action/nod-tilt.json"
CASES = [
    pytest.param(vector["schema"], kind, case, id=f"{name}:{kind}:{case['name']}")
    for name, vector in VECTORS.items()
    if name != INTERPOLATION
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


def test_interpolation_vector_is_within_limits() -> None:
    vector = VECTORS[INTERPOLATION]
    assert is_valid("action.schema.json#/$defs/interpolation_vector", vector)
    head = CONSTANTS["head"]
    for point in [*vector["points"], *vector["expected"]]:
        assert head["tilt_min_deg"] <= point["deg"] <= head["tilt_max_deg"]


# --- Python の実装 ---

INCOMING: dict[str, type[messages.Model]] = {
    "ipc/motion.telemetry.json": messages.Telemetry,
    "ipc/safety.safety.json": messages.Safety,
    "ipc/safety.result.json": messages.SafetyResult,
    "ipc/control.state.json": messages.State,
    "ipc/control.result.json": messages.ControlResult,
}
# 受信側が使わない項目の誤りと、結果とコードの組み合わせは、モデルでは確かめない
NOT_CHECKED = {
    "距離の後ろがない",
    "理由の重複",
    "失敗なのにcodeがない",
}


def python_accepts(name: str, case: dict[str, Any]) -> bool:
    try:
        message = parse_object(case["raw"] if "raw" in case else json.dumps(case["message"]))
        if name.startswith("ws/"):
            messages.parse_client(message)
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
        if name in INCOMING or vector.get("schema") == "ws.schema.json#/$defs/client_message"
        for kind in ("valid", "invalid")
        for case in vector[kind]
        if case["name"] not in NOT_CHECKED
    ],
)
def test_python_agrees_with_the_vectors(name: str, kind: str, case: dict[str, Any]) -> None:
    assert python_accepts(name, case) is (kind == "valid")


async def test_messages_sent_by_the_api_match_the_schema(robot: Robot) -> None:
    schema = "ws.schema.json#/$defs/robot_message"
    async with robot.connect() as connection:
        assert is_valid(schema, await receive(connection, "status", mode="IDLE"))
        robot.backend.behavior_alive = robot.backend.motiond_alive = False
        status = await receive(connection, "status", mode="UNKNOWN", safety="UNKNOWN")
        assert is_valid(schema, status)
        robot.backend.behavior_alive = robot.backend.motiond_alive = True
        await receive(connection, "status", mode="IDLE", safety="SAFE_STOP")
        for request in (
            {"type": "safety.estop", "request_id": "a"},
            {"type": "mode.start", "request_id": "b", "mode": "MANUAL"},
            {"type": "warp", "request_id": "c"},
            {"type": "warp"},
        ):
            await send(connection, request)
            ack = await receive(connection, "ack")
            assert ack["request_id"] == request.get("request_id")
            assert is_valid(schema, ack)
        await send(connection, {"type": "ping", "t": 1})
        assert is_valid(schema, await receive(connection, "pong"))
    to_motiond = "ipc.schema.json#/$defs/safety_to_motiond"
    to_behavior = "ipc.schema.json#/$defs/control_to_behavior"
    assert [is_valid(to_motiond, message) for message in robot.backend.to_motiond] == [True]
    assert [is_valid(to_behavior, message) for message in robot.backend.to_behavior] == [True]
