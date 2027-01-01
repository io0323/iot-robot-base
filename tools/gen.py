"""constants.json と vectors から、3言語の定数とテスト用データを作る。

--check を付けると書き込まず、コミット済みの生成物との差を調べる。
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
KOTLIN_BASE = "src/{}/kotlin/com/io/iot/robot/base"
# 30 と書かれた角度も小数として扱うため、JSON の型ではなく単位で型を決める
FLOAT_SUFFIXES = ("_mps", "_mps2", "_rps", "_deg", "_dps", "_m", "_v", "stall_output")

# 文字列は値の説明。生成物ではコメントになる
type Constants = dict[str, dict[str, int | float | str]]


def is_float(name: str, value: int | float) -> bool:
    return isinstance(value, float) or name.endswith(FLOAT_SUFFIXES)


def literal(name: str, value: int | float) -> str:
    return repr(float(value)) if is_float(name, value) else str(value)


def camel(name: str) -> str:
    return "".join(part.capitalize() for part in name.split("_"))


def python_source(constants: Constants) -> str:
    lines = [
        '"""tools/gen.py が protocol/constants.json から作る。手で直さない。"""',
        "",
        "from typing import Final",
    ]
    for group, values in constants.items():
        lines += ["", "", f"class {camel(group)}:"]
        for name, value in values.items():
            if isinstance(value, str):
                lines.append(f"    # {value}")
                continue
            kind = "float" if is_float(name, value) else "int"
            lines.append(f"    {name.upper()}: Final[{kind}] = {literal(name, value)}")
    return "\n".join(lines) + "\n"


def cpp_source(constants: Constants) -> str:
    lines = [
        "// tools/gen.py が protocol/constants.json から作る。手で直さない。",
        "#pragma once",
        "",
        "#include <cstdint>",
    ]
    for group, values in constants.items():
        namespace = f"robot_base::core::constants::{group}"
        lines += ["", f"namespace {namespace} {{"]
        for name, value in values.items():
            if isinstance(value, str):
                lines.append(f"// {value}")
                continue
            kind = "double" if is_float(name, value) else "std::int64_t"
            lines.append(f"inline constexpr {kind} k{camel(name)} = {literal(name, value)};")
        lines.append(f"}}  // namespace {namespace}")
    return "\n".join(lines) + "\n"


def kotlin_constants(constants: Constants) -> str:
    lines = [
        "// tools/gen.py が protocol/constants.json から作る。手で直さない。",
        "package com.io.iot.robot.base.domain.robot",
        "",
        "object RobotConstants {",
    ]
    for index, (group, values) in enumerate(constants.items()):
        if index:
            lines.append("")
        lines.append(f"    object {camel(group)} {{")
        for name, value in values.items():
            if isinstance(value, str):
                lines += ["", f"        // {value}"]
                continue
            kind = "Double" if is_float(name, value) else "Int"
            lines.append(f"        const val {name.upper()}: {kind} = {literal(name, value)}")
        lines.append("    }")
    lines.append("}")
    return "\n".join(lines) + "\n"


def kotlin_vectors(vectors: dict[str, str]) -> str:
    lines = [
        "// tools/gen.py が protocol/vectors から作る。手で直さない。",
        "package com.io.iot.robot.base.data.remote",
        "",
        "internal object ProtocolVectors {",
        "    val all: Map<String, String> =",
        "        mapOf(",
    ]
    for name, text in vectors.items():
        # 生文字列の中では $ がテンプレートになり、""" で文字列が終わる
        if "$" in text.replace("#/$defs/", "") or '"""' in text:
            raise SystemExit(f"{name}: Kotlin の生文字列に入れられない文字がある")
        body = text.replace("#/$defs/", "#/defs/")
        lines += [f'            "{name}" to', f'                """{body}""",']
    lines += ["        )", "}"]
    return "\n".join(lines) + "\n"


def outputs() -> dict[Path, str]:
    protocol = ROOT / "protocol"
    constants: Constants = json.loads((protocol / "constants.json").read_text(encoding="utf-8"))
    vectors = {
        path.relative_to(protocol / "vectors").with_suffix("").as_posix(): json.dumps(
            json.loads(path.read_text(encoding="utf-8")), ensure_ascii=False, separators=(",", ":")
        )
        for path in sorted((protocol / "vectors").rglob("*.json"))
    }
    domain = ROOT / "app/domain" / KOTLIN_BASE.format("commonMain")
    data = ROOT / "app/data" / KOTLIN_BASE.format("commonTest")
    return {
        ROOT / "robot/common/robot_base_common/constants.py": python_source(constants),
        ROOT / "robot/motiond/include/robot_base/core/constants.hpp": cpp_source(constants),
        domain / "domain/robot/RobotConstants.kt": kotlin_constants(constants),
        data / "data/remote/ProtocolVectors.kt": kotlin_vectors(vectors),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="差があれば失敗する")
    args = parser.parse_args()

    stale = [
        path
        for path, text in outputs().items()
        if not path.exists() or path.read_text(encoding="utf-8") != text
    ]
    if args.check:
        for path in stale:
            print(f"生成物が古い: {path.relative_to(ROOT)}（make gen を実行する）", file=sys.stderr)
        return 1 if stale else 0
    for path in stale:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(outputs()[path], encoding="utf-8")
        print(f"更新: {path.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
