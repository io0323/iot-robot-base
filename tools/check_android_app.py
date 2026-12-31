"""公開用の Android アプリに、開発用の機能が入っていないことを調べる。"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

# 開発用の入力欄の文。app/androidApp/src/debug にだけある
PASTE_LABEL = "開発用：QRコードの文字列"
# 10.0.2.2 と 127.0.0.1 への接続は、この引数だけで決まる
ADDRESS_RULE = "Lcom/io/iot/robot/base/domain/pairing/HomeAddress;.<init>:(Z)V"
PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_LOCAL_NETWORK",
    "android.permission.CAMERA",
    "android.permission.VIBRATE",
    # AndroidX の部品が、つながっているかを調べるために足す
    "android.permission.ACCESS_NETWORK_STATE",
}
# AndroidX が自分のアプリの中だけで使う許可
OWN_PERMISSION = "com.io.iot.robot.base."


def tool(name: str) -> Path:
    folders = Path(os.environ["ANDROID_HOME"], "build-tools").iterdir()
    found = [folder / name for folder in folders if (folder / name).exists()]
    if not found:
        raise FileNotFoundError(f"Android SDK に {name} がない")
    return max(found, key=lambda path: [int(n) for n in re.findall(r"\d+", path.parent.name)])


def output(*command: str | Path) -> str:
    return subprocess.run(  # noqa: S603
        command, check=True, capture_output=True, text=True, errors="replace"
    ).stdout


def dex_files(app: Path) -> dict[str, bytes]:
    with zipfile.ZipFile(app) as archive:
        return {name: archive.read(name) for name in archive.namelist() if name.endswith(".dex")}


def address_flags(disassembly: str) -> list[bool | None]:
    """HomeAddress を作る所ごとの、開発用のアドレスを許すかの値。定数と読めなければ None。"""
    flags: list[bool | None] = []
    registers: dict[str, bool] = {}
    for line in disassembly.splitlines():
        if re.search(r"^\s+name\s+:", line):
            registers = {}
        elif found := re.search(r"\|[0-9a-f]+: const/4 (v\d+), #int (-?\d+)", line):
            registers[found[1]] = found[2] != "0"
        elif ADDRESS_RULE in line and (used := re.search(r"\{v\d+, (v\d+)\}", line)):
            flags.append(registers.get(used[1]))
    return flags


def problems(name: str, *, release: bool, badging: str, dex: bytes, code: str) -> list[str]:
    found = []
    # デバッグ版で見つからなければ、調べ方が合っていない
    if (PASTE_LABEL.encode() in dex) == release:
        found.append("開発用の入力欄がある" if release else "開発用の入力欄がない（調べ方が古い）")
    if ("application-debuggable" in badging) == release:
        found.append("デバッグできる" if release else "デバッグの印がない（調べ方が古い）")
    flags = address_flags(code)
    if not flags or any(flag is not (not release) for flag in flags):
        found.append(f"開発用のアドレスの扱いが違う {flags}")
    granted = set(re.findall(r"uses-permission: name='([^']+)'", badging))
    permissions = {p for p in granted if not p.startswith(OWN_PERMISSION)}
    if permissions != PERMISSIONS:
        found.append(f"求める許可が違う {sorted(permissions ^ PERMISSIONS)}")
    return [f"{name}：{problem}" for problem in found]


def inspect(app: Path, folder: Path, *, release: bool) -> list[str]:
    files = dex_files(app)
    rule = ADDRESS_RULE.partition(";")[0].encode()
    code = []
    # 全部を逆アセンブルすると数 GB になる。この規則に触れるものだけを見る
    for name, data in files.items():
        if rule in data:
            path = folder / f"{app.stem}-{name}"
            path.write_bytes(data)
            code.append(output(tool("dexdump"), "-d", path))
            path.unlink()
    badging = output(tool("aapt2"), "dump", "badging", app)
    return problems(
        app.stem,
        release=release,
        badging=badging,
        dex=b"".join(files.values()),
        code="\n".join(code),
    )


def main() -> int:
    debug, release = Path(sys.argv[1]), Path(sys.argv[2])
    found = [
        *inspect(debug, debug.parent, release=False),
        *inspect(release, release.parent, release=True),
    ]
    for problem in found:
        print(problem, file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
