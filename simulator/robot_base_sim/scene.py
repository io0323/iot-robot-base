"""部屋の形とシナリオ。長さはメートル、角度はラジアン（ファイルの中は度）。"""

import math
import tomllib
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated, Any

from pydantic import BaseModel, ConfigDict, Field, ValidationError
from robot_base_common.constants import Patrol

from .faults import FaultError, WorldFault, parse

SCENARIOS = Path(__file__).parent / "scenarios"
DEFAULT = "default"
BOARD_M = 0.16


@dataclass(frozen=True)
class Segment:
    """床に垂直な壁や板を、上から見た線。"""

    x1_m: float
    y1_m: float
    x2_m: float
    y2_m: float

    def hit(self, x_m: float, y_m: float, cos: float, sin: float) -> float:
        """(cos, sin) の向きへ進んで当たるまでの距離。当たらなければ無限大。"""
        dx, dy = self.x2_m - self.x1_m, self.y2_m - self.y1_m
        cross = cos * dy - sin * dx
        if abs(cross) < 1e-12:
            return math.inf
        ax, ay = self.x1_m - x_m, self.y1_m - y_m
        distance = (ax * dy - ay * dx) / cross
        along = (ax * sin - ay * cos) / cross
        return distance if distance >= 0 and -1e-9 <= along <= 1 + 1e-9 else math.inf

    def nearest(self, x_m: float, y_m: float) -> tuple[float, float]:
        dx, dy = self.x2_m - self.x1_m, self.y2_m - self.y1_m
        along = ((x_m - self.x1_m) * dx + (y_m - self.y1_m) * dy) / (dx * dx + dy * dy)
        along = max(0.0, min(1.0, along))
        return self.x1_m + along * dx, self.y1_m + along * dy


def box(x_m: float, y_m: float, width_m: float, depth_m: float) -> tuple[Segment, ...]:
    left, right = x_m - width_m / 2, x_m + width_m / 2
    bottom, top = y_m - depth_m / 2, y_m + depth_m / 2
    corners = [(left, bottom), (right, bottom), (right, top), (left, top)]
    return tuple(
        Segment(*start, *end) for start, end in zip(corners, corners[1:] + corners[:1], strict=True)
    )


@dataclass(frozen=True)
class Marker:
    marker_id: int
    x_m: float
    y_m: float
    # 印刷した面が向いている方向
    facing_rad: float
    # カメラの高さとの差
    height_m: float


class _Table(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)


class _Room(_Table):
    width_m: Annotated[float, Field(gt=0.5, le=20)]
    depth_m: Annotated[float, Field(gt=0.5, le=20)]


class _Start(_Table):
    x_m: float = 0.0
    y_m: float = 0.0
    heading_deg: float = 0.0


class _Wall(_Table):
    start: tuple[float, float]
    end: tuple[float, float]


class _Marker(_Table):
    id: Annotated[int, Field(ge=Patrol.MARKER_ID_MIN, le=Patrol.MARKER_ID_MAX)]
    x_m: float
    y_m: float
    facing_deg: float
    height_m: Annotated[float, Field(ge=-0.10, le=0.10)] = 0.0
    # 壁から離して置く場合の、後ろの板
    board: bool = False


class _Block(_Table):
    marker: int
    x_m: float
    y_m: float
    size_m: Annotated[float, Field(gt=0, le=1)] = 0.3


class _Climate(_Table):
    x_m: float
    y_m: float
    radius_m: Annotated[float, Field(gt=0)]
    temp_c: float
    humid_pct: float


class _Fault(_Table):
    at_s: Annotated[float, Field(ge=0)]
    command: str


class _File(_Table):
    seed: int
    room: _Room
    start: _Start = _Start()
    walls: list[_Wall] = []
    markers: list[_Marker] = []
    blocks: list[_Block] = []
    climate: list[_Climate] = []
    faults: list[_Fault] = []


class ScenarioError(ValueError):
    pass


@dataclass(frozen=True)
class Scenario:
    seed: int
    walls: tuple[Segment, ...]
    start: tuple[float, float, float]
    markers: tuple[Marker, ...] = ()
    # path.block で現れる物。鍵は、その先にあるマーカーの番号
    blocks: tuple[tuple[int, tuple[Segment, ...]], ...] = ()
    climate: tuple[_Climate, ...] = ()
    faults: tuple[tuple[float, str, WorldFault], ...] = ()


def names() -> list[str]:
    return sorted(path.stem for path in SCENARIOS.glob("*.toml"))


def load(name: str) -> Scenario:
    # 名前からパスを組み立てる前に、ある名前かを確かめる
    if name not in names():
        raise ScenarioError(f"unknown scenario: {name}")
    text = (SCENARIOS / f"{name}.toml").read_text(encoding="utf-8")
    try:
        return build(tomllib.loads(text))
    except (tomllib.TOMLDecodeError, ValidationError, FaultError) as error:
        raise ScenarioError(f"{name}: {error}") from error


def build(table: dict[str, Any]) -> Scenario:
    file = _File.model_validate(table)
    walls = list(box(0.0, 0.0, file.room.width_m, file.room.depth_m))
    walls += [Segment(*wall.start, *wall.end) for wall in file.walls]
    markers = []
    for item in file.markers:
        facing = math.radians(item.facing_deg)
        markers.append(Marker(item.id, item.x_m, item.y_m, facing, item.height_m))
        if item.board:
            side_x, side_y = -math.sin(facing) * BOARD_M / 2, math.cos(facing) * BOARD_M / 2
            walls.append(
                Segment(item.x_m - side_x, item.y_m - side_y, item.x_m + side_x, item.y_m + side_y)
            )
    faults = []
    for fault in file.faults:
        parsed = parse(fault.command)
        if not isinstance(parsed, WorldFault):
            raise FaultError(f"not a fault of the room: {fault.command}")
        faults.append((fault.at_s, fault.command, parsed))
    return Scenario(
        seed=file.seed,
        walls=tuple(walls),
        start=(file.start.x_m, file.start.y_m, math.radians(file.start.heading_deg)),
        markers=tuple(markers),
        blocks=tuple(
            (item.marker, box(item.x_m, item.y_m, item.size_m, item.size_m)) for item in file.blocks
        ),
        climate=tuple(file.climate),
        faults=tuple(sorted(faults, key=lambda item: item[0])),
    )
