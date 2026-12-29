import json

import pytest
from fault_tests import stopped_by_overrun


def line(part: str, interval_us: str, reason: str = "SENSOR_FAULT") -> str:
    entry = {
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
    assert stopped_by_overrun(lines) is expected
