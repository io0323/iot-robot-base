"""JSON Schema に、上限を constants.json の名前で指す x- の語を加えた検証。"""

import json
from collections.abc import Callable, Iterator
from pathlib import Path
from typing import Any

from jsonschema import Draft202012Validator, ValidationError
from jsonschema.validators import extend
from referencing import Registry
from referencing.jsonschema import DRAFT202012

ROOT = Path(__file__).resolve().parent.parent
PROTOCOL = ROOT / "protocol"
CONSTANTS: dict[str, dict[str, float]] = json.loads((PROTOCOL / "constants.json").read_text())
SCHEMAS: dict[str, dict[str, Any]] = {
    path.name: json.loads(path.read_text()) for path in sorted((PROTOCOL / "schemas").glob("*"))
}
# $schema が残っていると、参照した先で標準の検証に戻り、x- の語が無視される
REGISTRY: Registry[Any] = Registry().with_resources(
    (
        schema["$id"],
        DRAFT202012.create_resource({k: v for k, v in schema.items() if k != "$schema"}),
    )
    for schema in SCHEMAS.values()
)


def constant(name: str) -> float:
    group, _, key = name.removeprefix("-").partition(".")
    value = CONSTANTS[group][key]
    return -value if name.startswith("-") else value


def _is_number(value: Any) -> bool:
    return isinstance(value, int | float) and not isinstance(value, bool)


def _rule(
    applies: Callable[[Any], bool], fails: Callable[[Any, float], bool]
) -> Callable[..., Iterator[ValidationError]]:
    def check(_validator: Any, name: str, instance: Any, _schema: Any) -> Iterator[ValidationError]:
        if applies(instance) and fails(instance, constant(name)):
            yield ValidationError(f"{instance!r} is outside {name}")

    return check


LIMIT_RULES = {
    "x-minimum": _rule(_is_number, lambda value, limit: value < limit),
    "x-maximum": _rule(_is_number, lambda value, limit: value > limit),
    "x-equals": _rule(_is_number, lambda value, limit: value != limit),
    "x-multiple-of": _rule(_is_number, lambda value, limit: value % limit != 0),
    "x-max-items": _rule(lambda v: isinstance(v, list), lambda v, limit: len(v) > limit),
    "x-max-length": _rule(lambda v: isinstance(v, str), lambda v, limit: len(v) > limit),
}
LimitValidator = extend(Draft202012Validator, LIMIT_RULES)


def is_valid(reference: str, message: Any, limits: bool = True) -> bool:
    file, _, pointer = reference.partition("#")
    schema = {"$ref": f"{SCHEMAS[file]['$id']}#{pointer}"}
    validator = LimitValidator if limits else Draft202012Validator
    return bool(validator(schema, registry=REGISTRY).is_valid(message))
