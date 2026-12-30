import json

import pytest
from fault_tests import host_delays, retry_note


def line(part: str, interval_us: str, reason: str = "SENSOR_FAULT") -> str:
    entry = {
        "at": "2026-12-30T00:49:30.500Z",
        "event": "safety.changed",
        "state": json.dumps({"reasons": [reason]}),
        "part": part,
        "interval_us": interval_us,
    }
    return f"robot-1  | {json.dumps(entry, separators=(',', ':'))}"


@pytest.mark.parametrize(
    ("lines", "expected"),
    [
        ([], False),
        ([line("", "", "CLIFF")], False),
        ([line("range", "20000")], False),
        ([line("timing", "21000")], True),
        ([line("gpio", "110000")], True),
        # 1つでも原因を確かめられなければ、やり直さない
        ([line("gpio", "110000"), line("range", "20000")], False),
    ],
)
def test_retries_only_when_the_overrun_is_confirmed(lines: list[str], expected: bool) -> None:
    assert bool(host_delays(lines, [])) is expected


@pytest.mark.parametrize(
    ("late_ms", "ended", "expected"),
    [
        (114, "30.520", ["部屋の計算の遅れ 114 ms"]),
        (159, "30.600", ["部屋の計算の遅れ 159 ms"]),
        (100, "30.500", ["部屋の計算の遅れ 100 ms"]),
        (99, "30.520", []),  # 値が古くなるほどの遅れではない
        (114, "30.700", []),  # 故障の後に始まった遅れ
        (114, "30.400", []),  # 故障の前に終わった遅れ
    ],
)
def test_retries_when_the_room_was_late_at_the_fault(
    late_ms: int, ended: str, expected: list[str]
) -> None:
    entry = {"at": f"2026-12-30T00:49:{ended}Z", "event": "world.late", "late_ms": late_ms}
    room = [f"sim-1  | {json.dumps(entry)}"]
    assert host_delays([line("gpio", "20000")], room) == expected
    # 遅れと重ならない故障が1つでもあれば、やり直さない
    other = line("gpio", "20000").replace("49:30", "50:30")
    assert host_delays([line("gpio", "20000"), other], room) == []


def test_the_number_and_the_reasons_of_retries_are_always_shown() -> None:
    assert retry_note([]) == "開発機の遅れによるやり直し 0 回"
    shown = retry_note(["E-05（周期の超過 21 ms）", "E-06（部屋の計算の遅れ 114 ms）"])
    assert "2 回" in shown and "21 ms" in shown and "114 ms" in shown
