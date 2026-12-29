"""故障のコマンド。P1 で使えるのは、通信断とプロセスの停止だけ。"""

from dataclasses import dataclass
from typing import Literal, get_args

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


type Fault = NetDrop | ProcessFault


def parse(command: str) -> Fault:
    match command.split():
        case ["net.drop"]:
            return NetDrop()
        case ["proc.stop", name] if name in PROCESSES:
            return ProcessFault("stop", name)
        case ["proc.kill", name] if name in PROCESSES:
            return ProcessFault("kill", name)
    raise FaultError(f"unknown fault: {command}")
