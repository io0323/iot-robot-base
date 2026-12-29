import os
import tomllib
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

from robot_base_common.constants import Drive, Protocol

VERSION = "0.1.0"
DISPLAY_NAME = "ミマワリ"


class SettingsError(Exception):
    pass


@dataclass(frozen=True)
class Settings:
    runtime_dir: Path
    robot_id: str
    max_linear_mps: float
    # 例外の表示やログに値が出ないようにする
    dev_token: str | None = field(default=None, repr=False)
    host: str = "0.0.0.0"  # noqa: S104  同じ LAN のアプリから接続する
    port: int = Protocol.PORT


def load(env: Mapping[str, str] = os.environ) -> Settings:
    dev_token = env.get("ROBOT_BASE_DEV_TOKEN")
    if dev_token is not None and env.get("ROBOT_BASE_HAL") != "sim":
        raise SettingsError("ROBOT_BASE_DEV_TOKEN is allowed only with ROBOT_BASE_HAL=sim")

    path = Path(env.get("ROBOT_BASE_CONFIG", "/etc/robot-base/robot.toml"))
    try:
        config = tomllib.loads(path.read_text(encoding="utf-8"))
        robot_id = config["robot"]["id"]
        max_linear_mps = config["limits"]["forward_mps"]
    except (OSError, tomllib.TOMLDecodeError, KeyError, TypeError) as error:
        raise SettingsError(f"cannot read {path}: {error!r}") from error
    if not isinstance(robot_id, str) or not robot_id:
        raise SettingsError("robot.id must be a non-empty string")
    # 上限に丸めず、設定の誤りとして起動を止める
    if type(max_linear_mps) not in (int, float) or not (
        0 < max_linear_mps <= Drive.FORWARD_MAX_MPS
    ):
        raise SettingsError(f"limits.forward_mps must be in (0, {Drive.FORWARD_MAX_MPS}]")

    return Settings(
        runtime_dir=Path(env.get("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base")),
        robot_id=robot_id,
        max_linear_mps=float(max_linear_mps),
        dev_token=dev_token or None,
    )
