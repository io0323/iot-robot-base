package com.io.iot.robot.base.domain.patrol

import com.io.iot.robot.base.domain.action.SavedAction
import com.io.iot.robot.base.domain.action.characterCount
import com.io.iot.robot.base.domain.robot.RobotConstants.Action
import com.io.iot.robot.base.domain.robot.RobotConstants.Patrol

/** 不合格の理由。決まりは 31-protocol.md の「PUT /v1/route」。field は、本体の応答の path の項目。 */
enum class RouteRule(
    internal val field: String,
) {
    NAME_LENGTH("name"),
    NAME_CHARACTERS("name"),
    MARKER_RANGE("marker_id"),
    WAYPOINT_COUNT("waypoints"),
    ID_FORMAT("id"),
    WARN_FORMAT("warn_action_id"),
    ID_USED_TWICE("id"),
    MARKER_USED_TWICE("marker_id"),
    TEMP_ORDER("temp_min"),
    HUMID_ORDER("humid_min"),
    WARN_MISSING("warn_action_id"),
    WARN_DRIVES("warn_action_id"),
}

sealed interface RoutePlace {
    data object Whole : RoutePlace

    data object Home : RoutePlace

    data class Point(
        val index: Int,
    ) : RoutePlace
}

data class RouteProblem(
    val rule: RouteRule,
    val place: RoutePlace,
) {
    /** 本体の応答の path と同じ書き方。 */
    val path: String
        get() =
            when (place) {
                RoutePlace.Whole -> rule.field
                RoutePlace.Home -> "home.${rule.field}"
                is RoutePlace.Point -> "waypoints[${place.index}].${rule.field}"
            }
}

/**
 * 不合格の点をすべて返す。空なら合格。
 *
 * 本体は最初の1件だけを返す。それと同じものが先頭に来るように、同じ順番で調べる。
 * actions は本体のアクション。まだ読めていなければ null とし、警告アクションは本体に任せる。
 */
fun Route.problems(actions: List<SavedAction>?): List<RouteProblem> =
    valueProblems() + sharedProblems() + orderProblems() + warningProblems(actions)

/** 警告に選べるアクション。異常を知らせる間に、車体を動かさない。 */
fun List<SavedAction>.forWarning(): List<SavedAction> = filterNot { it.definition.drives }

private fun Route.valueProblems(): List<RouteProblem> =
    buildList {
        home?.let {
            addAll(nameProblems(it.name, RoutePlace.Home))
            addAll(markerProblems(it.markerId, RoutePlace.Home))
        }
        if (waypoints.size > Patrol.MAX_WAYPOINTS) {
            add(RouteProblem(RouteRule.WAYPOINT_COUNT, RoutePlace.Whole))
        }
        waypoints.forEachIndexed { index, waypoint ->
            val place = RoutePlace.Point(index)
            if (!isId(waypoint.id)) add(RouteProblem(RouteRule.ID_FORMAT, place))
            addAll(nameProblems(waypoint.name, place))
            addAll(markerProblems(waypoint.markerId, place))
            if (!isId(waypoint.warnActionId)) add(RouteProblem(RouteRule.WARN_FORMAT, place))
        }
    }

private fun nameProblems(
    name: String,
    place: RoutePlace,
) = buildList {
    if (name.characterCount() !in 1..Patrol.NAME_MAX_CHARS) add(RouteProblem(RouteRule.NAME_LENGTH, place))
    if ('\u0000' in name) add(RouteProblem(RouteRule.NAME_CHARACTERS, place))
}

private fun markerProblems(
    markerId: Int,
    place: RoutePlace,
) = buildList {
    if (markerId !in Patrol.MARKER_ID_MIN..Patrol.MARKER_ID_MAX) add(RouteProblem(RouteRule.MARKER_RANGE, place))
}

private fun isId(id: String) = id.characterCount() in 1..Action.ID_MAX_CHARS && '\u0000' !in id

private fun Route.sharedProblems(): List<RouteProblem> =
    buildList {
        waypoints.forEachIndexed { index, waypoint ->
            if (waypoints.count { it.id == waypoint.id } > 1) {
                add(RouteProblem(RouteRule.ID_USED_TWICE, RoutePlace.Point(index)))
            }
        }
        val markers = waypoints.map { it.markerId } + listOfNotNull(home?.markerId)

        fun shared(markerId: Int) = markers.count { it == markerId } > 1
        waypoints.forEachIndexed { index, waypoint ->
            if (shared(waypoint.markerId)) {
                add(RouteProblem(RouteRule.MARKER_USED_TWICE, RoutePlace.Point(index)))
            }
        }
        // 本体は地点の側だけを返す。画面では、重なった相手の行も示す
        if (home != null && shared(home.markerId)) {
            add(RouteProblem(RouteRule.MARKER_USED_TWICE, RoutePlace.Home))
        }
    }

private fun Route.orderProblems(): List<RouteProblem> =
    buildList {
        waypoints.forEachIndexed { index, waypoint ->
            val place = RoutePlace.Point(index)
            if (isReversed(waypoint.tempMin, waypoint.tempMax)) add(RouteProblem(RouteRule.TEMP_ORDER, place))
            if (isReversed(waypoint.humidMin, waypoint.humidMax)) add(RouteProblem(RouteRule.HUMID_ORDER, place))
        }
    }

private fun isReversed(
    low: Double?,
    high: Double?,
) = low != null && high != null && low > high

private fun Route.warningProblems(actions: List<SavedAction>?): List<RouteProblem> {
    if (actions == null) {
        return emptyList()
    }
    return waypoints.mapIndexedNotNull { index, waypoint ->
        val action = actions.firstOrNull { it.definition.id == waypoint.warnActionId }
        val rule =
            when {
                // 決まりに合わない id は、別の理由として示してある
                !isId(waypoint.warnActionId) -> null

                action == null -> RouteRule.WARN_MISSING

                action.definition.drives -> RouteRule.WARN_DRIVES

                else -> null
            }
        rule?.let { RouteProblem(it, RoutePlace.Point(index)) }
    }
}
