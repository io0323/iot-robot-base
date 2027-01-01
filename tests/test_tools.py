import shutil
from pathlib import Path
from urllib.parse import parse_qsl, urlsplit

import check_deps
import gen
import pairing_qr
import pytest

KOTLIN = "src/commonMain/kotlin/com/io/iot/robot/base"
DOMAIN = f"app/domain/{KOTLIN}/domain/robot/RobotStatus.kt"
CORE = "robot/motiond/src/core/control_loop.cpp"


@pytest.fixture
def copy(tmp_path: Path) -> Path:
    ignore = shutil.ignore_patterns("build", "build-*", ".gradle", ".kotlin", "__pycache__")
    for name in ("app", "robot"):
        shutil.copytree(gen.ROOT / name, tmp_path / name, ignore=ignore)
    return tmp_path


def test_repository_follows_the_rules() -> None:
    assert check_deps.violations() == []


@pytest.mark.parametrize(
    ("path", "line"),
    [
        (DOMAIN, "import io.ktor.client.HttpClient"),
        (DOMAIN, "import androidx.compose.runtime.Composable"),
        (DOMAIN, "val x: androidx.room3.RoomDatabase? = null"),
        ("app/domain/build.gradle.kts", "dependencies { implementation(libs.ktor.client.core) }"),
        ("app/data/build.gradle.kts", 'dependencies { api(project(":presentation")) }'),
        (CORE, '#include "robot_base/hal/sim_hal.hpp"'),
        (CORE, "class SimHal;"),
        (CORE, "auto t = Clock::now();"),
        ("robot/api/robot_base_api/app.py", "import robot_base_behavior"),
        ("robot/behavior/robot_base_behavior/mode.py", "import gpiod"),
        ("robot/behavior/robot_base_behavior/mode.py", "import RPi.GPIO"),
        ("robot/behavior/robot_base_behavior/mode.py", "from SMBus2 import SMBus"),
    ],
)
def test_detects_violations(copy: Path, path: str, line: str) -> None:
    file = copy / path
    file.write_text(file.read_text() + f"\n{line}\n")
    found = check_deps.violations(copy)
    assert len(found) == 1 and found[0].startswith(path)


def test_generated_files_are_current_and_drift_is_detected(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr("sys.argv", ["gen.py", "--check"])
    assert gen.main() == 0
    outputs = gen.outputs()
    path = next(iter(outputs))
    monkeypatch.setattr(gen, "outputs", lambda: outputs | {path: outputs[path] + "x"})
    assert gen.main() == 1
    assert str(path.relative_to(gen.ROOT)) in capsys.readouterr().err


def test_pairing_uri_has_the_specified_parts() -> None:
    uri = pairing_qr.pairing_uri("robot-base-01", "192.168.0.2", "a b&c")
    parts = urlsplit(uri)
    assert (parts.scheme, parts.netloc) == ("robot-base", "pair")
    assert dict(parse_qsl(parts.query)) == {
        "id": "robot-base-01",
        "host": "192.168.0.2",
        "port": "8080",
        "s": "a b&c",
    }
