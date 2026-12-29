import asyncio

import pytest
from robot_base_common.constants import Protocol
from robot_base_common.framing import FramingError, encode, parse_object, read_message


def reader_with(data: bytes, eof: bool = True) -> asyncio.StreamReader:
    reader = asyncio.StreamReader()
    reader.feed_data(data)
    if eof:
        reader.feed_eof()
    return reader


async def test_reads_messages_in_order() -> None:
    reader = reader_with(encode({"type": "a"}) + encode({"type": "あ"}))
    assert await read_message(reader) == {"type": "a"}
    assert await read_message(reader) == {"type": "あ"}
    assert await read_message(reader) is None


def test_header_is_big_endian_length_of_utf8() -> None:
    assert encode({"a": "あ"})[:4] == (11).to_bytes(4, "big")


async def test_reads_message_split_into_single_bytes() -> None:
    reader = reader_with(b"", eof=False)
    task = asyncio.create_task(read_message(reader))
    for byte in encode({"type": "beat", "mode": "IDLE"}):
        reader.feed_data(bytes([byte]))
        await asyncio.sleep(0)
    assert await task == {"type": "beat", "mode": "IDLE"}


@pytest.mark.parametrize("cut", [1, 3, 4, 8])
async def test_closed_in_the_middle(cut: int) -> None:
    with pytest.raises(FramingError):
        await read_message(reader_with(encode({"type": "beat"})[:cut]))


async def test_size_limit_is_checked_before_body_arrives() -> None:
    header = (Protocol.IPC_MAX_MESSAGE_BYTES + 1).to_bytes(4, "big")
    with pytest.raises(FramingError, match="too large"):
        await read_message(reader_with(header, eof=False))


async def test_exactly_the_limit_is_accepted() -> None:
    message = {"a": "x" * (Protocol.IPC_MAX_MESSAGE_BYTES - len('{"a":""}'))}
    assert await read_message(reader_with(encode(message))) == message
    with pytest.raises(FramingError):
        encode({"a": message["a"] + "x"})


@pytest.mark.parametrize("body", [b"{", b"[]", b'{"a":NaN}', b'{"a":-Infinity}', b"\xff", b""])
async def test_invalid_body(body: bytes) -> None:
    with pytest.raises(FramingError):
        await read_message(reader_with(len(body).to_bytes(4, "big") + body))


def test_number_that_overflows_is_rejected() -> None:
    with pytest.raises(ValueError, match="out of range"):
        parse_object('{"a":1e999}')
