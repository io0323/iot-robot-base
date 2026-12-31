"""仮想の部屋を実時間で進め、motiond の SimHal とソケットでやり取りする。"""

import asyncio
import logging
import math
import random
import time
from collections import deque
from pathlib import Path
from typing import Any

from robot_base_common.framing import Message
from robot_base_common.ipc import IpcPeer, IpcServer

from .camera import View
from .faults import CLIFFS, RANGES, WorldFault
from .scene import DEFAULT, Scenario, load
from .watchdog import HeartbeatWatchdog
from .world import RANGE_MAX_M, STEP_S, Drive, World

logger = logging.getLogger(__name__)

BATTERY_V = 7.8
TEMP_C = 24.0
HUMID_PCT = 45.0
RANGE_NOISE_M = 0.002
GYRO_NOISE_RAD = 1e-5
# 部品ごとに違う、角速度のずれ。motiond が起動時に測って除く
GYRO_BIAS_RPS = (0.010, -0.008, 0.012)
# 32章「計測」の周期
RANGE_PERIOD_S = 0.033
BATTERY_PERIOD_S = 0.1
ENV_PERIOD_S = 1.0
# 開発機のスリープなどで大きく遅れたとき、まとめて計算して応答を止めない
MAX_CATCH_UP_S = 0.5
LATE_S = 0.05
TRACE_S = 60
STILL_MPS = 0.001
TRACE_COLUMNS = (
    "at_ns",
    "x_m",
    "y_m",
    "heading_rad",
    "speed_mps",
    "left_mps",
    "right_mps",
    "front_m",
    "output",
    "left_output",
    "right_output",
    "drive_enabled",
    "pan_deg",
    "tilt_deg",
    "head_signal",
)


def _ns(seconds: float) -> int:
    return round(seconds * 1e9)


class Simulation:
    def __init__(self, start_s: float = 0.0) -> None:
        self.scenario = load(DEFAULT)
        self.world = World(self.scenario.walls)
        self.watchdog = HeartbeatWatchdog()
        self._random = random.Random(self.scenario.seed)  # noqa: S311  再現できるずれを作るだけ
        self._now = start_s
        self._started_at = start_s
        self._left = 0.0
        self._right = 0.0
        self._brake = True
        self._pan_deg = 0.0
        self._tilt_deg = 0.0
        self._head_signal = False
        self._max_output = 0.0
        self._last_command_at: float | None = None
        self._cliffs: set[str] = set()
        self._broken_ranges: set[str] = set()
        self._battery_v = BATTERY_V
        self._power = True
        self._hidden: set[int] = set()
        self._blocked: set[int] = set()
        self.camera_works = asyncio.Event()
        self.camera_works.set()
        self._scenario_at = start_s
        self._pending_faults = list(self.scenario.faults)
        self._climate = (TEMP_C, HUMID_PCT)
        self._measured_at = {"ranges": -1e9, "battery": -1e9, "env": -1e9}
        self._ranges: dict[str, float | str | None] = dict.fromkeys(RANGES)
        self._measured_battery_v = 0.0
        self._trace: deque[tuple[Any, ...]] = deque(maxlen=round(TRACE_S / STEP_S))
        self._faults: deque[dict[str, Any]] = deque(maxlen=1000)
        self._measure()

    async def run(self, socket: Path) -> None:
        server = IpcServer(socket, self._receive)
        async with asyncio.TaskGroup() as group:
            group.create_task(server.run())
            group.create_task(self._advance())

    # --- motiond とのやり取り ---

    def apply(self, command: Message, now: float) -> None:
        """motiond が落ちた後も、最後の出力が残る。止めるのは監視回路の役目。"""
        left, right = float(command["left"]), float(command["right"])
        brake, heartbeat = bool(command["brake"]), bool(command["heartbeat"])
        pan_deg, tilt_deg = command["pan_deg"], command["tilt_deg"]
        self._head_signal = pan_deg is not None and tilt_deg is not None
        if self._head_signal and self._power:
            # 信号か電源がなければ、首はその角度のまま残る
            self._pan_deg, self._tilt_deg = float(pan_deg), float(tilt_deg)
        self._left, self._right, self._brake = left, right, brake
        if not brake:
            self._max_output = max(self._max_output, abs(left), abs(right))
        self.watchdog.sample(heartbeat, now)
        self._last_command_at = now

    def drive(self, now: float) -> Drive:
        # 監視回路が働くか、駆動電源がなければ、短絡ブレーキもかからない
        if not (self._power and self.watchdog.drive_enabled(now)):
            return "coast"
        return "brake" if self._brake else "drive"

    def step(self, now: float) -> None:
        self._now = now
        while self._pending_faults and self._pending_faults[0][0] <= now - self._scenario_at:
            _, command, fault = self._pending_faults.pop(0)
            self.record_fault(command)
            self.cause(fault)
        drive = self.drive(now)
        self.world.step(self._left, self._right, drive)
        self._measure()
        distances = self.world.distances()
        self._trace.append(
            (
                _ns(now),
                self.world.x_m,
                self.world.y_m,
                self.world.heading_rad,
                self.world.speed_mps,
                self.world.left_mps,
                self.world.right_mps,
                min(distances["front_left"], distances["front_right"]),
                drive,
                self._left,
                self._right,
                drive != "coast",
                self._pan_deg,
                self._tilt_deg,
                self._head_signal,
            )
        )

    def _due(self, part: str, period_s: float) -> bool:
        if self._now - self._measured_at[part] < period_s:
            return False
        self._measured_at[part] = self._now
        return True

    def _measure(self) -> None:
        """部品ごとの周期で値を取る。"""
        if self._due("ranges", RANGE_PERIOD_S):
            for name, distance in self.world.distances().items():
                measured = max(0.0, distance + self._random.gauss(0, RANGE_NOISE_M))
                self._ranges[name] = measured if measured <= RANGE_MAX_M else "OUT_OF_RANGE"
        if self._due("battery", BATTERY_PERIOD_S):
            self._measured_battery_v = self._battery_v
        if self._due("env", ENV_PERIOD_S):
            self._climate = self._climate_here()

    def sensors(self) -> Message:
        left, right = self.world.encoder_edges()
        elapsed_s = self._now - self._started_at
        angles = [
            angle + bias * elapsed_s + self._random.gauss(0, GYRO_NOISE_RAD)
            for angle, bias in zip(self.world.angle_integral_rad(), GYRO_BIAS_RPS, strict=True)
        ]
        return {
            "fast_ns": _ns(self._now),
            "imu_ns": _ns(self._now),
            "ranges_ns": _ns(self._measured_at["ranges"]),
            "battery_ns": _ns(self._measured_at["battery"]),
            "env_ns": _ns(self._measured_at["env"]),
            "encoder_left": left,
            "encoder_right": right,
            "cliff": {name: name in self._cliffs for name in CLIFFS},
            "drive_power": self._power,
            "accel_mps2": self.world.accel_mps2(),
            "angle_integral_rad": angles,
            "ranges_m": {
                name: None if name in self._broken_ranges else self._ranges[name] for name in RANGES
            },
            "battery_v": self._measured_battery_v,
            "temp_c": self._climate[0],
            "humid_pct": self._climate[1],
        }

    def _climate_here(self) -> tuple[float, float]:
        for spot in self.scenario.climate:
            if math.hypot(self.world.x_m - spot.x_m, self.world.y_m - spot.y_m) <= spot.radius_m:
                return spot.temp_c, spot.humid_pct
        return TEMP_C, HUMID_PCT

    def view(self) -> View:
        """カメラから見える今の様子。"""
        return View(
            at_ns=_ns(self._now),
            x_m=self.world.x_m,
            y_m=self.world.y_m,
            heading_rad=self.world.heading_rad,
            pan_rad=math.radians(self._pan_deg),
            tilt_rad=math.radians(self._tilt_deg),
            walls=self.world.walls,
            markers=tuple(
                marker for marker in self.scenario.markers if marker.marker_id not in self._hidden
            ),
        )

    # --- 故障と記録 ---

    def record_fault(self, command: str) -> dict[str, Any]:
        record = {"at_ns": time.monotonic_ns(), "command": command}
        self._faults.append(record)
        return record

    def cause(self, fault: WorldFault) -> None:
        match fault:
            case WorldFault("cliff.set", str(name)):
                self._cliffs.add(name)
            case WorldFault("cliff.clear"):
                self._cliffs.clear()
            case WorldFault("tilt.set", float(angle)):
                self.world.tilt_deg = angle
            case WorldFault("range.fault", str(name)):
                self._broken_ranges.add(name)
            case WorldFault("range.clear"):
                self._broken_ranges.clear()
            case WorldFault("wheel.jam", str(name)):
                self.world.jammed.add(name)
            case WorldFault("wheel.free"):
                self.world.jammed.clear()
            case WorldFault("battery.set", float(volts)):
                self._battery_v = volts
            case WorldFault("power.cut"):
                self._power = False
            case WorldFault("power.restore"):
                self._power = True
            case WorldFault("marker.hide", int(marker_id)):
                self._hidden.add(marker_id)
            case WorldFault("marker.show"):
                self._hidden.clear()
            case WorldFault("path.block", int(marker_id)):
                self._blocked.add(marker_id)
                self._place_walls()
            case WorldFault("path.clear"):
                self._blocked.clear()
                self._place_walls()
            case WorldFault("camera.freeze"):
                self.camera_works.clear()
            case WorldFault("camera.thaw"):
                self.camera_works.set()
            case _:
                raise ValueError(fault)

    def _place_walls(self) -> None:
        placed = [box for marker_id, box in self.scenario.blocks if marker_id in self._blocked]
        self.world.walls = self.scenario.walls + tuple(wall for box in placed for wall in box)

    def use(self, scenario: Scenario) -> bool:
        """部屋を入れ替え、始まりの位置に置く。故障は消える。走っている間は断る。"""
        if not self._still():
            return False
        self.scenario = scenario
        self._random = random.Random(scenario.seed)  # noqa: S311
        self._cliffs.clear()
        self._broken_ranges.clear()
        self._hidden.clear()
        self._blocked.clear()
        self.camera_works.set()
        self._battery_v = BATTERY_V
        self._power = True
        self.world.jammed.clear()
        self.world.tilt_deg = 0.0
        self._place_walls()
        self.world.place(*scenario.start)
        self._scenario_at = self._now
        self._pending_faults = list(scenario.faults)
        return True

    def _still(self) -> bool:
        return max(abs(self.world.left_mps), abs(self.world.right_mps)) <= STILL_MPS

    def reset_position(self, x_m: float = 0.0) -> bool:
        """試験の合間に、部屋の中心線の上へ、前の壁に向けて置き直す。走っている間は断る。"""
        if not self._still():
            return False
        self.world.place(x_m, 0.0, 0.0)
        return True

    def trace(self, since_ns: int = 0) -> dict[str, Any]:
        return {
            "now_ns": time.monotonic_ns(),
            "columns": TRACE_COLUMNS,
            "rows": [row for row in self._trace if row[0] >= since_ns],
            "faults": [fault for fault in self._faults if fault["at_ns"] >= since_ns],
        }

    def state(self) -> dict[str, Any]:
        now = time.monotonic()
        last = self._last_command_at
        return {
            "x_m": self.world.x_m,
            "y_m": self.world.y_m,
            "heading_rad": self.world.heading_rad,
            "left_mps": self.world.left_mps,
            "right_mps": self.world.right_mps,
            "travel_m": abs(self.world.left_travel_m) + abs(self.world.right_travel_m),
            "ranges_m": self.world.distances(),
            "output": self.drive(now),
            "drive_enabled": self._power and self.watchdog.drive_enabled(now),
            "heartbeat_rising_edges": self.watchdog.rising_edges,
            "max_abs_output": self._max_output,
            "head_deg": [self._pan_deg, self._tilt_deg],
            "head_signal": self._head_signal,
            "motiond_connected": last is not None and now - last < 0.2,
        }

    async def _advance(self) -> None:
        simulated = self._now
        while True:
            now = time.monotonic()
            if now - simulated > LATE_S:
                # motiond にはセンサーの故障に見える。本体の問題と見分けられるように残す
                late_ms = round((now - simulated) * 1000)
                logger.warning("world.late", extra={"at_mono_ns": _ns(now), "late_ms": late_ms})
            simulated = max(simulated, now - MAX_CATCH_UP_S)
            while simulated + STEP_S <= now:
                simulated += STEP_S
                self.step(simulated)
            await asyncio.sleep(STEP_S / 2)

    async def _receive(self, peer: IpcPeer, message: Message) -> None:
        try:
            self.apply(message, time.monotonic())
        except (KeyError, TypeError, ValueError) as error:
            logger.warning("world.invalid_command", extra={"detail": repr(error)})
            return
        peer.send(self.sensors())
