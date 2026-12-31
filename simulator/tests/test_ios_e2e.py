import hashlib
import json
from pathlib import Path

import ios_e2e
import pytest
from sim_client import Failure

OUTPUT = """
CASE testDrivesAndStops 2026-12-30T00:49:00.000Z 2026-12-30T00:49:20.000Z 合格
CASE testReconnects 2026-12-30T00:49:20.500Z 2026-12-30T00:49:40.000Z 不合格 SENSOR_FAULT
"""


def fault(at: str, interval_us: int = 110_000) -> str:
    entry = {
        "at": at,
        "event": "safety.changed",
        "state": json.dumps({"reasons": ["SENSOR_FAULT"]}),
        "part": "gpio",
        "interval_us": interval_us,
    }
    return f"robot-1  | {json.dumps(entry, separators=(',', ':'))}"


@pytest.mark.parametrize(
    ("lines", "expected"),
    [
        ([], False),
        ([fault("2026-12-30T00:49:30.000Z")], True),
        # ほかの試験の間の遅れは、この試験の理由にならない
        ([fault("2026-12-30T00:49:10.000Z")], False),
        ([fault("2026-12-30T00:49:30.000Z", 20_000)], False),
        ([fault("2026-12-30T00:49:30.000Z"), fault("2026-12-30T00:49:31.000Z", 20_000)], False),
    ],
)
def test_only_confirmed_delays_during_the_failed_test_allow_a_retry(
    lines: list[str], expected: bool
) -> None:
    [passed, failed] = ios_e2e.cases(OUTPUT)
    assert (passed.failed, failed.failed) == (False, True)
    assert bool(ios_e2e.confirmed_delays(failed, lines, [])) is expected


def test_other_failures_are_not_blamed_on_delays() -> None:
    [_, failed] = ios_e2e.cases(OUTPUT.replace(" SENSOR_FAULT", ""))
    assert failed.failed
    assert ios_e2e.confirmed_delays(failed, [fault("2026-12-30T00:49:30.000Z")], []) == []


def test_records_with_secrets_are_not_kept(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(ios_e2e, "ROOT", tmp_path)
    monkeypatch.setattr(ios_e2e, "BUILD", tmp_path)
    token = "a" * 43
    hashes = {hashlib.sha256(token.encode()).hexdigest()}
    for text in ("s=pairing-secret", f"Bearer {token}"):
        with pytest.raises(Failure):
            ios_e2e.save("x.log", text, ["pairing-secret"], hashes)
        assert not (tmp_path / "x.log").exists()
    ios_e2e.save("x.log", "b" * 43, ["pairing-secret"], hashes)
    assert (tmp_path / "x.log").stat().st_mode & 0o777 == 0o600
