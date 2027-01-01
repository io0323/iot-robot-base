"""依存の向きと、モーターに触れる場所を調べる。"""

from __future__ import annotations

import re
import sys
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = "com.io.iot.robot.base"
_COMMENT = re.compile(r"/\*.*?\*/|//[^\n]*", re.DOTALL)
_PY_COMMENT = re.compile(r"#[^\n]*")


@dataclass(frozen=True)
class Rule:
    name: str
    folder: str
    patterns: tuple[str, ...]
    forbidden: re.Pattern[str]


KOTLIN = ("src/*Main/**/*.kt", "build.gradle.kts")
RULES = (
    Rule(
        "domain は純粋な Kotlin にする",
        "app/domain",
        KOTLIN,
        re.compile(
            r"io\.ktor|androidx\.|\bimport android\.|org\.jetbrains\.compose|\bplatform\.|\bjava\."
            r"|libs\.(plugins\.)?(ktor|compose|room|androidx|koin)|project\("
            rf"|{re.escape(APP)}\.(data|presentation)\b"
        ),
    ),
    Rule(
        "data は domain にだけ依存する",
        "app/data",
        KOTLIN,
        re.compile(rf'{re.escape(APP)}\.presentation\b|project\("(?!:domain")'),
    ),
    Rule(
        "presentation は domain にだけ依存する",
        "app/presentation",
        KOTLIN,
        re.compile(rf'{re.escape(APP)}\.data\b|project\("(?!:domain")'),
    ),
    Rule(
        "core は hal のインターフェースだけを使い、時刻を読まない",
        "robot/motiond",
        ("include/robot_base/core/**/*", "src/core/**/*"),
        re.compile(
            r"SimHal|RpiHal|robot_base/ipc/|robot_base/hal/(?!hal\.hpp|slow_bus\.hpp)|\bnow\(\)"
        ),
    ),
    Rule(
        "behavior は robot-api を import しない",
        "robot/behavior/robot_base_behavior",
        ("**/*.py",),
        re.compile(r"robot_base_api|robot_base_sim"),
    ),
    Rule(
        "robot-api は behavior を import しない",
        "robot/api/robot_base_api",
        ("**/*.py",),
        re.compile(r"robot_base_behavior|robot_base_sim"),
    ),
    Rule(
        "モーターとサーボに触れるのは motiond だけにする",
        "robot",
        (
            "common/robot_base_common/**/*.py",
            "behavior/robot_base_behavior/**/*.py",
            "api/robot_base_api/**/*.py",
        ),
        # RPi だけは大文字と小文字を分ける。カメラの調整ファイルの項目も、rpi で始まる
        re.compile(r"\b(?:(?i:gpiod|gpiozero|pigpio|lgpio|smbus2?|pca9685|adafruit_\w+)|RPi)\b"),
    ),
)


def violations(root: Path = ROOT) -> list[str]:
    found = []
    for rule in RULES:
        files = {
            path
            for pattern in rule.patterns
            for path in (root / rule.folder).glob(pattern)
            if path.is_file()
        }
        if not files:
            # フォルダの名前が変わって、何も調べずに合格するのを防ぐ
            found.append(f"{rule.folder}: 調べるファイルがない（{rule.name}）")
        for path in sorted(files):
            comment = _PY_COMMENT if path.suffix == ".py" else _COMMENT
            text = comment.sub(
                lambda match: "\n" * match[0].count("\n"), path.read_text(encoding="utf-8")
            )
            for number, line in enumerate(text.splitlines(), 1):
                if match := rule.forbidden.search(line):
                    where = f"{path.relative_to(root)}:{number}"
                    found.append(f"{where}: {match[0]}（{rule.name}）")
    return found


def main() -> int:
    found = violations()
    for line in found:
        print(line, file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
