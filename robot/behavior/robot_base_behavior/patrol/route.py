"""巡回の設定。保存する前と、巡回を始める前に検証する。"""

from collections import Counter
from typing import Annotated, Any, Self

from pydantic import Field, ValidationError
from robot_base_common.constants import Action, Patrol
from robot_base_common.framing import Message
from robot_base_common.messages import Model

from ..action.definition import Text

MarkerId = Annotated[int, Field(ge=Patrol.MARKER_ID_MIN, le=Patrol.MARKER_ID_MAX)]
Name = Annotated[Text, Field(max_length=Patrol.NAME_MAX_CHARS)]
Id = Annotated[Text, Field(max_length=Action.ID_MAX_CHARS)]


class RouteInvalid(ValueError):
    def __init__(self, message: str, path: str) -> None:
        super().__init__(message)
        self.message = message
        self.path = path


class Home(Model):
    name: Name
    marker_id: MarkerId


class Waypoint(Model):
    id: Id
    name: Name
    marker_id: MarkerId
    temp_min: float | None
    temp_max: float | None
    humid_min: float | None
    humid_max: float | None
    warn_action_id: Id

    def is_abnormal(self, temp_c: float | None, humid_pct: float | None) -> bool:
        """測れなかった値は、異常と判定しない。"""
        return _outside(temp_c, self.temp_min, self.temp_max) or _outside(
            humid_pct, self.humid_min, self.humid_max
        )


def _outside(value: float | None, low: float | None, high: float | None) -> bool:
    if value is None:
        return False
    return (low is not None and value < low) or (high is not None and value > high)


class Route(Model):
    revision: Annotated[int, Field(ge=0)]
    home: Home | None
    waypoints: Annotated[list[Waypoint], Field(max_length=Patrol.MAX_WAYPOINTS)]

    @classmethod
    def parse(cls, value: Any) -> Self:
        try:
            route = cls.model_validate(value)
        except ValidationError as error:
            # 入力の値を含めずに、最初の1か所だけを返す
            first = error.errors(include_url=False, include_input=False, include_context=False)[0]
            raise RouteInvalid(first["msg"], _path(first["loc"])) from None
        route._check()
        return route

    def _check(self) -> None:
        for name in ("id", "marker_id"):
            values = [getattr(waypoint, name) for waypoint in self.waypoints]
            if name == "marker_id" and self.home is not None:
                # 出発点と地点を見分けられなくなる
                values.append(self.home.marker_id)
            counts = Counter(values)
            for index, waypoint in enumerate(self.waypoints):
                if counts[getattr(waypoint, name)] > 1:
                    raise RouteInvalid(f"{name} is used twice", f"waypoints[{index}].{name}")
        for index, waypoint in enumerate(self.waypoints):
            for low, high in (("temp_min", "temp_max"), ("humid_min", "humid_max")):
                lowest, highest = getattr(waypoint, low), getattr(waypoint, high)
                if lowest is not None and highest is not None and lowest > highest:
                    raise RouteInvalid(f"{low} is above {high}", f"waypoints[{index}].{low}")

    @property
    def is_complete(self) -> bool:
        return self.home is not None and bool(self.waypoints)

    def dump(self) -> Message:
        return self.model_dump()


def _path(location: tuple[int | str, ...]) -> str:
    path = ""
    for part in location:
        path += f"[{part}]" if isinstance(part, int) else f".{part}" if path else part
    return path
