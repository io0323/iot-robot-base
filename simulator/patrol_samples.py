"""巡回の設定の例と、実際の時間を待たずに状態機械を動かす車体。"""

import math
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from robot_base_behavior.interruption import Interrupted
from robot_base_behavior.patrol.machine import Capture, Progress, State, Tick, Visit
from robot_base_behavior.vision import Bearing, Sighting
from robot_base_common.constants import Drive, Head, Safety
from robot_base_sim.scene import Scenario, load
from robot_base_sim.world import MOTOR_MAX_MPS, STEP_S, TRACK_M, World

type Definition = dict[str, Any]

NAMES = ("玄関", "キッチン", "居間", "寝室")
TEMP_MAX_C = 30
PERIOD_NS = Drive.MIN_INTERVAL_MS * 1_000_000
STEPS = round(PERIOD_NS / 1e9 / STEP_S)
VIEW_RAD = math.radians(26)
SLANT_RAD = math.radians(72)
SEEN_M = 3.5


def waypoint(marker_id: int, **changes: Any) -> Definition:
    return {
        "id": f"point-{marker_id}",
        "name": NAMES[(marker_id - 1) % len(NAMES)],
        "marker_id": marker_id,
        "temp_min": 5,
        "temp_max": TEMP_MAX_C,
        "humid_min": None,
        "humid_max": 75,
        "warn_action_id": "warn",
    } | changes


def route(count: int = 4, revision: int = 0) -> Definition:
    return {
        "revision": revision,
        "home": {"name": "出発点", "marker_id": 0},
        "waypoints": [waypoint(marker_id) for marker_id in range(1, count + 1)],
    }


@dataclass
class VirtualBody:
    """仮想の部屋を、呼ばれた分だけ進める。Body の決まりのとおりに応える。"""

    scenario: str | Scenario = "patrol"
    now_ns: int = 1_000_000_000
    battery_v: float | None = 7.8
    climate: tuple[float | None, float | None] = (24.0, 45.0)
    hidden: set[int] = field(default_factory=set)
    # 指令を送っても動かない
    stuck: bool = False
    # motiond の許可。段差を確認した後は、どちらもなくなる
    can_go: bool = True
    can_turn: bool = True
    head_works: bool = True
    # 左の車輪に対して、右の車輪が遅い割合。左右の差を直すフィードバックは、実機にもない
    drift: float = 0.0
    # 状態に入ったときに呼ぶ
    on_enter: Callable[[State, Progress], None] = lambda _state, _progress: None
    # 1周期ごとに呼ぶ
    on_step: Callable[[], None] = lambda: None
    interrupted: bool = False

    def __post_init__(self) -> None:
        self.room = load(self.scenario) if isinstance(self.scenario, str) else self.scenario
        self.world = World(self.room.walls)
        self.world.place(*self.room.start)
        self.pan_deg = 0.0
        self.states: list[tuple[str, str]] = []
        self.progress: list[Progress] = []
        self.commands: list[tuple[float, float, float]] = []
        self.visits: list[Visit] = []
        self.warned: list[str] = []
        self.blocked = False
        self._sightings: list[Sighting] = []
        self._count = 0

    @property
    def elapsed_s(self) -> float:
        return self.now_ns / 1e9 - 1

    def block(self, marker_id: int) -> None:
        """path.block と同じ。"""
        self.world.walls = self.room.walls + tuple(
            wall for blocked_id, box in self.room.blocks if blocked_id == marker_id for wall in box
        )

    def unblock(self) -> None:
        self.world.walls = self.room.walls

    def names(self) -> list[str]:
        """入った状態。"""
        return [state for state, _ in self.states]

    def distance_m(self, marker_id: int) -> float:
        [marker] = [item for item in self.room.markers if item.marker_id == marker_id]
        return math.hypot(marker.x_m - self.world.x_m, marker.y_m - self.world.y_m)

    async def step(self, linear_mps: float, angular_rps: float, pan_deg: float) -> Tick:
        self.on_step()
        if self.interrupted:
            raise Interrupted
        self.commands.append((linear_mps, angular_rps, pan_deg))
        delivered, self._sightings = tuple(self._sightings), []
        if self._count % 2 == 0:
            self._sightings.append(Sighting(self.now_ns, self._look()))
        self._count += 1
        forward_mps = self._limit(linear_mps) if self.can_go and not self.stuck else 0.0
        turn_mps = angular_rps * TRACK_M / 2 if self.can_turn and not self.stuck else 0.0
        for _ in range(STEPS):
            self.world.step(
                (forward_mps - turn_mps) / MOTOR_MAX_MPS,
                (forward_mps + turn_mps) * (1 - self.drift) / MOTOR_MAX_MPS,
                "drive",
            )
        if self.head_works:
            reach = Head.MAX_DPS * PERIOD_NS / 1e9
            self.pan_deg += max(-reach, min(reach, pan_deg - self.pan_deg))
        self.now_ns += PERIOD_NS
        return Tick(
            now_ns=self.now_ns,
            speed_mps=self.world.speed_mps,
            yaw_deg=math.degrees(self.world.turned_rad),
            pan_deg=self.pan_deg,
            battery_v=self.battery_v,
            sightings=delivered,
        )

    def _limit(self, linear_mps: float) -> float:
        """motiond の、前の障害物での減速と、止めた後に許すまでの差（OQ-19）。"""
        distances = self.world.distances()
        front_m = min(distances["front_left"], distances["front_right"])
        if front_m <= Safety.OBSTACLE_STOP_M:
            self.blocked = True
        elif front_m >= Safety.OBSTACLE_RESUME_M:
            self.blocked = False
        if self.blocked:
            return 0.0
        span_m = Safety.OBSTACLE_SLOW_M - Safety.OBSTACLE_STOP_M
        limit = Drive.FORWARD_MAX_MPS * (front_m - Safety.OBSTACLE_STOP_M) / span_m
        limit = 0.0 if limit < Drive.STOP_SPEED_MPS else limit
        self.blocked = limit == 0.0
        return min(linear_mps, limit)

    def _look(self) -> dict[int, Bearing]:
        found = {}
        world = self.world
        for marker in self.room.markers:
            x_m, y_m = marker.x_m - world.x_m, marker.y_m - world.y_m
            distance_m, angle = math.hypot(x_m, y_m), math.atan2(y_m, x_m)
            bearing = math.remainder(angle - world.heading_rad, math.tau)
            slant = math.remainder(angle + math.pi - marker.facing_rad, math.tau)
            if (
                marker.marker_id not in self.hidden
                and distance_m <= SEEN_M
                and abs(math.remainder(bearing - math.radians(self.pan_deg), math.tau)) <= VIEW_RAD
                and abs(slant) <= SLANT_RAD
                and world.distance_to_wall(world.x_m, world.y_m, angle) >= distance_m - 0.02
            ):
                found[marker.marker_id] = Bearing(bearing, distance_m)
        return found

    async def capture(self) -> Capture:
        self.now_ns += 200_000_000
        return Capture(b"jpeg", *self.climate)

    async def warn(self, action_id: str) -> None:
        self.warned.append(action_id)
        self.now_ns += 5_000_000_000
        if self.interrupted:
            raise Interrupted

    async def save(self, visit: Visit) -> None:
        self.visits.append(visit)

    def entered(self, state: State, progress: Progress) -> None:
        self.states.append((state.value, progress.waypoint_name))
        self.progress.append(progress)
        self.on_enter(state, progress)
