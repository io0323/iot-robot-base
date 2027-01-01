import math
import tomllib
from pathlib import Path

import pytest
from robot_base_sim.world import (
    EDGES_PER_REV,
    MOTOR_MAX_MPS,
    STEP_S,
    TRACK_M,
    WHEEL_DIAMETER_M,
    Drive,
    World,
)

CONFIG = Path(__file__).parents[2] / "robot/deploy/robot.toml"


def advance(
    world: World, seconds: float, left: float, right: float, drive: Drive = "drive"
) -> None:
    for _ in range(round(seconds / STEP_S)):
        world.step(left, right, drive)


def test_motor_reaches_63_percent_after_one_time_constant() -> None:
    world = World()
    advance(world, 0.15, 1.0, 1.0)
    assert world.left_mps == pytest.approx(MOTOR_MAX_MPS * (1 - math.exp(-1)))


def test_goes_straight_and_counts_edges() -> None:
    world = World()
    advance(world, 1.0, 0.5, 0.5)
    assert world.x_m > 0.2
    assert world.y_m == pytest.approx(0.0)
    left, right = world.encoder_edges()
    assert left == right == round(world.x_m * 1204 / (math.pi * 0.070))


def test_the_wheels_match_the_robot() -> None:
    """ずれると、本体が測る速さと、部屋での速さが食い違う。"""
    with CONFIG.open("rb") as file:
        wheels = tomllib.load(file)["wheels"]
    assert wheels == {
        "diameter_m": WHEEL_DIAMETER_M,
        "track_m": TRACK_M,
        "edges_per_rev": EDGES_PER_REV,
    }


def test_right_wheel_faster_turns_left() -> None:
    world = World()
    advance(world, 0.2, -0.2, 0.2)
    assert world.heading_rad > 0
    assert (world.x_m, world.y_m) == pytest.approx((0.0, 0.0))


@pytest.mark.parametrize("drive", ["brake", "coast"])
def test_output_is_used_only_while_driving(drive: Drive) -> None:
    world = World()
    advance(world, 1.0, 1.0, 1.0, drive)
    assert (world.x_m, world.left_mps) == (0.0, 0.0)


def test_brake_stops_sooner_than_driving_to_zero_and_coasting() -> None:
    distances = {}
    for drive in ("brake", "drive", "coast"):
        world = World()
        advance(world, 1.0, 0.5, 0.5)
        before = world.x_m
        advance(world, 3.0, 0.0, 0.0, drive)
        assert world.left_mps < 0.001
        distances[drive] = world.x_m - before
    assert 0 < distances["brake"] < distances["drive"] < distances["coast"]


def test_jammed_wheel_does_not_turn() -> None:
    world = World()
    world.jammed.add("left")
    advance(world, 0.5, 0.5, 0.5)
    assert world.left_mps == world.left_travel_m == 0.0
    assert world.heading_rad > 0


def test_tilt_is_seen_by_gravity_and_by_the_gyro() -> None:
    world = World(tilt_deg=30)
    assert world.accel_mps2()[0] == pytest.approx(-9.80665 / 2)
    assert world.angle_integral_rad()[1] == pytest.approx(math.radians(30))


@pytest.mark.parametrize(
    ("angle_deg", "distance_m"), [(0, 1.0), (90, 1.5), (180, 3.0), (-90, 1.5), (45, math.sqrt(2))]
)
def test_distance_to_wall(angle_deg: float, distance_m: float) -> None:
    assert World().distance_to_wall(1.0, 0.0, math.radians(angle_deg)) == pytest.approx(distance_m)


def test_stops_at_the_wall() -> None:
    world = World()
    advance(world, 10.0, 1.0, 1.0)
    assert world.x_m == pytest.approx(2.0 - 0.12)
    distances = world.distances()
    assert distances["front_left"] == distances["front_right"] == pytest.approx(0.0)
    assert distances["rear"] == pytest.approx(4.0 - 0.24)
