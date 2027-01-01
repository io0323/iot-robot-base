import os
import stat
import tomllib
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

from robot_base_common.constants import Drive, Protocol

VERSION = "0.9.0"
DISPLAY_NAME = "ミマワリ"
MIN_SECRET_CHARS = 32


class SettingsError(Exception):
    pass


@dataclass(frozen=True)
class Settings:
    runtime_dir: Path
    robot_id: str
    max_linear_mps: float
    data_dir: Path
    # 例外の表示やログに値が出ないようにする
    dev_token: str | None = field(default=None, repr=False)
    # なければ、ペアリングを受け付けない
    pairing_secret: str | None = field(default=None, repr=False)
    host: str = "0.0.0.0"  # noqa: S104  同じ LAN のアプリから接続する
    port: int = Protocol.PORT


def _read_secret(path: Path, credentials: str | None) -> str:
    try:
        mode = path.stat().st_mode
        # 読めた利用者は誰でも端末を登録できてしまう
        # systemd が渡したものは、ACL でこのサービスの利用者にだけ読ませる。
        # ACL の上限が、グループの権限として見える
        passed = credentials is not None and path.parent == Path(credentials)
        if mode & (stat.S_IRWXO if passed else stat.S_IRWXG | stat.S_IRWXO):
            raise SettingsError(f"{path} must be accessible only by its owner (chmod 600)")
        secret = path.read_text(encoding="utf-8").strip()
    except (OSError, UnicodeDecodeError) as error:
        # UnicodeDecodeError の表示には、ファイルの中身が含まれる
        raise SettingsError(f"cannot read {path}: {type(error).__name__}") from None
    if len(secret) < MIN_SECRET_CHARS:
        raise SettingsError(f"{path} must have at least {MIN_SECRET_CHARS} characters")
    return secret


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

    secret_file = env.get("ROBOT_BASE_PAIRING_SECRET_FILE")
    return Settings(
        runtime_dir=Path(env.get("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base")),
        robot_id=robot_id,
        max_linear_mps=float(max_linear_mps),
        data_dir=Path(env.get("ROBOT_BASE_DATA_DIR", "/var/lib/robot-base")),
        dev_token=dev_token or None,
        pairing_secret=(
            _read_secret(Path(secret_file), env.get("CREDENTIALS_DIRECTORY"))
            if secret_file
            else None
        ),
    )
