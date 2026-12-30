"""写真の置き場所。書くのは behavior、読むのは robot-api。"""

from pathlib import Path


def directory(data_dir: Path) -> Path:
    return data_dir / "photos"


def locate(data_dir: Path, file_name: str) -> Path | None:
    """DB にある名前のファイル。置き場所の外を指す名前なら None。"""
    if Path(file_name).name != file_name or file_name in ("", ".", ".."):
        return None
    return directory(data_dir) / file_name
