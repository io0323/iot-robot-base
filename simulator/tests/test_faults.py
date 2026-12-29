import asyncio
import contextlib

import httpx
import pytest
from robot_base_sim import faults
from robot_base_sim.proxy import Proxy
from robot_base_sim.web import create_app


def test_parses_the_three_commands() -> None:
    assert faults.parse("net.drop") == faults.NetDrop()
    assert faults.parse("proc.stop behavior") == faults.ProcessFault("stop", "behavior")
    assert faults.parse("proc.kill motiond") == faults.ProcessFault("kill", "motiond")


@pytest.mark.parametrize("command", ["", "proc.stop", "proc.kill sshd", "cliff.set", "net.drop x"])
def test_rejects_others(command: str) -> None:
    with pytest.raises(faults.FaultError):
        faults.parse(command)


async def test_web_reports_failure_of_the_supervisor() -> None:
    commands: list[str] = []

    async def control(command: str) -> bool:
        commands.append(command)
        return command == "proc.kill api"

    app = create_app(lambda: {"x_m": 0.0}, lambda: 3, control)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://sim"
    ) as client:

        async def fault(command: str) -> httpx.Response:
            return await client.post("/faults", json={"command": command})

        assert (await client.get("/state")).json() == {"x_m": 0.0}
        assert (await fault("net.drop")).json() == {"ok": True, "dropped": 3}
        assert (await fault("proc.kill api")).status_code == 200
        assert (await fault("proc.kill motiond")).status_code == 503
        assert (await fault("reboot")).status_code == 422
    assert commands == ["proc.kill api", "proc.kill motiond"]


async def test_proxy_relays_and_drops() -> None:
    async def echo(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        while data := await reader.read(100):
            writer.write(data)
        writer.close()

    upstream = await asyncio.start_server(echo, "127.0.0.1", 0)
    port = upstream.sockets[0].getsockname()[1]
    # 空いている番号を調べてから、中継に使う
    probe = await asyncio.start_server(echo, "127.0.0.1", 0)
    proxy_port = probe.sockets[0].getsockname()[1]
    probe.close()
    proxy = Proxy("127.0.0.1", port)
    task = asyncio.create_task(proxy.run("127.0.0.1", proxy_port))
    await asyncio.sleep(0.05)
    try:
        for _ in range(2):
            reader, writer = await asyncio.open_connection("127.0.0.1", proxy_port)
            writer.write(b"hello")
            assert await reader.readexactly(5) == b"hello"
            assert proxy.drop() == 2
            with contextlib.suppress(ConnectionError):
                assert await asyncio.wait_for(reader.read(), 1) == b""
            writer.close()
            await asyncio.sleep(0.05)
    finally:
        task.cancel()
        upstream.close()
        await asyncio.gather(task, return_exceptions=True)
