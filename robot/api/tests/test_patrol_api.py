"""巡回の設定、履歴、写真の受付。中身を決めるのは behavior なので、頼み方と返し方を確かめる。"""

import httpx
import pytest
from harness import TOKEN, Robot
from robot_base_common.constants import Protocol
from robot_base_common.framing import Message
from robot_base_common.messages import Reply

HEADERS = {"Authorization": f"Bearer {TOKEN}"}
RUN: Message = {"id": "r1", "visits": []}


async def call(robot: Robot, method: str, path: str, **options: object) -> httpx.Response:
    async with httpx.AsyncClient(base_url=robot.http, headers=HEADERS) as client:
        return await client.request(method, path, **options)  # type: ignore[arg-type]


def asked(robot: Robot) -> Message:
    ids = ("request_id", "client_id", "recv_mono_ns")
    return {key: item for key, item in robot.backend.to_behavior[-1].items() if key not in ids}


@pytest.mark.parametrize(
    ("method", "path"),
    [
        ("GET", "/v1/route"),
        ("PUT", "/v1/route"),
        ("GET", "/v1/runs"),
        ("GET", "/v1/runs/r1"),
        ("DELETE", "/v1/runs"),
        ("GET", "/v1/photos/p1"),
    ],
)
async def test_every_request_needs_a_token(robot: Robot, method: str, path: str) -> None:
    async with httpx.AsyncClient(base_url=robot.http) as client:
        response = await client.request(method, path)
    assert (response.status_code, response.json()["code"]) == (401, "UNAUTHORIZED")
    assert robot.backend.to_behavior == []


@pytest.mark.parametrize(
    ("method", "path", "message"),
    [
        ("GET", "/v1/route", {"type": "store.route.get"}),
        ("GET", "/v1/runs", {"type": "store.runs.list", "before": None, "limit": 50}),
        (
            "GET",
            "/v1/runs?before=r9&limit=2",
            {"type": "store.runs.list", "before": "r9", "limit": 2},
        ),
        ("GET", "/v1/runs/r1", {"type": "store.runs.get", "run_id": "r1"}),
        ("DELETE", "/v1/runs", {"type": "store.runs.delete"}),
    ],
)
async def test_requests_are_passed_to_behavior(
    robot: Robot, method: str, path: str, message: Message
) -> None:
    robot.backend.store_reply = Reply(body=RUN)
    response = await call(robot, method, path)
    assert (response.status_code, response.json()) == (200, RUN)
    assert asked(robot) == message


async def test_a_route_is_passed_as_it_is(robot: Robot) -> None:
    robot.backend.store_reply = Reply(body={"revision": 4})
    route: Message = {"revision": 3, "home": None, "waypoints": []}
    response = await call(robot, "PUT", "/v1/route", json=route)
    assert (response.status_code, response.json()) == (200, {"revision": 4})
    assert asked(robot) == {"type": "store.route.put", "route": route}
    for body in (b"[]", b"{", b"x" * (Protocol.HTTP_MAX_BODY_BYTES + 1)):
        refused = await call(robot, "PUT", "/v1/route", content=body)
        assert (refused.status_code, refused.json()["code"]) == (422, "INVALID_REQUEST")
    assert len(robot.backend.to_behavior) == 1


@pytest.mark.parametrize("limit", ["0", "51", "-1", "x", "", "1.5", "٣"])
async def test_a_wrong_limit_is_refused(robot: Robot, limit: str) -> None:
    response = await call(robot, "GET", "/v1/runs", params={"limit": limit})
    assert (response.status_code, response.json()["path"]) == (422, "limit")


@pytest.mark.parametrize(
    ("code", "status"),
    [
        ("INVALID_STATE", 409),
        ("REVISION_CONFLICT", 409),
        ("NOT_FOUND", 404),
        ("BACKEND_UNAVAILABLE", 503),
    ],
)
async def test_reasons_are_returned(robot: Robot, code: str, status: int) -> None:
    robot.backend.store_reply = Reply(code, "why", "home")  # type: ignore[arg-type]
    for method, path in (("GET", "/v1/runs/r1"), ("DELETE", "/v1/runs"), ("GET", "/v1/photos/p")):
        response = await call(robot, method, path)
        assert response.status_code == status
        assert response.json() == {"code": code, "message": "why", "path": "home"}


async def test_a_photo_can_be_read_in_parts(robot: Robot) -> None:
    photos = robot.data_dir / "photos"
    photos.mkdir()
    (photos / "a.jpg").write_bytes(b"0123456789")
    robot.backend.store_reply = Reply(body={"file_name": "a.jpg"})
    whole = await call(robot, "GET", "/v1/photos/p1")
    assert (whole.status_code, whole.content) == (200, b"0123456789")
    assert whole.headers["content-type"] == "image/jpeg"
    assert whole.headers["accept-ranges"] == "bytes"
    assert asked(robot) == {"type": "store.photos.get", "photo_id": "p1"}
    part = await call(robot, "GET", "/v1/photos/p1", headers={**HEADERS, "Range": "bytes=4-"})
    assert (part.status_code, part.content) == (206, b"456789")
    assert part.headers["content-range"] == "bytes 4-9/10"


@pytest.mark.parametrize(
    "name", ["../clients.db", "/etc/hosts", "..", ".", "", "a/b.jpg", "gone.jpg", None, 3]
)
async def test_only_files_in_the_photo_folder_are_returned(robot: Robot, name: object) -> None:
    (robot.data_dir / "photos").mkdir()
    robot.backend.store_reply = Reply(body={"file_name": name})
    response = await call(robot, "GET", "/v1/photos/p1")
    assert (response.status_code, response.json()["code"]) == (404, "NOT_FOUND")
