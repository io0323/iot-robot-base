"""LED の目。SPI のデータ線で、WS2812 の信号を作る。"""

import importlib
import threading
from collections.abc import Sequence
from typing import Any, Protocol

from .action.definition import EyePattern

# 左右の目に4個ずつ（仮の並び）
LED_COUNT = 8
SPI_HZ = 2_400_000
# 1ビットを SPI の3ビットで表す。416 ns ごとなので、0 は 0.42 µs、1 は 0.83 µs だけ High になる
_ZERO, _ONE = 0b100, 0b110
# 280 µs より長く Low にすると、LED が色を確定する
RESET = bytes(SPI_HZ * 300 // 1_000_000 // 8 + 1)

type Color = tuple[int, int, int]
type Step = tuple[
    float | None, tuple[Color, ...]
]  # 続ける秒数（None は次の指示まで）と、各 LED の色

_BLACK: Color = (0, 0, 0)
_WHITE: Color = (255, 220, 180)


def _all(color: Color) -> tuple[Color, ...]:
    return (color,) * LED_COUNT


PATTERNS: dict[EyePattern, tuple[Step, ...]] = {
    "normal": ((None, _all(_WHITE)),),
    "happy": ((None, _all((80, 255, 80))),),
    "alert": ((0.25, _all((255, 0, 0))), (0.25, _all(_BLACK))),
    "sleepy": ((None, _all((20, 20, 80))),),
    "blink": ((2.0, _all(_WHITE)), (0.15, _all(_BLACK))),
    "off": ((None, _all(_BLACK)),),
}


def encode(colors: Sequence[Color], brightness: float) -> bytes:
    bits = 0
    count = 0
    for red, green, blue in colors:
        # WS2812 は、緑、赤、青の順に受け取る
        for value in (green, red, blue):
            dimmed = int(value * brightness)
            for shift in range(7, -1, -1):
                bits = bits << 3 | (_ONE if dimmed >> shift & 1 else _ZERO)
                count += 3
    # 始まりの前を Low にして、前の送信の残りと混ざらないようにする
    return RESET + bits.to_bytes(count // 8, "big") + RESET


class Spi(Protocol):
    def writebytes2(self, data: bytes) -> None: ...


def open_spi() -> Spi:
    device: Any = importlib.import_module("spidev").SpiDev()
    device.open(0, 0)
    device.max_speed_hz = SPI_HZ
    device.mode = 0
    return device  # type: ignore[no-any-return]


class Eyes:
    """点滅は専用のスレッドで続ける。失敗は、次に show を呼んだ側へ伝える。"""

    def __init__(self, spi: Spi, brightness: float) -> None:
        self._spi = spi
        self._brightness = brightness
        self._changed = threading.Condition()
        self._pattern: EyePattern = "off"
        self._error: Exception | None = None
        threading.Thread(target=self._work, name="eyes", daemon=True).start()

    def show(self, pattern: EyePattern) -> None:
        with self._changed:
            self._pattern = pattern
            self._changed.notify_all()
            error, self._error = self._error, None
        if error is not None:
            raise error

    def _work(self) -> None:
        while True:
            pattern = self._pattern
            for seconds, colors in PATTERNS[pattern]:
                try:
                    self._spi.writebytes2(encode(colors, self._brightness))
                except OSError as error:
                    self._error = error
                if self._replaced(pattern, seconds):
                    break

    def _replaced(self, pattern: EyePattern, seconds: float | None) -> bool:
        with self._changed:
            return self._changed.wait_for(lambda: self._pattern != pattern, seconds)
