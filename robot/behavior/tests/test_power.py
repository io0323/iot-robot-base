import logging
from pathlib import Path

import pytest
from robot_base_behavior import power

STEP_NS = 500_000_000


def seconds_until_off(*values: float | None) -> float | None:
    """0.5秒ごとに値を渡す。最後の値は、ずっと続く。"""
    low = power.LowBattery()
    for index in range(60):
        if low.update(index * STEP_NS, values[min(index, len(values) - 1)]):
            return index * 0.5
    return None


def test_turns_off_only_after_five_seconds_below_the_limit() -> None:
    assert seconds_until_off(6.39) == 5.0
    assert seconds_until_off(6.4) is None
    # 途中で1回でも戻れば、数え直す
    assert seconds_until_off(*[6.3] * 9, 6.5, 6.3) == 10.0


@pytest.mark.parametrize("value", [None, 0.0, 4.9, -1.0])
def test_an_unknown_or_impossible_voltage_is_not_an_empty_battery(value: float | None) -> None:
    assert seconds_until_off(value) is None
    assert seconds_until_off(6.3, value) is None


@pytest.mark.parametrize("finishes", [True, False])
async def test_waits_for_the_patrol_but_not_forever(
    monkeypatch: pytest.MonkeyPatch, finishes: bool
) -> None:
    monkeypatch.setattr(power, "HOLD_NS", 0)
    monkeypatch.setattr(power, "CHECK_S", 0.01)
    monkeypatch.setattr(power, "FINISH_S", 0.1)
    asked = 0
    calls: list[int] = []

    def busy() -> bool:
        nonlocal asked
        asked += 1
        return not finishes or asked < 4

    await power.watch(lambda _now: 6.3, busy, lambda: calls.append(asked))
    assert len(calls) == 1
    assert calls[0] == 4 if finishes else calls[0] > 4


def test_the_request_is_only_a_file(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    power.request_poweroff(tmp_path)
    assert [path.name for path in tmp_path.iterdir()] == ["poweroff"]
    with caplog.at_level(logging.CRITICAL):
        power.request_poweroff(tmp_path / "missing")
        power.simulated_poweroff()
    assert [record.message for record in caplog.records] == [
        "power.not_requested",
        "power.simulated",
    ]
