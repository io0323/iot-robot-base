"""巡回の状態機械。33章「巡回の状態機械」の表のとおりに進む。

時刻、計測値、見えたマーカーは Body から受け取り、ここでは時計を読まない。
部屋を動かさなくても、すべての遷移を試験できるようにするため。
"""

import logging
import math
from collections.abc import Iterator, Sequence
from dataclasses import dataclass
from enum import StrEnum
from typing import Literal, Protocol

from robot_base_common.constants import Drive, Patrol

from ..settings import DriveLimits
from ..vision import Bearing, Recognizer, Sighting
from .readings import is_low
from .route import Home, Waypoint
from .steering import TURN_ONLY_RAD, Tracker, has_arrived, steer

logger = logging.getLogger(__name__)

HEAD_SCAN_DEG = (0.0, -45.0, 45.0)
HEAD_REACH_DEG = 80.0
HEAD_NEAR_DEG = 1.0
HEAD_HOLD_NS = 500_000_000
# 首が届かないままでも、次の向きへ進む
HEAD_MOVE_NS = 1_500_000_000
TURN_RAD = math.radians(120)
TURN_RPS = 1.0
# 計算の2倍の時間で回りきらなければ、ふさがれたとみなして次へ進む
TURN_TIME_MARGIN = 2.0
TURNS_PER_ROUND = 2
# 旋回が止まったとみなす速さ
STEADY_RPS = 0.05
STILL_NS = 1_000_000_000
STILL_LIMIT_NS = 3_000_000_000
SEARCH_NS = Patrol.SEARCH_TIMEOUT_MS * 1_000_000
BLOCKED_NS = Patrol.BLOCKED_TIMEOUT_MS * 1_000_000
APPROACH_NS = Patrol.APPROACH_TIMEOUT_MS * 1_000_000
# 指令の半分も回っていなければ、向きは変わっていないとみなす
TURNING_SHARE = 0.5
LOST_NS = Patrol.MARKER_LOST_MS * 1_000_000
# 見えるはずの向きへ回りきれず、見失ったと数えられない場合の上限
UNSEEN_NS = 5_000_000_000
RETURN_NS = Patrol.RETURN_TIMEOUT_MS * 1_000_000
HOME_RETRIES = 2

type Reason = Literal["not_found", "blocked", "lost", "low_battery"]
type Phase = Literal["outbound", "returning"]


class State(StrEnum):
    SELECT = "SELECT"
    SEARCH = "SEARCH"
    APPROACH = "APPROACH"
    CAPTURE = "CAPTURE"
    JUDGE = "JUDGE"
    SKIP = "SKIP"
    SAVE = "SAVE"
    HOME_SEARCH = "HOME_SEARCH"
    BACKTRACK = "BACKTRACK"
    HOME_APPROACH = "HOME_APPROACH"
    DONE = "DONE"
    FAILED = "FAILED"


@dataclass(frozen=True)
class Tick:
    """指令を1つ送った後の、今の様子。"""

    now_ns: int
    speed_mps: float | None
    yaw_deg: float | None
    pan_deg: float | None
    # 1秒平均
    battery_v: float | None
    # 前の Tick の後に届いた、認識の結果
    sightings: tuple[Sighting, ...] = ()


@dataclass(frozen=True)
class Capture:
    """撮影と計測の結果。撮れなければ、写真はない。"""

    jpeg: bytes | None
    temp_c: float | None
    humid_pct: float | None


@dataclass(frozen=True)
class Visit:
    seq: int
    waypoint: Waypoint
    # 到達したら None
    reason: Reason | None
    capture: Capture | None = None
    abnormal: bool = False


@dataclass(frozen=True)
class Progress:
    phase: Phase
    # 何番目の地点か（1から）。帰りは地点の数
    index: int
    total: int
    waypoint_name: str


class Body(Protocol):
    """状態機械から見た、車体と記録。止める理由ができたら、どれも例外で抜ける。"""

    async def step(self, linear_mps: float, angular_rps: float, pan_deg: float) -> Tick:
        """指令を1つ送り、次の周期まで待つ。"""
        ...

    async def capture(self) -> Capture: ...

    async def warn(self, action_id: str) -> None: ...

    async def save(self, visit: Visit) -> None:
        """1地点分を確定する。止める理由ができていても、最後まで行う。"""
        ...

    def entered(self, state: State, progress: Progress) -> None: ...


class _ReturnTimeout(Exception):
    pass


@dataclass(frozen=True)
class _Seen:
    marker_id: int
    at_ns: int
    bearing: Bearing


class Patroller:
    """run を1回だけ動かす。"""

    def __init__(
        self, home: Home, waypoints: Sequence[Waypoint], limits: DriveLimits, body: Body
    ) -> None:
        self._home = home
        self._waypoints = tuple(waypoints)
        self._limits = limits
        self._body = body
        self._tracker = Tracker()
        self._recognizer = Recognizer()
        self._now_ns = 0
        self._speed_mps: float | None = None
        self._pan_deg: float | None = None
        self._turning_rps = 0.0
        self._low = False
        self._deadline_ns: int | None = None
        self._progress = Progress("outbound", 0, len(self._waypoints), home.name)
        # 今いる場所の地点。近づき始めたら None
        self._standing: Waypoint | None = None
        # 最後に見えた目的のマーカー。見失った後は、その向きから探す
        self._seen: _Seen | None = None

    async def run(self) -> bool:
        """出発点へ戻れたら True。"""
        reached = []
        for seq, waypoint in enumerate(self._waypoints):
            self._progress = Progress("outbound", seq + 1, len(self._waypoints), waypoint.name)
            self._enter(State.SELECT)
            # 前の地点の撮影や警告にかかった時間を、探す時間に入れない
            await self._step(0.0, 0.0, 0.0)
            reason: Reason | None = "low_battery" if self._low else await self._reach(waypoint)
            if reason is None:
                reached.append(waypoint)
                await self._visit(seq, waypoint)
            else:
                self._enter(State.SKIP)
                await self._save(Visit(seq, waypoint, reason))
        self._progress = Progress(
            "returning", len(self._waypoints), len(self._waypoints), self._home.name
        )
        returned = await self._return_home(reached)
        self._deadline_ns = None
        self._enter(State.DONE if returned else State.FAILED)
        await self._rest(0)
        return returned

    # --- 行き ---

    async def _reach(self, waypoint: Waypoint) -> Reason | None:
        """探して近づく。着いたら None。"""
        self._seen = None
        found_once = False
        searched_ns = 0
        while True:
            self._enter(State.SEARCH)
            started_ns = self._now_ns
            found = await self._search({waypoint.marker_id}, SEARCH_NS - searched_ns, True)
            # 制限時間は、探している時間の合計で数える
            searched_ns += self._now_ns - started_ns
            if found is None:
                if self._low:
                    return "low_battery"
                return "lost" if found_once else "not_found"
            found_once = True
            self._enter(State.APPROACH)
            result = await self._approach(waypoint.marker_id)
            if result == "arrived":
                self._standing = waypoint
                return None
            if result == "blocked":
                return "blocked"

    async def _visit(self, seq: int, waypoint: Waypoint) -> None:
        self._enter(State.CAPTURE)
        await self._rest(STILL_NS)
        capture = await self._body.capture()
        self._enter(State.JUDGE)
        abnormal = waypoint.is_abnormal(capture.temp_c, capture.humid_pct)
        try:
            if abnormal:
                await self._body.warn(waypoint.warn_action_id)
        finally:
            # 警告の途中で止められても、測り終えた地点は残す
            await self._save(Visit(seq, waypoint, None, capture, abnormal))

    async def _save(self, visit: Visit) -> None:
        self._enter(State.SAVE)
        await self._body.save(visit)

    # --- 帰り ---

    async def _return_home(self, reached: Sequence[Waypoint]) -> bool:
        await self._step(0.0, 0.0, 0.0)
        self._deadline_ns = self._now_ns + RETURN_NS
        self._seen = None
        try:
            return await self._find_home(list(reversed(reached)))
        except _ReturnTimeout:
            logger.warning("patrol.return_timeout")
            return False

    async def _find_home(self, trail: list[Waypoint]) -> bool:
        home_id = self._home.marker_id
        lost = 0
        while lost <= HOME_RETRIES:
            self._enter(State.HOME_SEARCH)
            if await self._search({home_id}, None, False) is None:
                break
            if await self._approach_home():
                return True
            lost += 1
        for waypoint in trail:
            # 最後に着いた地点の前から動いていなければ、その1つ前から
            if waypoint is self._standing:
                continue
            self._enter(State.BACKTRACK)
            self._seen = None
            found = await self._search({home_id, waypoint.marker_id}, SEARCH_NS, False)
            if found == waypoint.marker_id:
                result = await self._approach(waypoint.marker_id, instead=home_id)
                if result == "arrived":
                    self._standing = waypoint
                found = home_id if result == "instead" else None
            if found == home_id and await self._approach_home():
                return True
        # 最後の地点に着いてから、まだ周りを見ていない
        self._enter(State.HOME_SEARCH)
        self._seen = None
        found = await self._search({home_id}, None, False)
        return found is not None and await self._approach_home()

    async def _approach_home(self) -> bool:
        self._enter(State.HOME_APPROACH)
        return await self._approach(self._home.marker_id) == "arrived"

    # --- 探す ---

    async def _search(
        self, wanted: set[int], limit_ns: int | None, stop_when_low: bool
    ) -> int | None:
        """見つけたマーカーの番号。limit_ns が None なら、1周だけ探す。"""
        self._recognizer.clear()
        started_ns = self._now_ns
        rounds_forever = limit_ns is not None
        for angular_rps, pan_deg in self._sweep(self._last_bearing(wanted), rounds_forever):
            found = await self._look(wanted, angular_rps, pan_deg)
            if found is not None:
                return found
            if stop_when_low and self._low:
                return None
            if limit_ns is not None and self._now_ns - started_ns >= limit_ns:
                return None
        return None

    def _sweep(self, last_rad: float | None, forever: bool) -> Iterator[tuple[float, float]]:
        """首と車体の動き。1周期ごとに、旋回と首の向きを返す。"""
        if last_rad is not None:
            # 直前に見失ったら、最後に見えた方向から始める
            degrees = math.degrees(last_rad)
            yield from self._point(max(-HEAD_REACH_DEG, min(HEAD_REACH_DEG, degrees)))
        turns = 0
        while True:
            for pan_deg in HEAD_SCAN_DEG:
                yield from self._point(pan_deg)
            if not forever and turns == TURNS_PER_ROUND:
                return
            turns += 1
            yield from self._point(0.0, hold_ns=0)
            started_ns, turned_rad = self._now_ns, 0.0
            limit_ns = TURN_RAD / self._turn_rps * TURN_TIME_MARGIN * 1e9
            while turned_rad < TURN_RAD and self._now_ns - started_ns < limit_ns:
                before_ns = self._now_ns
                yield self._turn_rps, 0.0
                turned_rad += self._tracker.turned_rad(before_ns)

    def _point(self, pan_deg: float, hold_ns: int = HEAD_HOLD_NS) -> Iterator[tuple[float, float]]:
        """首がその向きに着き、車体の旋回も止まってから、hold_ns だけ待つ。"""
        started_ns = self._now_ns
        held_since_ns: int | None = None
        while held_since_ns is None or self._now_ns - held_since_ns < hold_ns:
            yield 0.0, pan_deg
            near = self._pan_deg is not None and abs(self._pan_deg - pan_deg) <= HEAD_NEAR_DEG
            steady = near and abs(self._turning_rps) < STEADY_RPS
            if held_since_ns is None and (steady or self._now_ns - started_ns >= HEAD_MOVE_NS):
                held_since_ns = self._now_ns

    @property
    def _turn_rps(self) -> float:
        return min(TURN_RPS, self._limits.angular_rps)

    async def _look(self, wanted: set[int], angular_rps: float, pan_deg: float) -> int | None:
        """1周期だけ動き、「発見」とみなせるマーカーがあれば返す。出発点を先に選ぶ。"""
        for sighting in await self._step(0.0, angular_rps, pan_deg):
            found = self._recognizer.add(sighting) & wanted
            if found:
                home_id = self._home.marker_id
                marker_id = home_id if home_id in found else min(found)
                self._seen = _Seen(marker_id, sighting.at_ns, sighting.markers[marker_id])
                return marker_id
        return None

    def _last_bearing(self, wanted: set[int]) -> float | None:
        if self._seen is None or self._seen.marker_id not in wanted:
            return None
        return self._tracker.now(self._seen.bearing, self._seen.at_ns).bearing_rad

    # --- 近づく ---

    async def _approach(
        self, marker_id: int, instead: int | None = None
    ) -> Literal["arrived", "lost", "blocked", "instead"]:
        """instead は、見えたらそちらへ切り替えるマーカー。"""
        self._standing = None
        self._recognizer.clear()
        assert self._seen is not None and self._seen.marker_id == marker_id  # noqa: S101
        started_ns = seen_ns = self._now_ns
        missing_ns = blocked_ns = 0
        linear_mps = 0.0
        while True:
            before_ns = self._now_ns
            seen = self._seen
            target = self._tracker.now(seen.bearing, seen.at_ns)
            if has_arrived(target) and seen_ns == self._now_ns:
                return "arrived"
            linear_mps, angular_rps = steer(target, self._limits.forward_mps)
            for sighting in await self._step(linear_mps, angular_rps, 0.0):
                if marker_id in sighting.markers:
                    self._seen = _Seen(marker_id, sighting.at_ns, sighting.markers[marker_id])
                    seen_ns = self._now_ns
                if instead is not None and instead in self._recognizer.add(sighting):
                    self._seen = _Seen(instead, sighting.at_ns, sighting.markers[instead])
                    return "instead"
            elapsed_ns = self._now_ns - before_ns
            if seen_ns == self._now_ns:
                missing_ns = 0
            elif abs(target.bearing_rad) <= TURN_ONLY_RAD:
                # 横や後ろにあって画面に入らない間は、見失ったと数えない
                missing_ns += elapsed_ns
            if missing_ns >= LOST_NS or self._now_ns - seen_ns >= UNSEEN_NS:
                return "lost"
            blocked_ns = blocked_ns + elapsed_ns if self._is_stuck(linear_mps, angular_rps) else 0
            # 少しずつ動いて数え直しになる場合も、いつかは終える
            if blocked_ns >= BLOCKED_NS or self._now_ns - started_ns >= APPROACH_NS:
                return "blocked"

    def _is_stuck(self, linear_mps: float, angular_rps: float) -> bool:
        """前進の指令、またはその場の旋回の指令どおりに動いていない。

        段差の後は、旋回だけが許されないこともある。進みながらの旋回は、左右の車輪の差を
        打ち消して向きが変わらないことがあるので、進めているかだけを見る。
        """
        if linear_mps > 0:
            return abs(self._speed_mps or 0.0) < Drive.STOP_SPEED_MPS
        return abs(self._turning_rps) < abs(angular_rps) * TURNING_SHARE

    # --- 1周期 ---

    async def _rest(self, still_ns: int) -> None:
        """止まってから、さらに still_ns だけ待つ。"""
        still_since_ns: int | None = None
        started_ns = self._now_ns
        while still_since_ns is None or self._now_ns - still_since_ns < still_ns:
            await self._step(0.0, 0.0, 0.0)
            still = self._speed_mps is not None and abs(self._speed_mps) < Drive.STOP_SPEED_MPS
            if still_since_ns is None and (still or self._now_ns - started_ns >= STILL_LIMIT_NS):
                still_since_ns = self._now_ns

    async def _step(
        self, linear_mps: float, angular_rps: float, pan_deg: float
    ) -> tuple[Sighting, ...]:
        tick = await self._body.step(linear_mps, angular_rps, pan_deg)
        before_ns, self._now_ns = self._now_ns, tick.now_ns
        self._speed_mps, self._pan_deg = tick.speed_mps, tick.pan_deg
        self._tracker.move(tick.now_ns, tick.speed_mps, tick.yaw_deg)
        elapsed_ns = max(1, tick.now_ns - before_ns)
        self._turning_rps = self._tracker.turned_rad(before_ns) / elapsed_ns * 1e9
        if not self._low and is_low(tick.battery_v):
            # 走ると電圧は上下する。一度下がったら、戻っても巡回を続けない
            self._low = True
            logger.warning("patrol.low_battery", extra={"battery_v": tick.battery_v})
        if self._deadline_ns is not None and self._now_ns >= self._deadline_ns:
            raise _ReturnTimeout
        return tick.sightings

    def _enter(self, state: State) -> None:
        self._body.entered(state, self._progress)
