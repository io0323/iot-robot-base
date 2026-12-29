"""仮想の部屋。2輪の動き、モーターの遅れ、壁までの距離を計算する。

現在時刻を読まず、進める時間を引数で受け取るので、同じ入力から同じ結果になる。
"""

import math
from dataclasses import dataclass, field

STEP_S = 0.005
MOTOR_TIME_CONSTANT_S = 0.15
MOTOR_MAX_MPS = 0.70
TRACK_M = 0.150
WHEEL_DIAMETER_M = 0.065
EDGES_PER_REV = 1200
BODY_RADIUS_M = 0.12
RANGE_MAX_M = 2.0

# 車体の中心から見た、距離センサーの向き
RANGE_ANGLES = {
    "front_left": math.radians(20),
    "front_right": math.radians(-20),
    "rear": math.pi,
}


@dataclass(frozen=True)
class Room:
    """原点を中心とする四角い部屋。"""

    width_m: float = 4.0
    depth_m: float = 3.0

    def distance_to_wall(self, x_m: float, y_m: float, angle_rad: float) -> float:
        cos, sin = math.cos(angle_rad), math.sin(angle_rad)
        distances = []
        if abs(cos) > 1e-9:
            distances.append((math.copysign(self.width_m / 2, cos) - x_m) / cos)
        if abs(sin) > 1e-9:
            distances.append((math.copysign(self.depth_m / 2, sin) - y_m) / sin)
        return min(distances)


@dataclass
class World:
    room: Room = field(default_factory=Room)
    x_m: float = 0.0
    y_m: float = 0.0
    heading_rad: float = 0.0
    left_mps: float = 0.0
    right_mps: float = 0.0
    left_travel_m: float = 0.0
    right_travel_m: float = 0.0

    def step(self, left_output: float, right_output: float, drive_enabled: bool) -> None:
        """STEP_S だけ進める。駆動が切れている間は、出力の指令があっても加速しない。"""
        decay = math.exp(-STEP_S / MOTOR_TIME_CONSTANT_S)
        left_target = left_output * MOTOR_MAX_MPS if drive_enabled else 0.0
        right_target = right_output * MOTOR_MAX_MPS if drive_enabled else 0.0
        self.left_mps = left_target + (self.left_mps - left_target) * decay
        self.right_mps = right_target + (self.right_mps - right_target) * decay

        self.left_travel_m += self.left_mps * STEP_S
        self.right_travel_m += self.right_mps * STEP_S
        linear_mps = (self.left_mps + self.right_mps) / 2
        turn_rad = (self.right_mps - self.left_mps) / TRACK_M * STEP_S
        middle_rad = self.heading_rad + turn_rad / 2
        self.heading_rad = math.remainder(self.heading_rad + turn_rad, math.tau)

        limit_x = self.room.width_m / 2 - BODY_RADIUS_M
        limit_y = self.room.depth_m / 2 - BODY_RADIUS_M
        x_m = self.x_m + linear_mps * math.cos(middle_rad) * STEP_S
        y_m = self.y_m + linear_mps * math.sin(middle_rad) * STEP_S
        self.x_m = max(-limit_x, min(limit_x, x_m))
        self.y_m = max(-limit_y, min(limit_y, y_m))

    def ranges(self) -> dict[str, float | str]:
        result: dict[str, float | str] = {}
        for name, angle in RANGE_ANGLES.items():
            distance = self.room.distance_to_wall(self.x_m, self.y_m, self.heading_rad + angle)
            distance -= BODY_RADIUS_M
            result[name] = max(0.0, distance) if distance <= RANGE_MAX_M else "OUT_OF_RANGE"
        return result

    def encoder_edges(self) -> tuple[int, int]:
        per_meter = EDGES_PER_REV / (math.pi * WHEEL_DIAMETER_M)
        return round(self.left_travel_m * per_meter), round(self.right_travel_m * per_meter)
