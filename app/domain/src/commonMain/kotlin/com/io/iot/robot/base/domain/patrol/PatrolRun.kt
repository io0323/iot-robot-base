package com.io.iot.robot.base.domain.patrol

enum class RunResult { COMPLETED, RETURN_FAILED, CANCELLED, SAFETY_STOP, POWER_LOSS, UNKNOWN }

enum class MissReason { NOT_FOUND, BLOCKED, LOST, LOW_BATTERY, UNKNOWN }

/** 巡回の1回分。 */
data class PatrolRun(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    /** 単調時計で測った時間。電源が切れた巡回では null。 */
    val durationMs: Long?,
    /** 終わっていなければ null。 */
    val result: RunResult?,
    /** 電池が少なくなり、残りの地点を飛ばして戻った。 */
    val earlyReturn: Boolean,
    /** false なら、本体の時計が合う前に始めた。日時を信じられない。 */
    val clockSynced: Boolean,
) {
    val isFinished: Boolean get() = result != null && endedAtMs != null
}

data class PatrolVisit(
    val id: String,
    /** 何番目の地点か（0から）。 */
    val seq: Int,
    val waypointName: String,
    val markerId: Int,
    val reached: Boolean,
    /** 着けなかった理由。着いたら null。 */
    val reason: MissReason?,
    val tempC: Double?,
    val humidPct: Double?,
    val abnormal: Boolean,
    val photoId: String?,
    val visitedAtMs: Long,
)

data class RunDetails(
    val run: PatrolRun,
    val visits: List<PatrolVisit>,
) {
    /**
     * 保存できなかった地点がある。total は地点の数で、分からなければ null。
     *
     * 知らせ（not_saved）は、切断中に出ると届かない。番号が飛んでいることでも気づけるようにする。
     */
    fun lacksVisits(total: Int? = null): Boolean {
        // 途中で終わった巡回では、残りの地点がないのは正しい
        val visitedAll = run.result == RunResult.COMPLETED || run.result == RunResult.RETURN_FAILED
        val expected = total?.takeIf { visitedAll } ?: ((visits.maxOfOrNull { it.seq } ?: -1) + 1)
        return visits.size < expected
    }
}

data class RunPage(
    val runs: List<PatrolRun>,
    /** 続きを読むときの before。最後なら null。 */
    val next: String?,
)
