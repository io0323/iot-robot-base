"""robot.toml のうち、カメラ、目、音の設定。"""

import logging
import tomllib
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated

from pydantic import BaseModel, ConfigDict, Field, ValidationError
from robot_base_common.messages import describe

logger = logging.getLogger(__name__)

# 8個を全部白で光らせても、5 V の系統と目に負担をかけない明るさ（仮の値）
MAX_BRIGHTNESS = 0.25


class _Section(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", allow_inf_nan=False, frozen=True)


class CameraSettings(_Section):
    exposure_max_us: Annotated[int, Field(ge=100, le=33_000)]
    # ピントの位置。1 ÷ 距離（m）
    lens_position: Annotated[float, Field(ge=0, le=15)]
    rotate_180: bool


class EyesSettings(_Section):
    brightness: Annotated[float, Field(gt=0, le=MAX_BRIGHTNESS)]


class SoundSettings(_Section):
    device: Annotated[str, Field(min_length=1)]
    volume: Annotated[float, Field(gt=0, le=1)]


@dataclass(frozen=True)
class Devices:
    """None なら、その部品だけを使わない。"""

    camera: CameraSettings | None
    eyes: EyesSettings | None
    sound: SoundSettings | None


def load(path: Path) -> Devices:
    """誤りがあっても起動を止めない。操縦と緊急停止は、これらがなくても使える。"""
    try:
        table = tomllib.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, tomllib.TOMLDecodeError) as error:
        logger.error("devices.unreadable", extra={"detail": repr(error)})
        table = {}

    def section[S: _Section](name: str, model: type[S]) -> S | None:
        try:
            return model.model_validate(table.get(name))
        except ValidationError as error:
            logger.error("devices.invalid", extra={"section": name, "detail": describe(error)})
            return None

    return Devices(
        section("camera", CameraSettings),
        section("eyes", EyesSettings),
        section("sound", SoundSettings),
    )
