"""点の間の値。app の :domain と同じ計算で、protocol/vectors/action の例にそろえる。"""

from bisect import bisect_right
from collections.abc import Sequence

from .definition import PanPoint, Point, TiltPoint


def latest_index(points: Sequence[Point], t_ms: float) -> int | None:
    """t_ms までに過ぎた、最後の点。まだなければ None。"""
    count = bisect_right(points, t_ms, key=lambda point: point.t)
    return count - 1 if count else None


def angle_at(points: Sequence[PanPoint | TiltPoint], t_ms: float) -> float:
    """点の間を直線でつなぐ。最初より前は最初の値、最後より後は最後の値。"""
    index = latest_index(points, t_ms)
    if index is None:
        return points[0].deg
    if index == len(points) - 1:
        return points[-1].deg
    before, after = points[index], points[index + 1]
    return before.deg + (after.deg - before.deg) * (t_ms - before.t) / (after.t - before.t)
