"""映像の1枚の形式。16バイトの見出しの後に、JPEG を続ける。"""

import asyncio
import struct
from typing import NamedTuple

from .constants import Protocol, Video
from .framing import HEADER_BYTES, FramingError

# 版、予約の3バイト、連番、撮影時刻のミリ秒
_HEADER = struct.Struct(">B3xIQ")
_JPEG_START = b"\xff\xd8"
_SEQUENCE_END = 1 << 32


class VideoFrame(NamedTuple):
    seq: int
    captured_at_ms: int
    jpeg: bytes


def pack(frame: VideoFrame) -> bytes:
    """大きすぎれば ValueError。受け取る側に、上限を超える1枚を送らない。"""
    size = _HEADER.size + len(frame.jpeg)
    if size > Video.MAX_FRAME_BYTES:
        raise ValueError(f"the frame is too large: {size} bytes")
    header = _HEADER.pack(Protocol.VERSION, frame.seq % _SEQUENCE_END, frame.captured_at_ms)
    return header + frame.jpeg


def unpack(data: bytes) -> VideoFrame:
    """形式が違えば ValueError。"""
    if not _HEADER.size < len(data) <= Video.MAX_FRAME_BYTES:
        raise ValueError(f"wrong size: {len(data)} bytes")
    version, seq, captured_at_ms = _HEADER.unpack_from(data)
    if version != Protocol.VERSION:
        raise ValueError(f"unknown version: {version}")
    if not data.startswith(_JPEG_START, _HEADER.size):
        raise ValueError("not a JPEG")
    return VideoFrame(seq, captured_at_ms, data[_HEADER.size :])


def with_length(data: bytes) -> bytes:
    """video.sock で送る形。ほかのソケットと同じく、4バイトの長さを前に置く。"""
    return len(data).to_bytes(HEADER_BYTES, "big") + data


async def read_packed(reader: asyncio.StreamReader) -> bytes | None:
    """video.sock から1枚読む。閉じられたら None、信用できない内容なら FramingError。"""
    try:
        length = int.from_bytes(await reader.readexactly(HEADER_BYTES), "big")
        if length > Video.MAX_FRAME_BYTES:
            raise FramingError(f"frame too large: {length} bytes")
        data = await reader.readexactly(length)
        unpack(data)
    except asyncio.IncompleteReadError:
        return None
    except ValueError as error:
        raise FramingError(f"invalid frame: {error}") from error
    return data
