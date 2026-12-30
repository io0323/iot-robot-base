import math

import pytest
from robot_base_sim import scene
from robot_base_sim.faults import WorldFault, parse
from robot_base_sim.simulation import Simulation

ROOM = {"seed": 1, "room": {"width_m": 4.0, "depth_m": 3.0}}


def test_every_scenario_can_be_read() -> None:
    assert scene.DEFAULT in scene.names()
    for name in scene.names():
        scenario = scene.load(name)
        assert len({marker.marker_id for marker in scenario.markers}) == len(scenario.markers)


@pytest.mark.parametrize("name", ["", "none", "../scenarios/default", "default.toml"])
def test_unknown_names_are_refused(name: str) -> None:
    with pytest.raises(scene.ScenarioError):
        scene.load(name)


def test_only_faults_of_the_room_can_be_scheduled() -> None:
    fault = {"at_s": 1.0, "command": "proc.kill behavior"}
    with pytest.raises(ValueError, match="not a fault of the room"):
        scene.build(ROOM | {"faults": [fault]})


def test_blocks_boards_and_climate() -> None:
    simulation = Simulation()
    scenario = scene.build(
        ROOM
        | {
            "start": {"x_m": -1.0, "heading_deg": 90.0},
            "markers": [{"id": 3, "x_m": 1.0, "y_m": 0.0, "facing_deg": 180.0, "board": True}],
            "blocks": [{"marker": 3, "x_m": 0.0, "y_m": 0.0}],
            "climate": [
                {"x_m": -1.0, "y_m": 0.0, "radius_m": 0.3, "temp_c": 35.0, "humid_pct": 80.0}
            ],
            "faults": [{"at_s": 2.0, "command": "battery.set 6.9"}],
        }
    )
    assert simulation.use(scenario)
    world = simulation.world
    assert world.x_m == -1.0
    assert world.heading_rad == pytest.approx(math.pi / 2)
    # マーカーの板までは見通せる
    assert world.distance_to_wall(-1.0, 0.0, 0.0) == pytest.approx(2.0)
    simulation.cause(WorldFault("path.block", 3))
    assert world.distance_to_wall(-1.0, 0.0, 0.0) == pytest.approx(0.85)
    simulation.cause(WorldFault("path.clear"))
    assert world.distance_to_wall(-1.0, 0.0, 0.0) == pytest.approx(2.0)

    assert [marker.marker_id for marker in simulation.view().markers] == [3]
    simulation.cause(WorldFault("marker.hide", 3))
    assert simulation.view().markers == ()
    simulation.cause(WorldFault("marker.show"))
    assert simulation.view().markers

    simulation.step(1.0)
    assert simulation.sensors()["temp_c"] == 35.0
    assert simulation.sensors()["battery_v"] == 7.8
    simulation.step(2.5)
    simulation.step(2.7)
    assert simulation.sensors()["battery_v"] == 6.9
    assert simulation.trace()["faults"][-1]["command"] == "battery.set 6.9"
    # 入れ替えると、前の故障は残らない
    assert simulation.use(scene.load(scene.DEFAULT))
    simulation.step(4.0)
    assert simulation.sensors()["battery_v"] == 7.8
    assert simulation.sensors()["temp_c"] == 24.0


def test_room_faults_take_a_marker() -> None:
    assert parse("path.block 3") == WorldFault("path.block", 3)
    assert parse("marker.hide 0") == WorldFault("marker.hide", 0)
    assert parse("path.clear") == WorldFault("path.clear")
