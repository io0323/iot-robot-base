package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.robot.RobotConstants.Patrol

/** 巡回を始めて、戻ってくる場所。写真も計測もしない。 */
data class RouteHome(
    val name: String,
    val markerId: Int,
)

/** しきい値は、なければ null。その値では異常と判定しない。 */
data class Waypoint(
    val id: String,
    val name: String,
    val markerId: Int,
    val tempMin: Double?,
    val tempMax: Double?,
    val humidMin: Double?,
    val humidMax: Double?,
    val warnActionId: String,
)

/** 巡回の設定。revision は本体の版で、保存するときは、編集の元にした値を送る。 */
data class Route(
    val revision: Int,
    val home: RouteHome?,
    val waypoints: List<Waypoint>,
) {
    /** 出発点と、1つ以上の地点がある。 */
    val isComplete: Boolean get() = home != null && waypoints.isNotEmpty()

    val canAdd: Boolean get() = waypoints.size < Patrol.MAX_WAYPOINTS

    /** 版のほかが同じ。版だけの違いを、変更とみなさない。 */
    fun sameAs(other: Route): Boolean = copy(revision = other.revision) == other

    fun withHome(name: String): Route = if (home != null) this else copy(home = RouteHome(name, freeMarkerId()))

    /** 使っていない番号のうち、いちばん小さいものを選ぶ。 */
    fun add(
        id: String,
        name: String,
        warnActionId: String,
    ): Route {
        if (!canAdd) {
            return this
        }
        val added =
            Waypoint(
                id = id,
                name = name,
                markerId = freeMarkerId(),
                tempMin = null,
                tempMax = null,
                humidMin = null,
                humidMax = null,
                warnActionId = warnActionId,
            )
        return copy(waypoints = waypoints + added)
    }

    fun change(
        id: String,
        change: (Waypoint) -> Waypoint,
    ): Route = copy(waypoints = waypoints.map { if (it.id == id) change(it) else it })

    fun remove(id: String): Route = copy(waypoints = waypoints.filterNot { it.id == id })

    /** 範囲の外へは動かさない。出発点は動かせない。 */
    fun move(
        id: String,
        steps: Int,
    ): Route {
        val from = waypoints.indexOfFirst { it.id == id }
        if (from < 0) {
            return this
        }
        val to = (from + steps).coerceIn(waypoints.indices)
        val moved = waypoints.toMutableList()
        moved.add(to, moved.removeAt(from))
        return copy(waypoints = moved)
    }

    private fun freeMarkerId(): Int {
        val used = waypoints.map { it.markerId } + listOfNotNull(home?.markerId)
        return (Patrol.MARKER_ID_MIN..Patrol.MARKER_ID_MAX).first { it !in used }
    }

    companion object {
        /** 本体にまだ保存していないときと同じ形。 */
        val EMPTY = Route(revision = 0, home = null, waypoints = emptyList())
    }
}
