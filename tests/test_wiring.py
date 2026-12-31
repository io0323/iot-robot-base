import shutil
from pathlib import Path

import check_wiring
import draw_circuit
import pytest


@pytest.fixture
def root(tmp_path: Path) -> Path:
    for path in (check_wiring.PINS, check_wiring.WIRING):
        (tmp_path / path).parent.mkdir(parents=True)
        shutil.copy(check_wiring.ROOT / path, tmp_path / path)
    return tmp_path


def change(path: Path, before: str, after: str) -> None:
    text = path.read_text(encoding="utf-8")
    assert before in text
    path.write_text(text.replace(before, after, 1), encoding="utf-8")


def test_the_wiring_matches_the_program(root: Path) -> None:
    assert check_wiring.problems(root) == []
    program = check_wiring.program_numbers((root / check_wiring.PINS).read_text(encoding="utf-8"))
    assert len(program) == 29
    assert program["kHeartbeat"] == 4
    assert program["kRangeRear"] == 0x32


def test_every_single_changed_number_is_found(root: Path) -> None:
    source = (root / check_wiring.PINS).read_text(encoding="utf-8")
    for name, value in check_wiring.program_numbers(source).items():
        text = next(t for t in (f"{name} = {value}", f"{name} = 0x{value:02x}") if t in source)
        changed = source.replace(text, f"{name} = {value + 1}", 1)
        (root / check_wiring.PINS).write_text(changed, encoding="utf-8")
        assert any(name in line for line in check_wiring.problems(root)), name


@pytest.mark.parametrize(
    ("before", "after"),
    [
        ("| 4 | 7 | CD74HC123E", "| 14 | 8 | CD74HC123E"),
        ("| 4 | 7 | CD74HC123E", "| 4 | 8 | CD74HC123E"),
        ("| `kSht31` | 0x44", "| `kSht31` | 0x45"),
        ("| `kXshutRear` | 6", "| `kXshutRear` | 5"),
        ("| `kHeartbeat` |", "| `kUnknown` |"),
        ("| LED | 10 | 19", "| LED | 9 | 21"),
    ],
)
def test_a_changed_wiring_table_is_found(root: Path, before: str, after: str) -> None:
    change(root / check_wiring.WIRING, before, after)
    assert check_wiring.problems(root)


def test_the_drawing_is_up_to_date() -> None:
    assert draw_circuit.TARGET.read_text(encoding="utf-8") == draw_circuit.draw()
