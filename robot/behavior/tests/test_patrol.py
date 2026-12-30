"""巡回の状態機械。時刻、計測値、マーカーを外から渡し、部屋を実時間で動かさずに確かめる。"""

import math
from dataclasses import replace
from itertools import pairwise
from typing import Any

import pytest
from patrol_samples import VirtualBody, route, waypoint
from robot_base_behavior.interruption import Interrupted
from robot_base_behavior.patrol.machine import Patroller, Progress, State
from robot_base_behavior.patrol.readings import Readings, is_low
from robot_base_behavior.patrol.route import Route, RouteInvalid, Waypoint
from robot_base_behavior.patrol.steering import Tracker, has_arrived, steer
from robot_base_behavior.settings import DriveLimits
from robot_base_behavior.vision import Bearing
from robot_base_common.constants import Patrol
from robot_base_common.messages import Telemetry
from robot_base_sim.scene import Marker, box, load

LIMITS = DriveLimits(0.3, 0.15, 1.0)
SECOND_NS = 1_000_000_000
VISIT = ["SELECT", "SEARCH", "APPROACH", "CAPTURE", "JUDGE", "SAVE"]


async def patrol(body: VirtualBody, count: int = 4, limits: DriveLimits = LIMITS) -> bool:
    parsed = Route.parse(route(count))
    assert parsed.home is not None
    return await Patroller(parsed.home, parsed.waypoints, limits, body).run()


def reasons(body: VirtualBody) -> list[str | None]:
    return [visit.reason for visit in body.visits]


# --- 状態の遷移 ---


async def test_visits_every_waypoint_and_returns() -> None:
    body = VirtualBody()
    assert await patrol(body)
    assert body.names() == VISIT * 4 + ["HOME_SEARCH", "HOME_APPROACH", "DONE"]
    assert reasons(body) == [None] * 4
    assert [visit.seq for visit in body.visits] == [0, 1, 2, 3]
    assert all(visit.capture and visit.capture.jpeg for visit in body.visits)
    assert body.warned == []
    # E-04 の合格の値
    assert body.distance_m(0) == pytest.approx(0.50, abs=0.05)
    assert abs(body.world.speed_mps) < 0.02


async def test_progress_names_the_waypoint_then_the_home() -> None:
    body = VirtualBody()
    await patrol(body, 2)
    assert body.progress[0] == Progress("outbound", 1, 2, "玄関")
    assert body.progress[len(VISIT)] == Progress("outbound", 2, 2, "キッチン")
    assert body.progress[-1] == Progress("returning", 2, 2, "出発点")


async def test_a_hidden_marker_is_skipped_after_thirty_seconds() -> None:
    body = VirtualBody(hidden={2})
    entered: dict[str, int] = {}

    def enter(state: State, progress: Progress) -> None:
        entered.setdefault(f"{state}{progress.index}", body.now_ns)

    body.on_enter = enter
    assert await patrol(body)
    assert reasons(body) == [None, "not_found", None, None]
    searched_s = (entered["SKIP2"] - entered["SEARCH2"]) / SECOND_NS
    assert searched_s == pytest.approx(Patrol.SEARCH_TIMEOUT_MS / 1000, abs=0.1)
    assert body.visits[1].capture is None


async def test_goes_back_along_the_trail_until_the_home_is_visible() -> None:
    body = VirtualBody("patrol_detour")
    assert await patrol(body)
    names = body.names()
    # 着いたばかりの4番は飛ばし、3、2、1番の順にたどる
    assert names[-7:] == [
        "HOME_SEARCH",
        "BACKTRACK",
        "BACKTRACK",
        "BACKTRACK",
        "HOME_SEARCH",
        "HOME_APPROACH",
        "DONE",
    ]
    # 帰りでは、撮影も記録もしない
    assert len(body.visits) == names.count("CAPTURE") == 4
    assert body.distance_m(0) == pytest.approx(0.50, abs=0.05)


async def test_switches_to_the_home_as_soon_as_it_is_seen_while_going_back() -> None:
    room = load("patrol")
    # 4番から3番へ向かう間も画面に入る位置に、出発点を移す
    home = replace(room.markers[0], x_m=-1.3)
    body = VirtualBody(replace(room, markers=(home, *room.markers[1:])), hidden={0})

    def show() -> None:
        if body.names()[-1:] == ["BACKTRACK"] and body.world.speed_mps > 0.1:
            body.hidden.clear()

    body.on_step = show
    assert await patrol(body)
    assert body.names()[-4:] == ["HOME_SEARCH", "BACKTRACK", "HOME_APPROACH", "DONE"]
    assert body.distance_m(0) == pytest.approx(0.50, abs=0.05)


async def test_a_missing_waypoint_on_the_way_back_is_passed_over() -> None:
    body = VirtualBody("patrol_detour")

    def hide(state: State, _progress: Progress) -> None:
        if state is State.HOME_SEARCH:
            body.hidden = {3}

    body.on_enter = hide
    assert await patrol(body)
    # 3番は見つからなくても、2番と1番をたどって戻れる
    assert body.names().count("BACKTRACK") == 3
    assert body.names()[-1] == "DONE"


async def test_fails_where_it_is_when_the_home_is_never_seen() -> None:
    body = VirtualBody(hidden={0})
    assert not await patrol(body)
    assert body.names()[-2:] == ["HOME_SEARCH", "FAILED"]
    assert abs(body.world.speed_mps) < 0.02
    assert reasons(body) == [None] * 4


async def test_the_way_back_has_a_time_limit() -> None:
    body = VirtualBody(hidden={0})
    left_ns = 0

    def slow(state: State, _progress: Progress) -> None:
        nonlocal left_ns
        if state is State.HOME_SEARCH and not left_ns:
            left_ns = body.now_ns
        elif state is State.BACKTRACK and body.names().count("BACKTRACK") == 1:
            # たどり始めたところで、制限の直前まで進める
            body.now_ns = left_ns + Patrol.RETURN_TIMEOUT_MS * 1_000_000 - SECOND_NS

    body.on_enter = slow
    assert not await patrol(body)
    assert body.names()[-1] == "FAILED"
    elapsed_ms = (body.now_ns - left_ns) / 1e6
    assert Patrol.RETURN_TIMEOUT_MS <= elapsed_ms <= Patrol.RETURN_TIMEOUT_MS + 200


async def test_losing_the_home_twice_searches_again_and_the_third_time_goes_back() -> None:
    body = VirtualBody()

    def blink(state: State, _progress: Progress) -> None:
        if state is State.HOME_APPROACH and body.names().count("HOME_APPROACH") <= 3:
            body.hidden = {0}
        elif state in (State.HOME_SEARCH, State.BACKTRACK):
            body.hidden = set()

    body.on_enter = blink
    assert await patrol(body)
    assert body.names()[4 * len(VISIT) :] == [
        "HOME_SEARCH",
        "HOME_APPROACH",
        "HOME_SEARCH",
        "HOME_APPROACH",
        "HOME_SEARCH",
        "HOME_APPROACH",
        "BACKTRACK",
        "HOME_APPROACH",
        "DONE",
    ]


async def test_a_marker_lost_on_the_way_is_searched_again() -> None:
    body = VirtualBody()

    def blink(state: State, _progress: Progress) -> None:
        if state is State.APPROACH and body.names().count("APPROACH") == 1:
            body.hidden = {1}
        elif state is State.SEARCH:
            body.hidden = set()

    body.on_enter = blink
    await patrol(body, 1)
    assert body.names()[:5] == ["SELECT", "SEARCH", "APPROACH", "SEARCH", "APPROACH"]
    assert reasons(body) == [None]


async def test_searching_time_is_the_total_for_one_waypoint() -> None:
    body = VirtualBody()
    searching_ns = started_ns = 0

    def blink(state: State, progress: Progress) -> None:
        nonlocal searching_ns, started_ns
        if progress.phase == "returning":
            return
        if state is State.SEARCH:
            started_ns = body.now_ns
            shown_ns = body.now_ns + 12 * SECOND_NS
            body.hidden = {1}
            body.on_step = lambda: body.hidden.clear() if body.now_ns > shown_ns else None
        elif state in (State.APPROACH, State.SKIP):
            searching_ns += body.now_ns - started_ns
            body.on_step = lambda: None
            body.hidden = {1}

    body.on_enter = blink
    await patrol(body, 1)
    # 一度は見つけたので、「見つからない」ではなく「見失った」
    assert reasons(body) == ["lost"]
    assert body.names().count("APPROACH") == 2
    assert searching_ns / 1e6 == pytest.approx(Patrol.SEARCH_TIMEOUT_MS, abs=200)


def block(body: VirtualBody, for_s: float) -> None:
    """2番へ近づき始めたら物を置き、止まってから for_s 秒後に片付ける。"""
    stopped_ns: list[int] = []

    def step() -> None:
        if body.blocked and not stopped_ns:
            stopped_ns.append(body.now_ns)
        if stopped_ns and body.now_ns - stopped_ns[0] >= for_s * SECOND_NS:
            body.unblock()

    def enter(state: State, progress: Progress) -> None:
        if progress.index == 2 and progress.phase == "outbound":
            if state is State.APPROACH:
                body.block(2)
                body.on_step = step
            elif state in (State.SKIP, State.CAPTURE):
                body.unblock()
                body.on_step = lambda: None

    body.on_enter = enter


async def test_a_blocked_way_is_given_up_after_ten_seconds() -> None:
    body = VirtualBody()
    block(body, 60)
    times: dict[str, int] = {}
    inner = body.on_enter

    def enter(state: State, progress: Progress) -> None:
        inner(state, progress)
        times[f"{state}{progress.index}"] = body.now_ns

    body.on_enter = enter
    assert await patrol(body)
    assert reasons(body) == [None, "blocked", None, None]
    # 物までの約 1 m を走る時間と、ふさがれた 10 秒
    assert 10 <= (times["SKIP2"] - times["APPROACH2"]) / SECOND_NS <= 20


def give_up_the_test_after(body: VirtualBody, limit_s: float) -> None:
    """終わらない不具合のときに、試験を止まったままにしない。"""

    def step() -> None:
        assert body.elapsed_s < limit_s, body.names()

    body.on_step = step


def approach_times_s(body: VirtualBody) -> list[float]:
    """近づき始めてから、次の状態へ移るまでの時間。終わった後に読む。"""
    times: list[float] = []
    since: list[int] = []

    def enter(state: State, _progress: Progress) -> None:
        if since:
            times.append((body.now_ns - since.pop()) / SECOND_NS)
        if state in (State.APPROACH, State.HOME_APPROACH):
            since.append(body.now_ns)

    body.on_enter = enter
    return times


@pytest.mark.parametrize("can_go", [True, False], ids=["旋回だけできない", "段差を確認した後"])
async def test_a_turn_that_does_not_happen_is_a_blocked_way(can_go: bool) -> None:
    """マーカーは24度の向きに見え続けるので、見失うこともない。"""
    body = VirtualBody("patrol_cliff", can_go=can_go, can_turn=False)
    give_up_the_test_after(body, 200)
    times = approach_times_s(body)
    assert not await patrol(body, 1)
    assert reasons(body) == ["blocked"]
    assert body.names()[-1] == "FAILED"
    # 出発点へも同じ理由で近づけず、探し直しの回数を使い切って終わる
    assert len(times) == 5
    assert times == pytest.approx([10.0] * 5, abs=0.2)
    assert (body.world.x_m, body.world.y_m, body.world.heading_rad) == (0.0, 0.0, 0.0)


async def test_one_approach_has_a_time_limit() -> None:
    """向きが変わり続けても、いつまでも正面にならなければ終わる。"""

    class Following(VirtualBody):
        def _look(self) -> dict[int, Bearing]:
            return {1: Bearing(math.radians(24), 1.5)}

    body = Following("patrol_cliff")
    give_up_the_test_after(body, 200)
    times = approach_times_s(body)
    assert not await patrol(body, 1)
    assert reasons(body) == ["blocked"]
    assert times == pytest.approx([90.0], abs=0.2)


@pytest.mark.parametrize("drift", [0.0, 0.03, 0.05, 0.08])
@pytest.mark.parametrize("forward_mps", [0.15, 0.30])
async def test_uneven_wheels_are_not_a_blocked_way(forward_mps: float, drift: float) -> None:
    """流れを直す旋回が打ち消されて向きが変わらなくても、進んでいる間は続ける。"""
    room = replace(
        load("patrol_cliff"),
        walls=box(1.15, 0.0, 3.8, 2.8),
        markers=(Marker(0, -0.7, 0.0, 0.0, 0.0), Marker(1, 3.0, 0.0, math.pi, 0.0)),
    )
    body = VirtualBody(room, drift=drift)
    give_up_the_test_after(body, 200)
    ends: list[float] = []

    def enter(state: State, _progress: Progress) -> None:
        if state is State.CAPTURE:
            ends.append(body.distance_m(1))

    body.on_enter = enter
    returned = await patrol(body, 1, DriveLimits(forward_mps, 0.15, 1.0))
    assert reasons(body) == [None]
    assert ends == pytest.approx([0.50], abs=0.05)
    assert returned


async def test_continues_when_the_way_is_cleared_in_time() -> None:
    body = VirtualBody()
    # OQ-19 の差があっても、離れれば進めて、時間も数え直す
    block(body, 8)
    assert await patrol(body)
    assert reasons(body) == [None] * 4


async def test_the_resume_distance_does_not_stop_the_arrival() -> None:
    """正面 50 cm では、前のセンサーから壁まで 0.32 m より遠い（OQ-19）。"""
    fronts: list[float] = []
    body = VirtualBody()

    def enter(state: State, _progress: Progress) -> None:
        if state is State.CAPTURE:
            ranges = body.world.distances()
            fronts.append(min(ranges["front_left"], ranges["front_right"]))

    body.on_enter = enter
    body.on_step = lambda: fronts.append(9.0) if body.blocked else None
    assert await patrol(body)
    assert len(fronts) == 4  # 一度も止められていない
    assert min(fronts) >= 0.32


async def test_low_battery_while_searching_returns_at_once() -> None:
    body = VirtualBody()

    def drain(state: State, progress: Progress) -> None:
        if state is State.SEARCH and progress.index == 3:
            body.battery_v = 6.9

    body.on_enter = drain
    assert await patrol(body)
    assert reasons(body) == [None, None, "low_battery", "low_battery"]
    assert body.names().count("SEARCH") == 3
    assert body.names()[-1] == "DONE"


async def test_low_battery_while_approaching_finishes_that_waypoint() -> None:
    body = VirtualBody()

    def drain(state: State, progress: Progress) -> None:
        if state is State.APPROACH and progress.index == 2:
            body.battery_v = 6.9
        elif state is State.CAPTURE:
            body.battery_v = 7.8  # 止まると電圧は戻る。それでも続けない

    body.on_enter = drain
    assert await patrol(body)
    assert reasons(body) == [None, None, "low_battery", "low_battery"]


async def test_low_battery_does_not_stop_the_way_back() -> None:
    body = VirtualBody()

    def drain(state: State, _progress: Progress) -> None:
        if state is State.HOME_SEARCH:
            body.battery_v = 6.9

    body.on_enter = drain
    assert await patrol(body)
    assert reasons(body) == [None] * 4


async def test_an_abnormal_waypoint_plays_the_warning() -> None:
    body = VirtualBody()

    def heat(state: State, progress: Progress) -> None:
        if state is State.CAPTURE:
            body.climate = (35.0 if progress.index == 3 else 24.0, 45.0)

    body.on_enter = heat
    assert await patrol(body)
    assert [visit.abnormal for visit in body.visits] == [False, False, True, False]
    assert body.warned == ["warn"]


@pytest.mark.parametrize("state", [State.SEARCH, State.APPROACH, State.CAPTURE, State.HOME_SEARCH])
async def test_stops_where_it_is_when_interrupted(state: State) -> None:
    body = VirtualBody()

    def stop(entered: State, _progress: Progress) -> None:
        body.interrupted = body.interrupted or entered is state

    body.on_enter = stop
    with pytest.raises(Interrupted):
        await patrol(body, 1)
    assert body.names()[-1] == state
    assert len(body.visits) == (1 if state is State.HOME_SEARCH else 0)


async def test_an_interrupted_warning_still_saves_the_measured_waypoint() -> None:
    body = VirtualBody(climate=(35.0, 45.0))

    def stop(state: State, _progress: Progress) -> None:
        body.interrupted = body.interrupted or state is State.JUDGE

    body.on_enter = stop
    with pytest.raises(Interrupted):
        await patrol(body, 2)
    assert [visit.abnormal for visit in body.visits] == [True]
    assert body.names()[-1] == "SAVE"


async def test_a_stuck_head_and_body_do_not_hang_the_search() -> None:
    body = VirtualBody(stuck=True, head_works=False, hidden={0, 1})
    assert not await patrol(body, 1)
    assert reasons(body) == ["not_found"]


async def test_never_exceeds_the_limits_of_this_robot() -> None:
    body = VirtualBody()
    assert await patrol(body, limits=DriveLimits(0.12, 0.15, 0.8))
    assert max(linear for linear, _, _ in body.commands) == 0.12
    assert max(abs(turn) for _, turn, _ in body.commands) <= 0.8
    assert min(linear for linear, _, _ in body.commands) == 0  # 後退はしない


async def test_the_head_scan_and_the_turn_take_one_round() -> None:
    """探し方の表のとおり、1周は約 16.6 秒。"""
    body = VirtualBody(hidden={0, 1, 2, 3, 4})
    started: list[int] = []
    body.on_enter = lambda state, _progress: (
        started.append(body.now_ns) if state in (State.HOME_SEARCH, State.FAILED) else None
    )
    assert not await patrol(body, 1)
    # 1周だけの HOME_SEARCH が、帰りの最初と、たどった後の2回
    first, second, end = started
    for round_ns in (second - first, end - second):
        assert 13 <= round_ns / SECOND_NS <= 17
    pans = [pan for (_, turn, pan) in body.commands if turn == 0]
    changes = [after for before, after in pairwise(pans) if before != after]
    assert changes[:4] == [-45.0, 45.0, 0.0, -45.0]
    assert max(turn for _, turn, _ in body.commands) == 1.0


# --- 近づき方 ---


@pytest.mark.parametrize(
    ("bearing_deg", "distance_m", "linear_mps", "angular_rps"),
    [
        (0, 3.0, 0.30, 0),
        (1.4, 0.9, 0.15, 0),
        (0, 0.6, 0.06, 0),
        (0, 0.54, 0.05, 0),
        (0, 0.53, 0, 0),
        (10, 1.05, 0.30, 1.2 * math.radians(10)),
        (-10, 0.7, 0.6 * 0.2 * math.cos(math.radians(10)), -1.2 * math.radians(10)),
        (21, 3.0, 0, 1.2 * math.radians(21)),
        (-90, 3.0, 0, -0.6),
        (4, 0.5, 0, 1.2 * math.radians(4)),
    ],
)
def test_steering(
    bearing_deg: float, distance_m: float, linear_mps: float, angular_rps: float
) -> None:
    linear, angular = steer(Bearing(math.radians(bearing_deg), distance_m), 0.3)
    assert linear == pytest.approx(linear_mps)
    assert angular == pytest.approx(angular_rps)


def test_arrival_needs_both_the_distance_and_the_bearing() -> None:
    assert has_arrived(Bearing(math.radians(4.9), 0.53))
    assert not has_arrived(Bearing(math.radians(5.1), 0.53))
    assert not has_arrived(Bearing(0, 0.531))


def test_tracker_follows_the_body_after_the_picture() -> None:
    tracker = Tracker()
    seen = Bearing(0.0, 2.0)
    assert tracker.now(seen, 0) == seen
    for index in range(11):
        tracker.move(index * 100_000_000, 0.5, 0.0)
    moved = tracker.now(seen, 0)
    assert (moved.bearing_rad, moved.distance_m) == pytest.approx((0, 1.5))
    tracker.move(1_000_000_001, 0.0, 170.0)
    tracker.move(1_000_000_002, 0.0, -170.0)  # 180 度をまたぐ
    assert tracker.turned_rad(1_000_000_001) == pytest.approx(math.radians(20))
    tracker.move(1_000_000_003, None, None)  # 分からなければ、動いていないものとする
    assert tracker.turned_rad(1_000_000_002) == 0


# --- 計測値の平均 ---


def telemetry(**values: float | None) -> Telemetry:
    allow = {"forward": True, "backward": True, "rotate": True, "limit_mps": 0.3}
    message: dict[str, Any] = {"type": "telemetry", "safety": "OK", "reasons": [], "allow": allow}
    names = ("speed_mps", "yaw_deg", "pan_deg", "tilt_deg", "battery_v", "temp_c", "humid_pct")
    return Telemetry.model_validate(message | dict.fromkeys(names) | values)


def test_climate_is_the_average_of_three_seconds() -> None:
    readings = Readings()
    assert readings.climate(0) == (None, None)
    readings.add(0, telemetry(temp_c=100.0, humid_pct=50.0))
    readings.add(2 * SECOND_NS, telemetry(temp_c=20.0))
    readings.add(4 * SECOND_NS, telemetry(temp_c=22.0))
    # 3秒の間に湿度はないが、5秒より新しい値がある
    assert readings.climate(4 * SECOND_NS) == (21.0, 50.0)
    assert readings.climate(5 * SECOND_NS + 1) == (22.0, None)
    assert readings.climate(9 * SECOND_NS) == (22.0, None)
    assert readings.climate(9 * SECOND_NS + 1) == (None, None)


def test_battery_is_the_average_of_one_second() -> None:
    readings = Readings()
    assert is_low(readings.battery_v(0))  # 分からなければ、足りているとみなさない
    readings.add(0, telemetry(battery_v=7.2))
    readings.add(SECOND_NS // 2, telemetry(battery_v=6.9))
    assert readings.battery_v(SECOND_NS // 2) == pytest.approx(7.05)
    assert not is_low(7.0)
    assert is_low(6.99)
    assert readings.battery_v(SECOND_NS + 1) == 6.9
    assert readings.battery_v(3 * SECOND_NS) is None


# --- ルートの検証 ---


def test_a_route_round_trips() -> None:
    value = route()
    parsed = Route.parse(value | {"future_field": 1})
    assert parsed.dump() == value
    assert parsed.is_complete
    assert not Route.parse(value | {"home": None}).is_complete
    assert not Route.parse(value | {"waypoints": []}).is_complete


@pytest.mark.parametrize(
    ("changes", "path"),
    [
        ({"home": {"name": "出発点", "marker_id": 50}}, "home.marker_id"),
        ({"home": {"name": "", "marker_id": 0}}, "home.name"),
        ({"home": {"name": "出発点", "marker_id": 2}}, "waypoints[1].marker_id"),
        ({"waypoints": [waypoint(1) | {"marker_id": 1.5}]}, "waypoints[0].marker_id"),
        ({"waypoints": [waypoint(1), waypoint(1, id="other")]}, "waypoints[0].marker_id"),
        ({"waypoints": [waypoint(1), waypoint(2, id="point-1")]}, "waypoints[0].id"),
        ({"waypoints": [waypoint(1, name="あ" * 21)]}, "waypoints[0].name"),
        ({"waypoints": [waypoint(1, name="a\0b")]}, "waypoints[0].name"),
        ({"waypoints": [waypoint(1, id="")]}, "waypoints[0].id"),
        ({"waypoints": [waypoint(1, temp_min=33)]}, "waypoints[0].temp_min"),
        ({"waypoints": [waypoint(1, humid_min=80)]}, "waypoints[0].humid_min"),
        ({"waypoints": [waypoint(1, temp_max=math.nan)]}, "waypoints[0].temp_max"),
        ({"waypoints": [waypoint(n) for n in range(1, 10)]}, "waypoints"),
        ({"revision": -1}, "revision"),
    ],
)
def test_a_wrong_route_is_refused_with_its_place(changes: dict[str, Any], path: str) -> None:
    with pytest.raises(RouteInvalid) as error:
        Route.parse(route() | changes)
    assert error.value.path == path


@pytest.mark.parametrize(
    ("temp_c", "humid_pct", "abnormal"),
    [(30, 75, False), (30.1, 50, True), (4.9, 50, True), (5, 75.1, True), (None, None, False)],
)
def test_abnormal_is_only_outside_the_limits(
    temp_c: float | None, humid_pct: float | None, abnormal: bool
) -> None:
    point = Waypoint.model_validate(waypoint(1))
    assert point.is_abnormal(temp_c, humid_pct) is abnormal
    free = waypoint(1, temp_min=None, temp_max=None, humid_max=None)
    assert not Waypoint.model_validate(free).is_abnormal(temp_c, humid_pct)
