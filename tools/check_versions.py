"""本体、motiond、Android、iOS の版と、CHANGELOG の最新の版がそろっているかを調べる。"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PLACES = {
    "本体": ("robot/api/robot_base_api/settings.py", r'^VERSION = "([^"]+)"'),
    "motiond": ("robot/motiond/CMakeLists.txt", r"^project\(\S+ VERSION (\S+)"),
    "Android": ("app/androidApp/build.gradle.kts", r'^\s*versionName = "([^"]+)"'),
    "iOS": ("app/iosApp/iosApp.xcodeproj/project.pbxproj", r"MARKETING_VERSION = ([^;]+);"),
    # まだ公開していない変更の節は、版ではないので飛ばす
    "CHANGELOG": ("CHANGELOG.md", r"\A(?:(?!^## (?!未公開)).*\n)*## ([^\s（]+)"),
}


def versions(root: Path = ROOT) -> dict[str, set[str]]:
    return {
        name: set(re.findall(pattern, (root / path).read_text(encoding="utf-8"), re.MULTILINE))
        for name, (path, pattern) in PLACES.items()
    }


def main() -> int:
    found = versions()
    if len(set().union(*found.values())) == 1 and all(found.values()):
        return 0
    for name, values in found.items():
        print(f"版がそろっていない：{name} {'、'.join(sorted(values)) or 'なし'}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
