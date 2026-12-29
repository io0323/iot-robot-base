"""試験で使う、自作のアクションの定義。"""

from typing import Any

from robot_base_common.constants import Action

type Definition = dict[str, Any]


def custom(action_id: str, duration_ms: int, **tracks: Any) -> Definition:
    names = {"pan": "head.pan", "tilt": "head.tilt"}
    return {
        "schema": 1,
        "id": action_id,
        "name": "自作",
        "duration_ms": duration_ms,
        "tracks": {names.get(name, name): points for name, points in tracks.items()},
    }


def driving(action_id: str, duration_ms: int, linear_mps: float) -> Definition:
    """一定の速さで走り、最後に止まる。"""
    return custom(
        action_id,
        duration_ms,
        drive=[
            {"t": 0, "linear_mps": linear_mps, "angular_rps": 0.0},
            {"t": duration_ms, "linear_mps": 0.0, "angular_rps": 0.0},
        ],
    )


def largest(action_id: str) -> Definition:
    """点の数も、数値の桁数も上限の定義。"""
    times = [150 * i for i in range(Action.MAX_POINTS_PER_TRACK)]
    value = -1.2345678901234567e-100
    drive = [{"t": t, "linear_mps": value, "angular_rps": value} for t in times]
    drive[-1] = {"t": times[-1], "linear_mps": 0.0, "angular_rps": 0.0}
    definition = custom(
        action_id,
        Action.DURATION_MAX_MS,
        pan=[{"t": t, "deg": value} for t in times],
        tilt=[{"t": t, "deg": value} for t in times],
        drive=drive,
        eyes=[{"t": t, "pattern": "normal"} for t in times],
        sound=[{"t": t, "clip": "melody_happy"} for t in times],
    )
    return definition | {"name": "あ" * Action.NAME_MAX_CHARS}
