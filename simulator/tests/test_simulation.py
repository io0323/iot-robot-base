import pytest
from robot_base_common.framing import Message
from robot_base_sim.simulation import Simulation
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
    return {"left": 0.5, "right": 0.5, "brake": brake, "heartbeat": heartbeat}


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
