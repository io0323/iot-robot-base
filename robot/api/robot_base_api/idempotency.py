"""同じ要求を二重に実行せず、最初の結果を返す。"""

import asyncio
import time
from collections import OrderedDict
from collections.abc import Awaitable, Callable
from dataclasses import dataclass

from robot_base_common.constants import Protocol
from robot_base_common.messages import ErrorCode

type Key = tuple[str, str]
type Outcome = ErrorCode | None


@dataclass
class _Entry:
    task: asyncio.Task[Outcome]
    created_at: float


class IdempotencyStore:
    def __init__(self, now: Callable[[], float] = time.monotonic) -> None:
        self._now = now
        self._entries: OrderedDict[Key, _Entry] = OrderedDict()

    def __len__(self) -> int:
        return len(self._entries)

    async def run(self, key: Key, execute: Callable[[], Awaitable[Outcome]]) -> Outcome:
        self._expire()
        entry = self._entries.get(key)
        if entry is None:

            async def call() -> Outcome:
                return await execute()

            entry = _Entry(asyncio.create_task(call()), self._now())
            self._entries[key] = entry
            self._trim()
        # 待っている接続が切れても、ほかの接続が待つ処理まで取り消さない
        return await asyncio.shield(entry.task)

    def _expire(self) -> None:
        limit = self._now() - Protocol.IDEMPOTENCY_TTL_MS / 1000
        for key in [key for key, entry in self._entries.items() if entry.created_at < limit]:
            del self._entries[key]

    def _trim(self) -> None:
        while len(self._entries) > Protocol.IDEMPOTENCY_MAX_ENTRIES:
            self._entries.popitem(last=False)
