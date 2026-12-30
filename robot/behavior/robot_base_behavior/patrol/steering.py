"""見えたマーカーへの近づき方と、見えていない間の位置の見積もり。"""

import math
from collections import deque
from dataclasses import dataclass

from robot_base_common.constants import Patrol

from ..vision import Bearing

TURN_GAIN = 1.2
TURN_MAX_RPS = 0.6
FORWARD_GAIN = 0.6
STAND_OFF_M = 0.5
SLOW_BELOW_M = 1.0
FORWARD_MIN_MPS = 0.05
FORWARD_FAR_MPS = 0.30
FORWARD_NEAR_MPS = 0.15
TURN_ONLY_RAD = math.radians(20)
STRAIGHT_RAD = math.radians(1.5)
ARRIVE_RAD = math.radians(Patrol.ARRIVE_BEARING_DEG)
HISTORY = 100


def has_arrived(target: Bearing) -> bool:
    return target.distance_m <= Patrol.ARRIVE_DISTANCE_M and abs(target.bearing_rad) <= ARRIVE_RAD


def steer(target: Bearing, forward_limit_mps: float) -> tuple[float, float]:
    """前進（m/s）と旋回（rad/s）。forward_limit_mps は robot.toml の上限。"""
    bearing, distance = target.bearing_rad, target.distance_m
    turn = 0.0
    if abs(bearing) > STRAIGHT_RAD:
        turn = max(-TURN_MAX_RPS, min(TURN_MAX_RPS, TURN_GAIN * bearing))
    if abs(bearing) > TURN_ONLY_RAD or distance <= Patrol.ARRIVE_DISTANCE_M:
        return 0.0, turn
    highest = FORWARD_FAR_MPS if distance > SLOW_BELOW_M else FORWARD_NEAR_MPS
    speed = FORWARD_GAIN * (distance - STAND_OFF_M) * math.cos(bearing)
    return min(max(speed, FORWARD_MIN_MPS), highest, forward_limit_mps), turn


@dataclass(frozen=True)
class _Pose:
    at_ns: int
    yaw_rad: float
    travel_m: float


class Tracker:
    """撮影した後の車体の動きを足して、今の方位と距離を求める。

    見つけた後に首を戻す間や、撮影から結果が届くまでの間も、古い方位へ進まないようにする。
    """

    def __init__(self) -> None:
        self._poses: deque[_Pose] = deque(maxlen=HISTORY)

    def move(self, now_ns: int, speed_mps: float | None, yaw_deg: float | None) -> None:
        last = self._poses[-1] if self._poses else None
        yaw_rad = math.radians(yaw_deg) if yaw_deg is not None else last.yaw_rad if last else 0.0
        travel_m = 0.0
        if last is not None:
            travel_m = last.travel_m + (speed_mps or 0.0) * (now_ns - last.at_ns) / 1e9
        self._poses.append(_Pose(now_ns, yaw_rad, travel_m))

    def turned_rad(self, since_ns: int) -> float:
        """since_ns から今までに、左へ回った角度（±180度の範囲）。"""
        if not self._poses:
            return 0.0
        return math.remainder(self._poses[-1].yaw_rad - self._at(since_ns).yaw_rad, math.tau)

    def now(self, seen: Bearing, at_ns: int) -> Bearing:
        if not self._poses:
            return seen
        moved_m = self._poses[-1].travel_m - self._at(at_ns).travel_m
        ahead_m = seen.distance_m * math.cos(seen.bearing_rad) - moved_m
        side_m = seen.distance_m * math.sin(seen.bearing_rad)
        angle = math.atan2(side_m, ahead_m) - self.turned_rad(at_ns)
        return Bearing(math.remainder(angle, math.tau), math.hypot(ahead_m, side_m))

    def _at(self, at_ns: int) -> _Pose:
        return min(self._poses, key=lambda pose: abs(pose.at_ns - at_ns))
