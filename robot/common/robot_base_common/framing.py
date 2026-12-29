"""4バイトのビッグエンディアンの長さと JSON を並べる、プロセス間通信の形式。"""

import asyncio
import json
import math
from typing import Any

from .constants import Protocol

type Message = dict[str, Any]

HEADER_BYTES = 4


class FramingError(Exception):
    """この接続の以後の内容を信用できない。受け取った側は接続を閉じる。"""


def _reject_constant(name: str) -> float:
    raise ValueError(f"{name} is not valid JSON")


def _finite_float(text: str) -> float:
    value = float(text)
    if not math.isfinite(value):
        raise ValueError(f"{text} is out of range")
    return value


def parse_object(text: str | bytes) -> Message:
    """JSON のオブジェクトを読む。標準では通ってしまう NaN と無限大を拒否する。"""
    try:
        value = json.loads(text, parse_constant=_reject_constant, parse_float=_finite_float)
    except RecursionError as error:
        raise ValueError("nested too deeply") from error
    if not isinstance(value, dict):
        raise ValueError("message is not an object")
    return value


def encode(message: Message) -> bytes:
    body = json.dumps(message, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()
    if len(body) > Protocol.IPC_MAX_MESSAGE_BYTES:
        raise FramingError(f"message too large: {len(body)} bytes")
    return len(body).to_bytes(HEADER_BYTES, "big") + body


async def read_message(reader: asyncio.StreamReader) -> Message | None:
    """1件読む。区切りの位置で閉じられたら None、途中で切れたら FramingError。"""
    try:
        header = await reader.readexactly(HEADER_BYTES)
    except asyncio.IncompleteReadError as error:
        if error.partial:
            raise FramingError("connection closed inside a header") from error
        return None
    length = int.from_bytes(header, "big")
    if length > Protocol.IPC_MAX_MESSAGE_BYTES:
        raise FramingError(f"message too large: {length} bytes")
    try:
        body = await reader.readexactly(length)
    except asyncio.IncompleteReadError as error:
        raise FramingError("connection closed inside a message") from error
    try:
        return parse_object(body)
    except ValueError as error:
        raise FramingError(f"invalid message: {error}") from error
