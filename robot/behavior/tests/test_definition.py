"""33章「定義の検証」の表の、すべての決まりの境界。"""

import copy
from pathlib import Path
from typing import Any

import pytest
from robot_base_behavior.action.definition import ActionDefinition, ActionInvalid
from robot_base_behavior.action.interpolate import angle_at, latest_index
from robot_base_behavior.settings import DriveLimits, SettingsError, load

LIMITS = DriveLimits(0.3, 0.15, 1.0)
CONFIG = Path(__file__).parents[2] / "deploy/robot.toml"

type Data = dict[str, Any]


def action(duration_ms: Any = 1000, **tracks: list[Data]) -> Data:
    names = {"pan": "head.pan", "tilt": "head.tilt"}
    found = {names.get(name, name): points for name, points in tracks.items()}
    return {"schema": 1, "id": "x", "name": "x", "duration_ms": duration_ms, "tracks": found}


def head(*points: tuple[Any, Any]) -> list[Data]:
    return [{"t": t, "deg": deg} for t, deg in points]


def drive(*points: tuple[Any, Any, Any]) -> list[Data]:
    return [{"t": t, "linear_mps": v, "angular_rps": w} for t, v, w in points]


def eyes(*points: tuple[int, str]) -> list[Data]:
    return [{"t": t, "pattern": pattern} for t, pattern in points]


def sound(*points: tuple[int, str]) -> list[Data]:
    return [{"t": t, "clip": clip} for t, clip in points]


STOP = (1000, 0, 0)

VALID = {
    "shortest": action(100),
    "longest": action(30000, eyes=eyes((30000, "off"))),
    "name of 1": action() | {"name": "あ"},
    "name of 20": action() | {"name": "あ" * 20},
    "every track": action(
        pan=head((0, 0)),
        tilt=head((0, 0)),
        drive=drive((0, 0, 0)),
        eyes=eyes((0, "normal")),
        sound=sound((0, "beep_ok")),
    ),
    "200 points": action(30000, pan=head(*((50 * i, 0) for i in range(200)))),
    "time at the end": action(pan=head((1000, 0))),
    "pan limits": action(30000, pan=head((0, -80), (30000, 80))),
    "tilt limits": action(30000, tilt=head((0, -20), (30000, 45))),
    "steepest up": action(pan=head((0, 0), (1000, 80)), tilt=head((0, 0), (50, 6))),
    "steepest down": action(pan=head((0, 6), (50, 0))),
    "rounding": action(pan=head((0, -3.3), (50, 2.7))),
    "fastest forward": action(drive=drive((0, 0.2, 0), STOP)),
    "fastest backward": action(drive=drive((0, -0.15, 0), STOP)),
    "fastest turn": action(drive=drive((0, 0, 1.0), (500, 0, -1.0), STOP)),
}

INVALID: dict[str, tuple[Data, str | None, str]] = {
    "too short": (action(99), "duration_ms", "duration_ms"),
    "too long": (action(30001), "duration_ms", "duration_ms"),
    "duration as a fraction": (action(100.5), "duration_ms", "duration_ms"),
    "empty name": (action() | {"name": ""}, "name", "name"),
    "name of 21": (action() | {"name": "あ" * 21}, "name", "name"),
    "name with NUL": (action() | {"name": "a\0"}, "name", "NUL"),
    "empty id": (action() | {"id": ""}, "id", "id"),
    "id of 65": (action() | {"id": "x" * 65}, "id", "64"),
    "id with a slash": (action() | {"id": "a/b"}, "id", "pattern"),
    "id with a line break": (action() | {"id": "nod\n"}, "id", "pattern"),
    "no tracks": ({k: v for k, v in action().items() if k != "tracks"}, "tracks", "tracks"),
    "not an object": ([], None, ""),  # type: ignore[dict-item]
    "201 points": (
        action(30000, pan=head(*((50 * i, 0) for i in range(201)))),
        "tracks.head.pan",
        "200",
    ),
    "no points": (action(pan=[]), "tracks.head.pan", "head.pan"),
    "negative time": (action(pan=head((-50, 0))), "tracks.head.pan[0].t", "head.pan[0].t"),
    "time off the grid": (action(pan=head((0, 0), (51, 0))), "tracks.head.pan[1].t", "50"),
    "time after the end": (
        action(eyes=eyes((0, "off"), (1050, "off"))),
        "tracks.eyes[1]",
        "eyes[1] time 1050 ms exceeds the duration 1000",
    ),
    "same time": (action(sound=sound((0, "beep_ok"), (0, "beep_ok"))), "tracks.sound[1]", "after"),
    "time goes back": (
        action(drive=drive((100, 0, 0), (50, 0, 0))),
        "tracks.drive[1]",
        "drive[1] time 50 ms is not after 100",
    ),
    "pan over": (action(pan=head((0, 80.01))), "tracks.head.pan[0].deg", "80"),
    "pan under": (action(pan=head((0, -80.01))), "tracks.head.pan[0].deg", "80"),
    "tilt over": (action(tilt=head((0, 45.01))), "tracks.head.tilt[0].deg", "45"),
    "tilt under": (action(tilt=head((0, -20.01))), "tracks.head.tilt[0].deg", "20"),
    "angle as text": (action(pan=head((0, "0"))), "tracks.head.pan[0].deg", "number"),
    "angle as bool": (action(pan=head((0, True))), "tracks.head.pan[0].deg", "number"),
    "huge integer": (action(pan=head((0, 10**400))), "tracks.head.pan[0].deg", ""),
    "infinite": (action(pan=head((0, float("inf")))), "tracks.head.pan[0].deg", "finite"),
    "too steep": (
        action(pan=head((0, 0), (500, 0), (600, 0), (700, 18))),
        "tracks.head.pan[3]",
        "head.pan[3] slope 180 deg/s exceeds 120",
    ),
    "a little too steep": (action(tilt=head((0, 6.01), (50, 0))), "tracks.head.tilt[1]", "120"),
    "too fast forward": (action(drive=drive((0, 0.21, 0), STOP)), "tracks.drive[0].linear_mps", ""),
    "too fast backward": (
        action(drive=drive((0, -0.16, 0), STOP)),
        "tracks.drive[0].linear_mps",
        "-0.15",
    ),
    "too fast turn": (action(drive=drive((0, 0, 1.01), STOP)), "tracks.drive[0].angular_rps", ""),
    "too fast turn right": (
        action(drive=drive((0, 0, -1.01), STOP)),
        "tracks.drive[0].angular_rps",
        "",
    ),
    "keeps driving": (action(drive=drive((0, 0.01, 0))), "tracks.drive[0]", "last point"),
    "keeps turning": (action(drive=drive((0, 0, 0), (50, 0, 0.01))), "tracks.drive[1]", "last"),
    "unknown eyes": (action(eyes=eyes((0, "angry"))), "tracks.eyes[0].pattern", "eyes[0]"),
    "unknown sound": (action(sound=sound((0, "bark"))), "tracks.sound[0].clip", "sound[0]"),
    "other schema": (action() | {"schema": 2}, "schema", "schema"),
}


@pytest.mark.parametrize("name", VALID)
def test_accepts_the_limits(name: str) -> None:
    data = VALID[name]
    before = copy.deepcopy(data)
    definition = ActionDefinition.parse(data)
    assert definition.dump() == before
    assert ActionDefinition.parse(definition.dump()) == definition


@pytest.mark.parametrize("name", INVALID)
def test_refuses_with_the_place_and_the_reason(name: str) -> None:
    data, path, reason = INVALID[name]
    with pytest.raises(ActionInvalid) as error:
        ActionDefinition.parse(data)
    assert error.value.path == path
    assert reason in error.value.message


@pytest.mark.parametrize("pattern", ["normal", "happy", "alert", "sleepy", "blink", "off"])
def test_every_eye_pattern(pattern: str) -> None:
    ActionDefinition.parse(action(eyes=eyes((0, pattern))))


@pytest.mark.parametrize(
    "clip", ["beep_ok", "beep_alert", "beep_error", "melody_happy", "melody_sleep"]
)
def test_every_sound(clip: str) -> None:
    ActionDefinition.parse(action(sound=sound((0, clip))))


def test_unknown_fields_are_not_kept() -> None:
    data = action(arm=head((0, 0))) | {"future": 1}
    assert ActionDefinition.parse(data).dump() == action()


def test_limits_of_the_config() -> None:
    definition = ActionDefinition.parse(action(drive=drive((0, 0.2, 1.0), (50, -0.15, -1.0), STOP)))
    definition.check_limits(LIMITS)
    ActionDefinition.parse(action()).check_limits(DriveLimits(0.01, 0.01, 0.01))
    for limits, message in (
        (DriveLimits(0.19, 0.15, 1.0), "drive[0] forward 0.2 exceeds 0.19 in config"),
        (DriveLimits(0.3, 0.14, 1.0), "drive[1] backward 0.15 exceeds 0.14 in config"),
        (DriveLimits(0.3, 0.15, 0.99), "drive[0] angular 1 exceeds 0.99 in config"),
    ):
        with pytest.raises(ActionInvalid) as error:
            definition.check_limits(limits)
        assert error.value.message == message


def test_step_values_change_exactly_at_the_point() -> None:
    points = ActionDefinition.parse(action(pan=head((100, 1), (200, 2)))).tracks.pan
    assert points is not None
    assert [latest_index(points, t) for t in (0, 99.9, 100, 199.9, 200, 900)] == [
        None,
        None,
        0,
        0,
        1,
        1,
    ]
    assert angle_at(points, 150) == 1.5


def test_config_is_read_and_checked(tmp_path: Path) -> None:
    settings = load({"ROBOT_BASE_CONFIG": str(CONFIG), "ROBOT_BASE_DATA_DIR": "/data"})
    assert settings.limits == LIMITS
    assert settings.data_dir == Path("/data")
    path = tmp_path / "robot.toml"
    text = CONFIG.read_text()
    for old, new in (
        ("backward_mps = 0.15", "backward_mps = 0.16"),
        ("backward_mps = 0.15", "backward_mps = 0"),
        ("forward_mps = 0.30", "forward_mps = true"),
        ("angular_rps = 1.00", "angular_rps = nan"),
        ("angular_rps = 1.00", ""),
        ("[limits]", "[other]"),
    ):
        assert old in text
        path.write_text(text.replace(old, new))
        with pytest.raises(SettingsError):
            load({"ROBOT_BASE_CONFIG": str(path)})
    with pytest.raises(SettingsError):
        load({"ROBOT_BASE_CONFIG": str(tmp_path / "missing")})
