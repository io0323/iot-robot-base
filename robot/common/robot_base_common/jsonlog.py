"""1行1件の JSON ログ。"""

import json
import logging
import sys
import time
from typing import Any

MASK = "***"
SECRET_WORDS = ("token", "secret", "authorization")
_STANDARD = frozenset(vars(logging.makeLogRecord({}))) | {"message", "asctime", "taskName"}


def mask(value: Any) -> Any:
    """秘密の値を持つ項目を伏せる。dev_token のように、名前の一部に含む項目も対象にする。"""
    if isinstance(value, dict):
        return {
            key: MASK if any(word in str(key).lower() for word in SECRET_WORDS) else mask(item)
            for key, item in value.items()
        }
    if isinstance(value, list | tuple):
        return [mask(item) for item in value]
    return value


class JsonFormatter(logging.Formatter):
    def __init__(self, process: str) -> None:
        super().__init__()
        self._process = process

    def format(self, record: logging.LogRecord) -> str:
        entry: dict[str, Any] = {
            "at": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(record.created))
            + f".{int(record.msecs):03d}Z",
            "process": self._process,
            "level": record.levelname,
            "event": record.getMessage(),
        }
        extra = {key: item for key, item in vars(record).items() if key not in _STANDARD}
        entry.update(mask(extra))
        if record.exc_info:
            entry["exception"] = self.formatException(record.exc_info)
        return json.dumps(entry, ensure_ascii=False, default=str)


def quiet_libraries() -> None:
    """接続のたびの記録を止める。DEBUG では、トークンの入った見出しも書いてしまう。"""
    for name in ("uvicorn", "websockets", "httpx", "httpcore"):
        logging.getLogger(name).setLevel(logging.WARNING)


def configure(process: str) -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter(process))
    logging.basicConfig(level=logging.INFO, handlers=[handler], force=True)
    quiet_libraries()
