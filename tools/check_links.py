"""README と docs の、リポジトリの中へのリンクが切れていないかを調べる。"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parent.parent
_CODE = re.compile(r"^(```|~~~).*?^\1", re.MULTILINE | re.DOTALL)
_INLINE = re.compile(r"`[^`\n]*`")
_LINK = re.compile(r"!?\[[^\]]*\]\(\s*<?([^)\s>]+)>?[^)]*\)|(?:href|src)=\"([^\"]+)\"")


def anchors(text: str) -> set[str]:
    """GitHub が見出しに付ける名前。"""
    found: set[str] = set()
    for title in re.findall(r"^#+\s+(.+?)\s*#*$", _CODE.sub("", text), re.MULTILINE):
        name = re.sub(r"[^\w\- ]", "", title.lower()).replace(" ", "-")
        count = 0
        while (unique := f"{name}-{count}" if count else name) in found:
            count += 1
        found.add(unique)
    return found


def broken(documents: list[Path], root: Path) -> list[str]:
    found = []
    for document in documents:
        text = _INLINE.sub("", _CODE.sub("", document.read_text(encoding="utf-8")))
        for match in _LINK.finditer(text):
            link = unquote(match[1] or match[2])
            if re.match(r"[a-z][a-z0-9+.-]*:", link):
                continue
            path, _, anchor = link.partition("#")
            target = (document.parent / path).resolve() if path else document
            if not target.is_relative_to(root) or not target.exists():
                found.append(f"{document.relative_to(root)}: {link}")
            elif anchor and anchor not in anchors(target.read_text(encoding="utf-8")):
                found.append(f"{document.relative_to(root)}: {link}（見出しがない）")
    return found


def main() -> int:
    # まだコミットしていない文書も見る。無視しているものは見ない
    names = subprocess.run(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard", "*.md"],  # noqa: S607
        check=True,
        cwd=ROOT,
        capture_output=True,
        text=True,
    ).stdout.splitlines()
    documents = [ROOT / name for name in names if (ROOT / name).exists()]
    if not documents:
        print("調べる文書がない", file=sys.stderr)
        return 1
    found = broken(documents, ROOT)
    for line in found:
        print(f"リンクが切れている：{line}", file=sys.stderr)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
