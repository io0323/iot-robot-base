"""故障のコマンド。"""

import math
from collections.abc import Callable
from dataclasses import dataclass
from typing import Literal, get_args

from .world import CLIFFS, RANGES, WHEELS

type ProcessName = Literal["motiond", "behavior", "api"]
PROCESSES: tuple[str, ...] = get_args(ProcessName.__value__)


class FaultError(ValueError):
    pass


@dataclass(frozen=True)
class NetDrop:
    """アプリとの接続をすべて切る。"""


@dataclass(frozen=True)
class ProcessFault:
    action: Literal["stop", "kill"]
    process: str


@dataclass(frozen=True)
class WorldFault:
    """仮想の部屋の中で起こす故障。"""

    name: str
    value: str | float | None = None


type Fault = NetDrop | ProcessFault | WorldFault


def _one_of(names: tuple[str, ...]) -> Callable[[str], str]:
    def convert(text: str) -> str:
        if text not in names:
            raise ValueError(text)
        return text

    return convert


def _number(minimum: float, maximum: float) -> Callable[[str], float]:
    def convert(text: str) -> float:
        value = float(text)
        if not (math.isfinite(value) and minimum <= value <= maximum):
            raise ValueError(text)
        return value

    return convert


_WITH_VALUE: dict[str, Callable[[str], str | float]] = {
    "cliff.set": _one_of(CLIFFS),
    "tilt.set": _number(-180, 180),
    "range.fault": _one_of(RANGES),
    "wheel.jam": _one_of(WHEELS),
    "battery.set": _number(0, 20),
}
_WITHOUT_VALUE = ("cliff.clear", "range.clear", "wheel.free", "power.cut", "power.restore")


def parse(command: str) -> Fault:
    match command.split():
        case ["net.drop"]:
            return NetDrop()
        case ["proc.stop", name] if name in PROCESSES:
            return ProcessFault("stop", name)
        case ["proc.kill", name] if name in PROCESSES:
            return ProcessFault("kill", name)
        case [name] if name in _WITHOUT_VALUE:
            return WorldFault(name)
        case [name, text] if name in _WITH_VALUE:
            try:
                return WorldFault(name, _WITH_VALUE[name](text))
            except ValueError as error:
                raise FaultError(f"invalid value: {command}") from error
    raise FaultError(f"unknown fault: {command}")
