"""アクションの定義と、その検証。決まりは 33-behavior-api.md の「定義の検証」。"""

from collections.abc import Sequence
from itertools import pairwise
from typing import Annotated, Any, Literal, Self

from pydantic import AfterValidator, Field, ValidationError
from robot_base_common.constants import Action, Head
from robot_base_common.messages import Model, PanDeg, TiltDeg

from ..settings import DriveLimits

type EyePattern = Literal["normal", "happy", "alert", "sleepy", "blink", "off"]
type SoundClip = Literal["beep_ok", "beep_alert", "beep_error", "melody_happy", "melody_sleep"]

# 6.3 - 0.3 のような計算の丸めで、上限ちょうどの傾きを断らないための幅
ROUNDING_DPS = 1e-6


class ActionInvalid(Exception):
    """path は定義の中の場所。message は開発者向けで、場所と理由を含む。"""

    def __init__(self, message: str, path: str | None = None) -> None:
        super().__init__(message)
        self.message = message
        self.path = path


def _without_nul(text: str) -> str:
    # SQLite は NUL までを長さとして数えるので、名前の長さの制約と食い違う
    if "\0" in text:
        raise ValueError("must not contain NUL")
    return text


Time = Annotated[int, Field(ge=0, le=Action.DURATION_MAX_MS, multiple_of=Action.TIME_STEP_MS)]
Id = Annotated[
    str, Field(min_length=1, max_length=Action.ID_MAX_CHARS, pattern=r"^[A-Za-z0-9_-]+$")
]
Text = Annotated[str, Field(min_length=1), AfterValidator(_without_nul)]


class Point(Model):
    t: Time


class PanPoint(Point):
    deg: PanDeg


class TiltPoint(Point):
    deg: TiltDeg


class DrivePoint(Point):
    linear_mps: Annotated[float, Field(ge=-Action.BACKWARD_MAX_MPS, le=Action.LINEAR_MAX_MPS)]
    angular_rps: Annotated[float, Field(ge=-Action.ANGULAR_MAX_RPS, le=Action.ANGULAR_MAX_RPS)]


class EyesPoint(Point):
    pattern: EyePattern


class SoundPoint(Point):
    clip: SoundClip


type Track[P: Point] = Annotated[
    list[P], Field(min_length=1, max_length=Action.MAX_POINTS_PER_TRACK)
]


class Tracks(Model):
    pan: Track[PanPoint] | None = Field(default=None, alias="head.pan")
    tilt: Track[TiltPoint] | None = Field(default=None, alias="head.tilt")
    drive: Track[DrivePoint] | None = None
    eyes: Track[EyesPoint] | None = None
    sound: Track[SoundPoint] | None = None

    def named(self) -> list[tuple[str, Sequence[Point]]]:
        tracks: list[tuple[str, Sequence[Point] | None]] = [
            ("head.pan", self.pan),
            ("head.tilt", self.tilt),
            ("drive", self.drive),
            ("eyes", self.eyes),
            ("sound", self.sound),
        ]
        return [(name, points) for name, points in tracks if points is not None]


class ActionDefinition(Model):
    version: Literal[1] = Field(alias="schema")
    id: Id
    name: Annotated[Text, Field(max_length=Action.NAME_MAX_CHARS)]
    duration_ms: Annotated[int, Field(ge=Action.DURATION_MIN_MS, le=Action.DURATION_MAX_MS)]
    tracks: Tracks

    @classmethod
    def parse(cls, data: Any) -> Self:
        """検証に合格した定義を返す。不合格なら ActionInvalid。"""
        try:
            definition = cls.model_validate(data)
        except ValidationError as error:
            raise _invalid_field(error) from None
        definition._check_times()
        definition._check_slopes()
        definition._check_last_drive()
        return definition

    def dump(self) -> dict[str, Any]:
        return self.model_dump(by_alias=True, exclude_none=True)

    @property
    def moves_head(self) -> bool:
        return self.tracks.pan is not None or self.tracks.tilt is not None

    @property
    def drives(self) -> bool:
        return self.tracks.drive is not None

    def check_limits(self, limits: DriveLimits) -> None:
        """robot.toml の上限を超える定義を断る。遅く走らせると、定義と違う動きになる。"""
        for index, point in enumerate(self.tracks.drive or ()):
            for name, value, limit in (
                ("forward", point.linear_mps, limits.forward_mps),
                ("backward", -point.linear_mps, limits.backward_mps),
                ("angular", abs(point.angular_rps), limits.angular_rps),
            ):
                if value > limit:
                    raise _invalid("drive", index, f"{name} {value:g} exceeds {limit:g} in config")

    def _check_times(self) -> None:
        for track, points in self.tracks.named():
            for index, (previous, point) in enumerate(pairwise(points), 1):
                if point.t <= previous.t:
                    raise _invalid(track, index, f"time {point.t} ms is not after {previous.t}")
            if points[-1].t > self.duration_ms:
                detail = f"time {points[-1].t} ms exceeds the duration {self.duration_ms}"
                raise _invalid(track, len(points) - 1, detail)

    def _check_slopes(self) -> None:
        heads: tuple[tuple[str, Sequence[PanPoint | TiltPoint] | None], ...] = (
            ("head.pan", self.tracks.pan),
            ("head.tilt", self.tracks.tilt),
        )
        for track, points in heads:
            for index, (previous, point) in enumerate(pairwise(points or ()), 1):
                slope_dps = abs(point.deg - previous.deg) * 1000 / (point.t - previous.t)
                if slope_dps > Head.MAX_DPS + ROUNDING_DPS:
                    detail = f"slope {slope_dps:g} deg/s exceeds {Head.MAX_DPS:g}"
                    raise _invalid(track, index, detail)

    def _check_last_drive(self) -> None:
        if self.tracks.drive is None:
            return
        last = self.tracks.drive[-1]
        if last.linear_mps != 0 or last.angular_rps != 0:
            raise _invalid("drive", len(self.tracks.drive) - 1, "the last point must be 0")


def _invalid(track: str, index: int, reason: str) -> ActionInvalid:
    where = f"{track}[{index}]"
    return ActionInvalid(f"{where} {reason}", f"tracks.{where}")


def _invalid_field(error: ValidationError) -> ActionInvalid:
    """最初の1件を、「head.pan[3].deg 理由」の形にする。"""
    first = error.errors(include_url=False, include_input=False, include_context=False)[0]
    where = ""
    for part in first["loc"]:
        where += f"[{part}]" if isinstance(part, int) else f".{part}" if where else str(part)
    return ActionInvalid(f"{where.removeprefix('tracks.')} {first['msg']}".strip(), where or None)
