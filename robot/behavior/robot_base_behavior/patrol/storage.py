"""巡回の設定の保存。"""

from robot_base_common.framing import Message

from ..store import Refused, RobotStore
from .route import Home, Route, Waypoint

# waypoints の表では、出発点にも id が要る。空の文字は地点の id に使えないので、重ならない
HOME_ID = ""


class RouteStore:
    def __init__(self, store: RobotStore) -> None:
        self._store = store

    async def get(self) -> Route:
        return await self._store.run(self._read)

    async def put(self, route: Route) -> int:
        """route.revision は、書き換える元の版。保存した版を返す。"""
        return await self._store.run(lambda: self._write(route))

    def _read(self) -> Route:
        db = self._store.db
        row = db.execute("SELECT value FROM meta WHERE key = 'route_revision'").fetchone()
        rows = db.execute(
            "SELECT id, name, marker_id, temp_min, temp_max, humid_min, humid_max, warn_action_id"
            " FROM waypoints ORDER BY position"
        ).fetchall()
        points: list[Message] = [
            dict(zip(Waypoint.model_fields, values, strict=True)) for values in rows
        ]
        home = None
        if points and points[0]["id"] == HOME_ID:
            home = points.pop(0)
        # 手で書き換えられた DB も、保存するときと同じ検証を通してから使う
        return Route.parse(
            {"revision": 0 if row is None else int(row[0]), "home": home, "waypoints": points}
        )

    def _write(self, route: Route) -> int:
        with self._store.transaction():
            current = self._read()
            if route.dump() | {"revision": 0} == current.dump() | {"revision": 0}:
                # 応答だけが失われた後の送り直しを、ほかの端末の変更と取り違えない
                return current.revision
            if route.revision != current.revision:
                raise Refused(
                    "REVISION_CONFLICT",
                    f"the saved revision is {current.revision}, not {route.revision}",
                )
            db = self._store.db
            db.execute("DELETE FROM waypoints")
            if route.home is not None:
                self._insert(0, _as_waypoint(route.home))
            for position, waypoint in enumerate(route.waypoints, 1):
                self._check_warning(position - 1, waypoint)
                self._insert(position, waypoint)
            revision = current.revision + 1
            db.execute(
                "INSERT INTO meta (key, value) VALUES ('route_revision', ?)"
                " ON CONFLICT (key) DO UPDATE SET value = excluded.value",
                (str(revision),),
            )
        return revision

    def _check_warning(self, index: int, waypoint: Waypoint) -> None:
        row = self._store.db.execute(
            "SELECT json_type(definition, '$.tracks.drive') FROM actions WHERE id = ?",
            (waypoint.warn_action_id,),
        ).fetchone()
        if row is None or row[0] is not None:
            detail = "no such action" if row is None else "a warning must not drive"
            raise Refused("INVALID_REQUEST", detail, f"waypoints[{index}].warn_action_id")

    def _insert(self, position: int, waypoint: Waypoint) -> None:
        self._store.db.execute(
            "INSERT INTO waypoints (id, name, marker_id, temp_min, temp_max, humid_min, humid_max,"
            " warn_action_id, is_home, position) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (*waypoint.model_dump().values(), position == 0, position),
        )


def _as_waypoint(home: Home) -> Waypoint:
    # 検証を通すと、空の id は断られる
    return Waypoint.model_construct(
        id=HOME_ID,
        name=home.name,
        marker_id=home.marker_id,
        temp_min=None,
        temp_max=None,
        humid_min=None,
        humid_max=None,
        warn_action_id="warn",
    )
