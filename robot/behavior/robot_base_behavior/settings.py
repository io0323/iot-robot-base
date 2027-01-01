import os
import tomllib
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path

from robot_base_common.constants import Drive


class SettingsError(Exception):
    pass


@dataclass(frozen=True)
class DriveLimits:
    """robot.toml の走行の上限。motiond は、これを超えた指令を捨てる。"""

    forward_mps: float
    backward_mps: float
    angular_rps: float


@dataclass(frozen=True)
class Settings:
    runtime_dir: Path
    data_dir: Path
    camera_file: Path
    config_file: Path
    # シミュレーターなら、仮想の部屋につなぐソケット。実機では None
    sim_dir: Path | None
    limits: DriveLimits


def load(env: Mapping[str, str] = os.environ) -> Settings:
    path = Path(env.get("ROBOT_BASE_CONFIG", "/etc/robot-base/robot.toml"))
    try:
        table = tomllib.loads(path.read_text(encoding="utf-8"))["limits"]
        values = {name: table[name] for name in ("forward_mps", "backward_mps", "angular_rps")}
    except (OSError, UnicodeDecodeError, tomllib.TOMLDecodeError, KeyError, TypeError) as error:
        raise SettingsError(f"cannot read {path}: {error!r}") from error
    highest = {
        "forward_mps": Drive.FORWARD_MAX_MPS,
        "backward_mps": Drive.BACKWARD_MAX_MPS,
        "angular_rps": Drive.ANGULAR_MAX_RPS,
    }
    for name, value in values.items():
        # 上限に丸めず、設定の誤りとして起動を止める
        if type(value) not in (int, float) or not 0 < value <= highest[name]:
            raise SettingsError(f"limits.{name} must be in (0, {highest[name]}]")
    return Settings(
        runtime_dir=Path(env.get("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base")),
        data_dir=Path(env.get("ROBOT_BASE_DATA_DIR", "/var/lib/robot-base")),
        camera_file=Path(env.get("ROBOT_BASE_CAMERA_FILE", "/etc/robot-base/camera.json")),
        config_file=path,
        sim_dir=(
            Path(env.get("ROBOT_BASE_SIM_DIR", "/run/robot-base-sim"))
            if env.get("ROBOT_BASE_HAL") == "sim"
            else None
        ),
        limits=DriveLimits(**{name: float(value) for name, value in values.items()}),
    )
