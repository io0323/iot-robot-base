"""仮想の部屋。2輪の動き、モーターの遅れ、センサーの値を計算する。

現在時刻を読まず、進める時間を引数で受け取るので、同じ入力から同じ結果になる。
"""

import math
from dataclasses import dataclass, field
from typing import Literal

STEP_S = 0.005
MOTOR_MAX_MPS = 0.70
TRACK_M = 0.150
WHEEL_DIAMETER_M = 0.065
EDGES_PER_REV = 1200
BODY_RADIUS_M = 0.12
RANGE_MAX_M = 2.0
# 前の2個は、車体の前端の左右に、正面へ向けて付ける
RANGE_SIDE_M = 0.05
GRAVITY_MPS2 = 9.80665

type Drive = Literal["drive", "brake", "coast"]
# 駆動は設計書の値。短絡ブレーキと惰性は実測していない仮の値で、実機の停止距離の根拠にはしない
TIME_CONSTANT_S: dict[Drive, float] = {"drive": 0.15, "brake": 0.05, "coast": 0.4}

CLIFFS = ("front_left", "front_right", "rear_left", "rear_right")
RANGES = ("front_left", "front_right", "rear")
WHEELS = ("left", "right")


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
    turned_rad: float = 0.0
    left_mps: float = 0.0
    right_mps: float = 0.0
    left_travel_m: float = 0.0
    right_travel_m: float = 0.0
    tilt_deg: float = 0.0
    jammed: set[str] = field(default_factory=set)

    @property
    def speed_mps(self) -> float:
        return (self.left_mps + self.right_mps) / 2

    def step(self, left_output: float, right_output: float, drive: Drive) -> None:
        """STEP_S だけ進める。左右の出力は、駆動のときだけ使う。"""
        self.left_mps = self._wheel("left", self.left_mps, left_output, drive)
        self.right_mps = self._wheel("right", self.right_mps, right_output, drive)
        self.left_travel_m += self.left_mps * STEP_S
        self.right_travel_m += self.right_mps * STEP_S
        turn_rad = (self.right_mps - self.left_mps) / TRACK_M * STEP_S
        middle_rad = self.heading_rad + turn_rad / 2
        self.turned_rad += turn_rad
        self.heading_rad = math.remainder(self.heading_rad + turn_rad, math.tau)

        limit_x = self.room.width_m / 2 - BODY_RADIUS_M
        limit_y = self.room.depth_m / 2 - BODY_RADIUS_M
        x_m = self.x_m + self.speed_mps * math.cos(middle_rad) * STEP_S
        y_m = self.y_m + self.speed_mps * math.sin(middle_rad) * STEP_S
        self.x_m = max(-limit_x, min(limit_x, x_m))
        self.y_m = max(-limit_y, min(limit_y, y_m))

    def _wheel(self, name: str, speed_mps: float, output: float, drive: Drive) -> float:
        if name in self.jammed:
            return 0.0
        target_mps = output * MOTOR_MAX_MPS if drive == "drive" else 0.0
        decay = math.exp(-STEP_S / TIME_CONSTANT_S[drive])
        return target_mps + (speed_mps - target_mps) * decay

    def distances(self) -> dict[str, float]:
        """センサーから壁までの、ずれのない距離。"""
        cos, sin = math.cos(self.heading_rad), math.sin(self.heading_rad)
        result = {}
        for name, forward_m, side_m, angle in (
            ("front_left", BODY_RADIUS_M, RANGE_SIDE_M, 0.0),
            ("front_right", BODY_RADIUS_M, -RANGE_SIDE_M, 0.0),
            ("rear", -BODY_RADIUS_M, 0.0, math.pi),
        ):
            x_m = self.x_m + forward_m * cos - side_m * sin
            y_m = self.y_m + forward_m * sin + side_m * cos
            distance = self.room.distance_to_wall(x_m, y_m, self.heading_rad + angle)
            result[name] = max(0.0, distance)
        return result

    def encoder_edges(self) -> tuple[int, int]:
        per_meter = EDGES_PER_REV / (math.pi * WHEEL_DIAMETER_M)
        return round(self.left_travel_m * per_meter), round(self.right_travel_m * per_meter)

    def accel_mps2(self) -> list[float]:
        tilt = math.radians(self.tilt_deg)
        return [-GRAVITY_MPS2 * math.sin(tilt), 0.0, GRAVITY_MPS2 * math.cos(tilt)]

    def angle_integral_rad(self) -> list[float]:
        return [0.0, math.radians(self.tilt_deg), self.turned_rad]

    def place(self, x_m: float, y_m: float, heading_rad: float) -> None:
        """人が持ち上げて置き直す代わり。車輪の回転数は変わらない。"""
        self.x_m, self.y_m, self.heading_rad = x_m, y_m, heading_rad
