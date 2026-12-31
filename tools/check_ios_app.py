"""公開用の iOS アプリに、開発用の機能が入っていないことを調べる。"""

from __future__ import annotations

import plistlib
import sys
from pathlib import Path

# 開発用の入力欄の文。app/iosShared/src/debug にだけある
PASTE_LABEL = "開発用：QRコードの文字列"
USAGES = {"NSLocalNetworkUsageDescription", "NSCameraUsageDescription"}


def contains(app: Path, text: str) -> bool:
    binary = (app / "RobotBase").read_bytes()
    # Kotlin の文字列は UTF-16 で入る
    return any(text.encode(encoding) in binary for encoding in ("utf-16-le", "utf-8"))


def problems(debug: Path, release: Path) -> list[str]:
    found = []
    # デバッグ版で見つからなければ、調べ方が合っていない
    if not contains(debug, PASTE_LABEL):
        found.append("デバッグ版に、開発用の入力欄がない（調べ方が古い）")
    if contains(release, PASTE_LABEL):
        found.append("公開用に、開発用の入力欄がある")
    for app in (debug, release):
        info = plistlib.loads((app / "Info.plist").read_bytes())
        if info.get("NSAppTransportSecurity") != {"NSAllowsLocalNetworking": True}:
            found.append(f"{app.parent.name}：平文の通信を、ローカルネットワークより広く許している")
        if info.get("NSBonjourServices") != ["_robot-base._tcp"]:
            found.append(f"{app.parent.name}：探すサービスの名前が違う")
        usages = {key for key in info if key.endswith("UsageDescription")}
        if usages != USAGES:
            found.append(f"{app.parent.name}：求める許可が違う {sorted(usages)}")
    return found


def main() -> int:
    found = problems(Path(sys.argv[1]), Path(sys.argv[2]))
    for problem in found:
        print(problem, file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
