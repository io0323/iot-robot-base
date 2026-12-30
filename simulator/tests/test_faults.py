import asyncio
import contextlib
import time

import httpx
import pytest
from robot_base_sim import faults
from robot_base_sim.proxy import Proxy
from robot_base_sim.simulation import Simulation
from robot_base_sim.supervisor import Service, Unit
from robot_base_sim.web import create_app
from sim_client import Failure, Trace


def test_parses_commands() -> None:
    assert faults.parse("net.drop") == faults.NetDrop()
    assert faults.parse("proc.stop behavior") == faults.ProcessFault("stop", "behavior")
    assert faults.parse("proc.kill motiond") == faults.ProcessFault("kill", "motiond")
    assert faults.parse("cliff.set rear_left") == faults.WorldFault("cliff.set", "rear_left")
    assert faults.parse("battery.set 6.7") == faults.WorldFault("battery.set", 6.7)
    assert faults.parse("camera.freeze") == faults.WorldFault("camera.freeze")
    assert faults.parse("power.cut") == faults.WorldFault("power.cut")


@pytest.mark.parametrize(
    "command",
    [
        "",
        "proc.stop",
        "proc.kill sshd",
        "cliff.set",
        "cliff.set middle",
        "range.fault rear_left",
        "tilt.set nan",
        "battery.set x",
        "power.cut now",
        "net.drop x",
        "marker.hide 50",
        "marker.hide",
        "path.block x",
    ],
)
def test_rejects_others(command: str) -> None:
    with pytest.raises(faults.FaultError):
        faults.parse(command)


async def test_web_reports_failure_of_the_supervisor() -> None:
    commands: list[str] = []

    async def control(command: str) -> dict[str, int] | None:
        commands.append(command)
        return {"before_ns": 1, "after_ns": 2} if command == "proc.kill api" else None

    simulation = Simulation()
    app = create_app(simulation, Proxy("127.0.0.1", 1), control)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://sim"
    ) as client:

        async def fault(command: str) -> httpx.Response:
            return await client.post("/faults", json={"command": command})

        assert (await client.get("/state")).json()["x_m"] == 0.0
        assert (await fault("net.drop")).json() == {"ok": True, "dropped": 0}
        assert (await fault("proc.kill api")).status_code == 200
        assert (await fault("proc.kill motiond")).status_code == 503
        assert (await fault("reboot")).status_code == 422
        assert (await fault("power.cut")).status_code == 200
        assert simulation.sensors()["drive_power"] is False
        trace = (await client.get("/trace")).json()
        assert [item["command"] for item in trace["faults"]] == [
            "net.drop",
            "proc.kill api",
            "proc.kill motiond",
            "power.cut",
        ]
        # 信号を送れなかったら、送った時刻もない
        signals = [item.get("signal") for item in trace["faults"]]
        assert signals == [None, {"before_ns": 1, "after_ns": 2}, None, None]
        assert trace["last_from_app_ns"] is None
        assert (await client.get(f"/trace?since_ns={trace['now_ns']}")).json()["faults"] == []
        assert (await client.post("/reset", json={"x_m": 0.9})).status_code == 200
        assert simulation.world.x_m == 0.9
        assert (await client.post("/reset", json={"x_m": 9})).status_code == 422
        simulation.world.left_mps = 0.1
        assert (await client.post("/reset", json={"x_m": 0.9})).status_code == 409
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
            assert proxy.last_from_app_ns is not None
            assert proxy.drop() == 2
            with contextlib.suppress(ConnectionError):
                assert await asyncio.wait_for(reader.read(), 1) == b""
            writer.close()
            await asyncio.sleep(0.05)
    finally:
        task.cancel()
        upstream.close()
        await asyncio.gather(task, return_exceptions=True)


def test_a_hang_is_measured_from_the_signal() -> None:
    fault = {
        "at_ns": 100_000_000,
        "command": "proc.stop behavior",
        "signal": {"before_ns": 250_000_000, "after_ns": 251_000_000},
    }
    trace = Trace(
        {"now_ns": 0, "last_from_app_ns": None, "faults": [fault], "columns": [], "rows": []}
    )
    assert trace.signal_ns("proc.stop behavior") == 250_000_000
    note = trace.signal_delay("proc.stop behavior", 290.0)
    assert note == "頼んだ時刻からは 440 ms（信号まで 150.0 ms、送るのに 1.0 ms）"
    with pytest.raises(Failure):
        trace.signal_ns("proc.stop motiond")


async def test_supervisor_reports_when_it_sent_the_signal() -> None:
    unit = Unit(Service("sleep", ("sleep", "60"), restart_after_s=60, watchdog_s=60))
    assert unit.stop() is None  # まだ起動していない
    task = asyncio.create_task(unit.run())
    try:
        for _ in range(100):
            before_ns = time.monotonic_ns()
            if signaled := unit.kill():
                break
            await asyncio.sleep(0.02)
        assert signaled is not None
        assert before_ns <= signaled.before_ns <= signaled.after_ns <= time.monotonic_ns()
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
