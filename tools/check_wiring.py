"""配線表と、motiond の GPIO の番号、I2C のアドレスが同じかを調べる。"""

from __future__ import annotations

import re
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PINS = Path("robot/motiond/include/robot_base/hal/rpi/pins.hpp")
WIRING = Path("hardware/wiring.md")

# 40ピンの端子の位置
HEADER = {
    2: 3, 3: 5, 4: 7, 14: 8, 15: 10, 17: 11, 18: 12, 27: 13, 22: 15, 23: 16, 24: 18, 10: 19,
    9: 21, 25: 22, 11: 23, 8: 24, 7: 26, 5: 29, 6: 31, 12: 32, 13: 33, 19: 35, 16: 36, 26: 37,
    20: 38, 21: 40,
}  # fmt: skip


def program_numbers(source: str) -> dict[str, int]:
    source = re.sub(r"//[^\n]*", "", source)
    return {
        name: int(value, 0)
        for statement in re.findall(r"constexpr[^;]+;", source)
        for name, value in re.findall(r"\b(k\w+) = (0x[0-9A-Fa-f]+|\d+)", statement)
    }


def _tables(text: str) -> list[dict[str, str]]:
    rows: list[dict[str, str]] = []
    header: list[str] = []
    for line in text.splitlines():
        if not line.startswith("|"):
            header = []
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if not header:
            header = cells
        elif not set("".join(cells)) <= set("- "):
            rows.append(dict(zip(header, cells, strict=True)))
    return rows


def problems(root: Path = ROOT) -> list[str]:
    program = program_numbers((root / PINS).read_text(encoding="utf-8"))
    rows = _tables((root / WIRING).read_text(encoding="utf-8"))
    found: list[str] = []
    wired: dict[str, int] = {}
    lines: Counter[int] = Counter()
    for row in rows:
        if "GPIO" in row:
            gpio = int(row["GPIO"])
            lines[gpio] += 1
            if str(HEADER.get(gpio)) != row["端子"]:
                found.append(f"{row['信号']}: GPIO {gpio} の端子は {HEADER.get(gpio)} 番")
        if "定数" in row:
            name = row["定数"].strip("`")
            value = row.get("GPIO") or row.get("アドレス") or row["チャンネル"]
            if name in wired:
                found.append(f"{name}: 配線表に2回ある")
            wired[name] = int(value, 0)
    found += [f"GPIO {gpio}: 2つの信号に使っている" for gpio, count in lines.items() if count > 1]
    for name in sorted(program.keys() | wired.keys()):
        if program.get(name) != wired.get(name):
            found.append(f"{name}: プログラムは {program.get(name)}、配線表は {wired.get(name)}")
    if not program:
        found.append(f"{PINS}: 番号を読めない")
    return found


def main() -> int:
    found = problems()
    for line in found:
        print(line, file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
