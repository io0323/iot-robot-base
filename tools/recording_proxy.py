"""受け取ったものを覚えておく、試験用の代理のサーバー（HTTP と SOCKS5）。

端末の代理に設定して使う。GET /seen で、受け取った要求を返す。相手へはつながない。
"""

import argparse
import asyncio

READ_TIMEOUT_S = 5.0
SOCKS_VERSION = 5
IPV4 = 1

seen: list[str] = []


async def read_head(reader: asyncio.StreamReader, first: bytes) -> str:
    head = first + await reader.readuntil(b"\r\n\r\n")
    return head.decode(errors="replace")


async def accept_socks(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    """つながったふりをする。経路を確かめない部品は、この後に要求を送ってくる。"""
    await reader.readexactly((await reader.readexactly(1))[0])
    writer.write(bytes([SOCKS_VERSION, 0]))
    _, _, _, kind = await reader.readexactly(4)
    size = 4 if kind == IPV4 else (await reader.readexactly(1))[0] if kind == 3 else 16
    host = await reader.readexactly(size)
    await reader.readexactly(2)
    name = ".".join(map(str, host)) if kind == IPV4 else host.decode(errors="replace")
    seen.append(f"SOCKS {name}")
    writer.write(bytes([SOCKS_VERSION, 0, 0, IPV4, 0, 0, 0, 0, 0, 0]))


async def serve(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        async with asyncio.timeout(READ_TIMEOUT_S):
            first = await reader.readexactly(1)
            if first[0] == SOCKS_VERSION:
                await accept_socks(reader, writer)
                first = b""
            head = await read_head(reader, first)
            if head.startswith("GET /seen "):
                body = "\n".join(seen).encode()
                writer.write(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            else:
                seen.append(head)
                writer.write(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            await writer.drain()
    except (TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError, ConnectionError):
        pass  # OS のほかの通信も来る。途中でやめたものは、要求ではない
    finally:
        writer.close()


async def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port", type=int)
    server = await asyncio.start_server(serve, "127.0.0.1", parser.parse_args().port)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
