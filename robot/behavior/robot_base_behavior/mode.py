"""動作モード。遷移を行うのは ModeManager だけにする。"""

from robot_base_common.messages import ErrorCode, ModeName


class ModeManager:
    def __init__(self) -> None:
        self._mode: ModeName = "BOOT"

    @property
    def mode(self) -> ModeName:
        return self._mode

    def finish_self_check(self) -> None:
        if self._mode != "BOOT":
            raise RuntimeError(f"self check finished in {self._mode}")
        self._mode = "IDLE"

    def request(self, _type: str) -> ErrorCode | None:
        """P1 では動作モードを始められない。操縦は P2、アクションは P3、巡回は P4 で足す。"""
        return "INVALID_STATE"
