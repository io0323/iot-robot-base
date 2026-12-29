package com.io.iot.robot.base.domain.action

/** 編集中の定義と、元に戻すための前の定義。 */
data class ActionHistory(
    val current: ActionDefinition,
    private val past: List<ActionDefinition> = emptyList(),
    private val gesture: Any? = null,
) {
    val canUndo: Boolean get() = past.isNotEmpty()

    /**
     * 変更を加える。
     *
     * 1回のドラッグや、続けて打った文字を1回で戻せるように、同じ gesture が続く間は1つの変更とみなす。
     */
    fun edit(
        next: ActionDefinition,
        gesture: Any? = null,
    ): ActionHistory =
        when {
            next == current -> this
            gesture != null && gesture == this.gesture -> copy(current = next)
            else -> ActionHistory(next, (past + current).takeLast(MAX_UNDO), gesture)
        }

    fun undo(): ActionHistory = if (canUndo) ActionHistory(past.last(), past.dropLast(1)) else this

    companion object {
        const val MAX_UNDO = 50
    }
}
