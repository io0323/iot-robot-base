from typing import Any

import pytest
from robot_base_common.framing import Message
from robot_base_sim.faults import WorldFault, parse
from robot_base_sim.simulation import TRACE_COLUMNS, Simulation
from robot_base_sim.watchdog import HeartbeatWatchdog
from robot_base_sim.world import STEP_S


def test_disabled_before_the_first_heartbeat() -> None:
    watchdog = HeartbeatWatchdog()
    assert not watchdog.drive_enabled(0.0)
    watchdog.sample(False, 0.0)
    assert not watchdog.drive_enabled(0.0)


def test_cuts_the_drive_150_ms_after_the_last_rising_edge() -> None:
    watchdog = HeartbeatWatchdog()
    watchdog.sample(True, 0.0)
    assert watchdog.drive_enabled(0.149)
    assert not watchdog.drive_enabled(0.150)


@pytest.mark.parametrize("stuck_level", [True, False])
def test_stuck_level_does_not_extend(stuck_level: bool) -> None:
    watchdog = HeartbeatWatchdog()
    watchdog.sample(True, 1.0)
    for i in range(1, 20):
        watchdog.sample(stuck_level, 1.0 + i * 0.01)
    assert not watchdog.drive_enabled(1.19)


def test_toggling_every_20_ms_keeps_it_enabled() -> None:
    watchdog = HeartbeatWatchdog()
    for i in range(50):
        watchdog.sample(i % 2 == 0, i * 0.02)
        assert watchdog.drive_enabled(i * 0.02)


def command(heartbeat: bool, brake: bool = False) -> Message:
    output = {"left": 0.5, "right": 0.5, "brake": brake, "heartbeat": heartbeat}
    return {**output, "pan_deg": 10.0, "tilt_deg": 0.0}


def run(simulation: Simulation, heartbeat: bool, brake: bool = False) -> None:
    now = 0.0
    for i in range(100):
        simulation.apply(command(heartbeat and i % 2 == 0, brake), now)
        for _ in range(4):
            now += STEP_S
            simulation.step(now)


def test_output_without_heartbeat_does_not_move_the_robot() -> None:
    simulation = Simulation()
    run(simulation, heartbeat=False)
    assert simulation.world.x_m == 0.0
    assert simulation.state()["max_abs_output"] == 0.5


def test_output_with_heartbeat_moves_unless_braked() -> None:
    moving, braked = Simulation(), Simulation()
    run(moving, heartbeat=True)
    run(braked, heartbeat=True, brake=True)
    assert moving.world.x_m > 0.3
    assert braked.world.x_m == 0.0


def test_the_head_stays_without_a_signal_or_power() -> None:
    simulation = Simulation()
    quiet = {**command(True), "pan_deg": None, "tilt_deg": None}
    simulation.apply(quiet, 0.0)
    assert (simulation.state()["head_deg"], simulation.state()["head_signal"]) == ([0, 0], False)
    simulation.apply(command(True), 0.0)
    assert (simulation.state()["head_deg"], simulation.state()["head_signal"]) == ([10, 0], True)
    simulation.apply(quiet, 0.0)
    assert (simulation.state()["head_deg"], simulation.state()["head_signal"]) == ([10, 0], False)
    cause(simulation, "power.cut")
    simulation.apply({**command(True), "pan_deg": -30.0}, 0.0)
    assert simulation.state()["head_deg"] == [10, 0]


def cause(simulation: Simulation, command: str) -> None:
    fault = parse(command)
    assert isinstance(fault, WorldFault)
    simulation.cause(fault)


def last_row(simulation: Simulation) -> dict[str, Any]:
    return dict(zip(TRACE_COLUMNS, simulation.trace()["rows"][-1], strict=True))


def test_last_output_stays_until_the_watchdog_cuts_the_drive() -> None:
    simulation = Simulation()
    run(simulation, heartbeat=True)
    row = last_row(simulation)
    assert (row["output"], row["drive_enabled"], row["pan_deg"]) == ("drive", True, 10.0)
    # 100周目は心拍が Low。立ち上がりは 40 ms 前なので、残りは 110 ms
    now = 100 * 4 * STEP_S
    for _ in range(21):
        now += STEP_S
        simulation.step(now)
    assert last_row(simulation)["output"] == "drive"
    simulation.step(now + 2 * STEP_S)
    row = last_row(simulation)
    assert (row["output"], row["drive_enabled"]) == ("coast", False)


def test_power_cut_coasts_even_while_braking() -> None:
    simulation = Simulation()
    run(simulation, heartbeat=True)
    cause(simulation, "power.cut")
    simulation.apply(command(True, brake=True), 2.0)
    assert simulation.drive(2.0) == "coast"
    assert simulation.sensors()["drive_power"] is False
    cause(simulation, "power.restore")
    assert simulation.drive(2.0) == "brake"


def test_world_faults_and_their_restoration() -> None:
    simulation = Simulation()
    now = 0.0

    def after(*commands: str) -> Message:
        nonlocal now
        for text in commands:
            cause(simulation, text)
        for _ in range(30):
            now += STEP_S
            simulation.step(now)
        return simulation.sensors()

    assert not any(after()["cliff"].values())
    sensors = after("cliff.set front_left", "tilt.set 35", "range.fault rear", "battery.set 6.7")
    assert [name for name, on in sensors["cliff"].items() if on] == ["front_left"]
    assert sensors["accel_mps2"][0] < -5
    assert sensors["ranges_m"]["rear"] is None
    assert sensors["ranges_m"]["front_left"] == pytest.approx(1.88, abs=0.02)
    assert sensors["battery_v"] == 6.7
    sensors = after("cliff.clear", "tilt.set 0", "range.clear", "battery.set 7.8")
    assert not any(sensors["cliff"].values())
    assert sensors["ranges_m"]["rear"] is not None
    after("wheel.jam left")
    assert simulation.world.jammed == {"left"}
    after("wheel.free")
    assert simulation.world.jammed == set()


def test_same_inputs_give_the_same_noise() -> None:
    first, second = Simulation(), Simulation()
    assert first.sensors() == second.sensors()


def test_trace_keeps_60_seconds() -> None:
    simulation = Simulation()
    for i in range(12100):
        simulation.step(i * STEP_S)
    rows = simulation.trace()["rows"]
    assert len(rows) == 12000
    assert len(simulation.trace(rows[-1][0])["rows"]) == 1
