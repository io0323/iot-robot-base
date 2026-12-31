"""仮想の部屋。2輪の動き、モーターの遅れ、センサーの値を計算する。

現在時刻を読まず、進める時間を引数で受け取るので、同じ入力から同じ結果になる。
"""

import math
from dataclasses import dataclass, field
from typing import Literal

from .scene import Segment, box

STEP_S = 0.005
MOTOR_MAX_MPS = 0.70
TRACK_M = 0.150
# robot/deploy/robot.toml と同じ値。ずれると試験が不合格になる
WHEEL_DIAMETER_M = 0.070
EDGES_PER_REV = 1204
BODY_RADIUS_M = 0.12
RANGE_MAX_M = 2.0
# 前の2個は、車体の前端の左右に、正面へ向けて付ける
RANGE_SIDE_M = 0.05
GRAVITY_MPS2 = 9.80665

type Drive = Literal["drive", "brake", "coast"]
# 駆動は設計書の値。短絡ブレーキと惰性は実測していない仮の値で、実機の停止距離の根拠にはしない
TIME_CONSTANT_S: dict[Drive, float] = {"drive": 0.15, "brake": 0.05, "coast": 0.4}


@dataclass
class World:
    # 部屋の壁と、置かれた物
    walls: tuple[Segment, ...] = box(0.0, 0.0, 4.0, 3.0)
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

        x_m = self.x_m + self.speed_mps * math.cos(middle_rad) * STEP_S
        y_m = self.y_m + self.speed_mps * math.sin(middle_rad) * STEP_S
        for wall in self.walls:
            # 物に触れたら、触れる位置まで押し戻す。車輪は空転する
            wall_x, wall_y = wall.nearest(x_m, y_m)
            distance = math.hypot(x_m - wall_x, y_m - wall_y)
            if 0 < distance < BODY_RADIUS_M:
                x_m = wall_x + (x_m - wall_x) * BODY_RADIUS_M / distance
                y_m = wall_y + (y_m - wall_y) * BODY_RADIUS_M / distance
        self.x_m, self.y_m = x_m, y_m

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
            result[name] = self.distance_to_wall(x_m, y_m, self.heading_rad + angle)
        return result

    def distance_to_wall(self, x_m: float, y_m: float, angle_rad: float) -> float:
        cos, sin = math.cos(angle_rad), math.sin(angle_rad)
        return min(wall.hit(x_m, y_m, cos, sin) for wall in self.walls)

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
