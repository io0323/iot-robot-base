"""自走の途中で止める合図。最初の理由だけを残す。"""

import asyncio
import contextlib
import time


class Interrupted(Exception):
    pass


class Interruption[C]:
    def __init__(self) -> None:
        self.code: C | None = None
        self._happened = asyncio.Event()

    def request(self, code: C) -> None:
        if self.code is None:
            self.code = code
            self._happened.set()

    def check(self) -> None:
        if self.code is not None:
            raise Interrupted

    async def wait_until(self, at_ns: int) -> None:
        """at_ns まで待つ。合図があれば、すぐに Interrupted で抜ける。"""
        while True:
            self.check()
            remaining_ns = at_ns - time.monotonic_ns()
            if remaining_ns <= 0:
                return
            with contextlib.suppress(TimeoutError):
                async with asyncio.timeout(remaining_ns / 1e9):
                    await self._happened.wait()
