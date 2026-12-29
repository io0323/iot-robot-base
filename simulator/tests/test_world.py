import math

import pytest
from robot_base_sim.world import MOTOR_MAX_MPS, STEP_S, Room, World


def advance(world: World, seconds: float, left: float, right: float, enabled: bool = True) -> None:
    for _ in range(round(seconds / STEP_S)):
        world.step(left, right, enabled)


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
    assert left == right == round(world.x_m * 1200 / (math.pi * 0.065))


def test_right_wheel_faster_turns_left() -> None:
    world = World()
    advance(world, 0.2, -0.2, 0.2)
    assert world.heading_rad > 0
    assert (world.x_m, world.y_m) == pytest.approx((0.0, 0.0))


def test_disabled_drive_does_not_move() -> None:
    world = World()
    advance(world, 1.0, 1.0, 1.0, enabled=False)
    assert (world.x_m, world.left_mps) == (0.0, 0.0)


def test_disabled_drive_coasts_to_a_stop() -> None:
    world = World()
    advance(world, 1.0, 0.5, 0.5)
    before = world.x_m
    advance(world, 1.5, 0.5, 0.5, enabled=False)
    assert world.x_m > before
    assert world.left_mps < 0.001


@pytest.mark.parametrize(
    ("angle_deg", "distance_m"), [(0, 1.0), (90, 1.5), (180, 3.0), (-90, 1.5), (45, math.sqrt(2))]
)
def test_distance_to_wall(angle_deg: float, distance_m: float) -> None:
    assert Room(4.0, 3.0).distance_to_wall(1.0, 0.0, math.radians(angle_deg)) == pytest.approx(
        distance_m
    )


def test_stops_at_the_wall_and_far_walls_are_out_of_range() -> None:
    world = World()
    advance(world, 10.0, 1.0, 1.0)
    assert world.x_m == pytest.approx(2.0 - 0.12)
    ranges = world.ranges()
    assert ranges["rear"] == "OUT_OF_RANGE"
    assert ranges["front_left"] == pytest.approx(0.12 / math.cos(math.radians(20)) - 0.12)
