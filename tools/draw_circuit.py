"""回路図（hardware/circuit.svg）の元。直したら `python tools/draw_circuit.py` で作り直す。"""

from __future__ import annotations

import sys
from html import escape
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TARGET = ROOT / "hardware" / "circuit.svg"
WIDTH, HEIGHT = 1500, 1385
# 1章の下に続く章を下げる量
LOWER = 95

POWER, LOGIC, SIGNAL, WARN = "#b3261e", "#1b6e3c", "#1f4e9c", "#a15c00"
Point = tuple[float, float]


class Drawing:
    def __init__(self) -> None:
        self.parts: list[str] = []

    def text(self, x: float, y: float, value: str, **options: str) -> None:
        size = options.get("size", "15")
        anchor = options.get("anchor", "start")
        color = options.get("color", "#1c1c1c")
        weight = options.get("weight", "400")
        self.parts.append(
            f'<text x="{x:g}" y="{y:g}" font-size="{size}" text-anchor="{anchor}" '
            f'fill="{color}" font-weight="{weight}">{escape(value)}</text>'
        )

    def section(self, y: float, title: str) -> None:
        self.text(30, y, title, size="21", weight="700")

    def box(self, x: float, y: float, w: float, h: float, *lines: str, dash: bool = False) -> None:
        style = ' stroke-dasharray="6 4"' if dash else ""
        self.parts.append(
            f'<rect x="{x:g}" y="{y:g}" width="{w:g}" height="{h:g}" rx="5" fill="#ffffff" '
            f'stroke="#333333" stroke-width="1.6"{style}/>'
        )
        top = y + h / 2 - (len(lines) - 1) * 9.5 + 5
        for i, line in enumerate(lines):
            weight = "700" if i == 0 else "400"
            size = "15" if i == 0 else "13"
            self.text(x + w / 2, top + i * 19, line, anchor="middle", weight=weight, size=size)

    def wire(self, color: str, *points: Point, arrow: bool = False) -> None:
        path = " ".join(f"{x:g},{y:g}" for x, y in points)
        end = ' marker-end="url(#arrow)"' if arrow else ""
        self.parts.append(
            f'<polyline points="{path}" fill="none" stroke="{color}" stroke-width="2.2"{end}/>'
        )

    def dot(self, x: float, y: float, color: str) -> None:
        self.parts.append(f'<circle cx="{x:g}" cy="{y:g}" r="4.5" fill="{color}"/>')

    def resistor(self, x: float, y: float, label: str, color: str) -> None:
        """縦の抵抗。上の端が (x, y)、下の端が (x, y + 50)。"""
        self.wire(color, (x, y), (x, y + 8))
        self.parts.append(
            f'<rect x="{x - 7:g}" y="{y + 8:g}" width="14" height="34" fill="#ffffff" '
            f'stroke="#333333" stroke-width="1.6"/>'
        )
        self.wire(color, (x, y + 42), (x, y + 50))
        self.text(x + 13, y + 30, label, size="13")

    def capacitor(self, x: float, y: float, label: str, color: str) -> None:
        """縦のコンデンサー。上の端が (x, y)、下の端が (x, y + 50)。"""
        self.wire(color, (x, y), (x, y + 21))
        self.wire("#333333", (x - 13, y + 21), (x + 13, y + 21))
        self.wire("#333333", (x - 13, y + 29), (x + 13, y + 29))
        self.wire(color, (x, y + 29), (x, y + 50))
        self.text(x + 18, y + 30, label, size="13")

    def ground(self, x: float, y: float) -> None:
        for i, half in enumerate((12, 8, 4)):
            self.wire("#333333", (x - half, y + 5 * i), (x + half, y + 5 * i))
        self.text(x + 16, y + 11, "GND", size="12")

    def contact(self, x: float, y: float, label: str, color: str = POWER) -> None:
        """横の b 接点。左の端が (x, y)、右の端が (x + 70, y)。押すと開く。"""
        self.wire(color, (x, y), (x + 15, y))
        self.dot(x + 15, y, color)
        self.wire(color, (x + 15, y), (x + 57, y - 5))
        self.dot(x + 55, y, color)
        self.wire(color, (x + 55, y), (x + 70, y))
        self.text(x + 35, y - 16, label, size="13", anchor="middle")


def _power(d: Drawing) -> None:
    d.section(85, "1. 電源と非常停止")
    d.box(30, 190, 130, 60, "電池", "2本直列 6.4〜8.4 V")
    d.wire(POWER, (160, 220), (190, 220))
    d.box(190, 195, 110, 50, "ヒューズ", "値は未定")
    d.wire(POWER, (300, 220), (330, 220))
    d.box(330, 195, 120, 50, "主電源", "DC 10 A 以上")
    d.wire(POWER, (450, 220), (500, 220))
    d.dot(500, 220, POWER)
    d.wire(POWER, (500, 130), (500, 340))

    d.wire(POWER, (500, 130), (560, 130), arrow=True)
    d.box(560, 105, 170, 50, "D36V50F5", "5 V、非常停止で切れない")
    d.wire(LOGIC, (730, 130), (1180, 130), arrow=True)
    d.box(1180, 105, 280, 50, "Raspberry Pi 4", "端子 2、4（5 V）。3.3 V を配る")

    d.wire(POWER, (500, 220), (560, 220), arrow=True)
    d.box(560, 195, 130, 50, "INA219 0x41", "電圧と電流")
    d.wire(POWER, (690, 220), (730, 220))
    d.contact(730, 220, "非常停止 接点1（b）")
    d.wire(POWER, (800, 220), (1180, 220), arrow=True)
    d.dot(880, 220, POWER)
    d.capacitor(880, 220, "470 µF 以上", POWER)
    d.ground(880, 270)
    d.box(1180, 195, 280, 50, "TB6612FNG の VM", "左右のモーター")

    d.wire(POWER, (500, 340), (730, 340))
    d.contact(730, 340, "非常停止 接点2（b）")
    d.wire(POWER, (800, 340), (870, 340), arrow=True)
    d.box(870, 320, 130, 45, "D36V50F5", "5 V、2個目")
    d.wire(LOGIC, (1000, 350), (1180, 350), arrow=True)
    d.box(1180, 325, 280, 50, "PCA9685 の V+", "首のサーボ2個")
    d.text(560, 435, "3.3 V（Pi の端子 17）", size="13", color=LOGIC)
    d.wire(LOGIC, (700, 430), (730, 430))
    d.contact(730, 430, "非常停止 接点3（b）", LOGIC)
    d.wire(SIGNAL, (800, 430), (1180, 430), arrow=True)
    d.text(1190, 435, "GPIO 7（押すと Low）", size="13", color=SIGNAL)
    d.dot(960, 430, SIGNAL)
    d.resistor(960, 430, "560 Ω", SIGNAL)
    d.ground(960, 480)
    d.text(
        30, 480, "押すと、3つの接点が一緒に開く。VM が切れなくても、接点3で押したことが分かる。",
        size="14", color=WARN,
    )  # fmt: skip


def _watchdog(d: Drawing) -> None:
    d.section(440, "2. 監視回路と、モーターの制御")
    d.box(30, 520, 210, 270, "Raspberry Pi 4", "3.3 V の信号", "", "motiond だけが動かす")
    d.wire(SIGNAL, (240, 560), (520, 560), arrow=True)
    d.text(250, 552, "GPIO 4 心拍（25 Hz の方形波）", size="13", color=SIGNAL)
    d.dot(440, 560, SIGNAL)
    d.resistor(440, 560, "4.7 kΩ", SIGNAL)
    d.ground(440, 610)
    d.box(520, 520, 230, 170, "CD74HC123E", "VCC 3.3 V、1A は GND", "1R は 3.3 V", "TI の品に限る")
    d.text(528, 565, "1B", size="12")
    d.wire(LOGIC, (590, 470), (590, 520))
    d.text(600, 487, "3.3 V", size="13", color=LOGIC)
    d.wire(LOGIC, (860, 470), (860, 480))
    d.text(872, 480, "3.3 V", size="13", color=LOGIC)
    d.resistor(860, 480, "300 kΩ ±1%", LOGIC)
    d.dot(860, 530, SIGNAL)
    d.wire(SIGNAL, (750, 540), (800, 540), (800, 530), (860, 530))
    d.text(690, 545, "1RxCx", size="12")
    d.capacitor(860, 530, "1 µF ±5%（フィルム）", SIGNAL)
    d.wire(SIGNAL, (860, 580), (750, 580))
    d.text(716, 585, "1Cx", size="12")
    d.wire(SIGNAL, (750, 650), (1130, 650), arrow=True)
    d.text(725, 655, "1Q", size="12")
    d.text(890, 640, "STBY", size="13", color=SIGNAL)
    d.dot(960, 650, SIGNAL)
    d.resistor(960, 650, "10 kΩ", SIGNAL)
    d.ground(960, 700)
    d.box(1130, 520, 330, 270, "TB6612FNG", "VCC 3.3 V", "基板の J1 はつながない", "VM は接点1の後")
    d.wire(SIGNAL, (240, 745), (1130, 745), arrow=True)
    d.text(250, 737, "GPIO 12、13 PWM 20 kHz", size="13", color=SIGNAL)
    d.wire(SIGNAL, (240, 775), (1130, 775), arrow=True)
    d.text(250, 767, "GPIO 5、6、16、26 方向", size="13", color=SIGNAL)
    d.text(
        30, 820,
        "心拍が止まると、計算では 120〜170 ms で STBY が Low になり、"
        "モーターは惰性になる（実測は H-01）。",
        size="14", color=WARN,
    )  # fmt: skip


def _inputs(d: Drawing) -> None:
    d.section(875, "3. 段差とエンコーダー")
    d.box(30, 905, 220, 80, "TCRT5000 と LM393 ×4", "電源 3.3 V", "床あり Low、段差 High")
    d.wire(LOGIC, (330, 895), (330, 905))
    d.text(342, 902, "3.3 V（Pi の内蔵）", size="13", color=LOGIC)
    d.resistor(330, 905, "18〜73 kΩ", LOGIC)
    d.wire(SIGNAL, (250, 955), (560, 955), arrow=True)
    d.dot(330, 955, SIGNAL)
    d.text(568, 960, "GPIO 24、25、9、8。断線すると High（段差あり）", size="13", color=SIGNAL)
    d.box(30, 1005, 220, 60, "エンコーダー ×2", "電源は必ず 3.3 V")
    d.wire(SIGNAL, (250, 1035), (560, 1035), arrow=True)
    d.text(568, 1040, "GPIO 17、27（左）、22、23（右）", size="13", color=SIGNAL)


def _bus(d: Drawing) -> None:
    d.section(1115, "4. I2C と、信号の電圧の変換")
    d.box(30, 1140, 170, 60, "Raspberry Pi 4", "GPIO 2、3")
    d.wire(SIGNAL, (200, 1170), (880, 1170))
    names = (
        ("PCA9685", "0x40"),
        ("SHT31", "0x44"),
        ("ICM-42688-P", "0x68"),
        ("VL53L1X ×3", "0x30〜0x32"),
    )
    for i, (name, address) in enumerate(names):
        x = 240 + i * 165
        d.dot(x + 70, 1170, SIGNAL)
        d.wire(SIGNAL, (x + 70, 1170), (x + 70, 1205))
        d.box(x, 1205, 140, 50, name, address)
    d.wire(SIGNAL, (310, 1255), (310, 1275), (805, 1275), (805, 1255), arrow=True)
    d.text(420, 1270, "PCA9685 の 4、5、6 → XSHUT（3.3 V）", size="13", color=SIGNAL)
    d.box(960, 1140, 120, 60, "GPIO 10", "3.3 V")
    d.wire(SIGNAL, (1080, 1170), (1130, 1170), arrow=True)
    d.box(1130, 1140, 150, 60, "74AHCT125", "電源 5 V")
    d.wire(POWER, (1280, 1170), (1330, 1170), arrow=True)
    d.box(1330, 1140, 130, 60, "WS2812B ×8", "5 V の信号")


def draw() -> str:
    drawing = Drawing()
    drawing.text(
        30,
        40,
        "iot-robot-base 回路図（机上の設計。組み立てと実測は未実施）",
        size="24",
        weight="700",
    )
    for x, color, label in (
        (1010, POWER, "電池、5 V の信号"), (1190, LOGIC, "5 V、3.3 V の電源"),
        (1370, SIGNAL, "信号"),
    ):  # fmt: skip
        drawing.wire(color, (x, 34), (x + 28, 34))
        drawing.text(x + 34, 39, label, size="13")
    _power(drawing)
    drawing.parts.append(f'<g transform="translate(0,{LOWER})">')
    for part in (_watchdog, _inputs, _bus):
        part(drawing)
    drawing.parts.append("</g>")
    return "\n".join(
        [
            f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {WIDTH} {HEIGHT}" '
            "font-family=\"'Hiragino Sans', 'Noto Sans CJK JP', 'Yu Gothic', sans-serif\">",
            "<title>iot-robot-base 回路図</title>",
            '<defs><marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" '
            'markerHeight="6" orient="auto"><path d="M0,0 L10,5 L0,10 z" fill="#333333"/>'
            "</marker></defs>",
            f'<rect width="{WIDTH}" height="{HEIGHT}" fill="#ffffff"/>',
            *drawing.parts,
            "</svg>",
            "",
        ]
    )


def main() -> int:
    TARGET.write_text(draw(), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
