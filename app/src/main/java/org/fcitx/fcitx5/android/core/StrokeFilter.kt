/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.core

/**
 * Identity of the unfiltered composition, not of an individual appended stroke.
 * inputSession is the Android editor generation, never librime's reusable native session ID.
 */
data class StrokeActionContext(val inputSession: Long, val epoch: Long)

enum class StrokeOperation(val code: String) {
    HORIZONTAL("h"), VERTICAL("s"), LEFT_FALLING("p"), DOT("n"), TURN("z"),
    UNDO("undo"), CLEAR("clear")
}

data class StrokeActionTarget(val context: StrokeActionContext, val operation: StrokeOperation)

data class StrokeFilterState(
    val sequence: String = "",
    val available: Boolean = false,
    val truncated: Boolean = false,
    val context: StrokeActionContext = StrokeActionContext(0, 0),
)

/** Kept independent of UI and native so that stale-editor admission can be tested. */
internal object StrokeActionGuard {
    fun accepts(
        target: StrokeActionTarget,
        state: StrokeFilterState,
        inputSession: Long,
        ready: Boolean,
        acceptsInput: Boolean,
    ): Boolean = ready && acceptsInput && target.context.inputSession == inputSession &&
        target.context == state.context && when (target.operation) {
            StrokeOperation.CLEAR -> true // Also invalidates a pending gesture during a layout switch.
            StrokeOperation.UNDO -> state.sequence.isNotEmpty()
            else -> state.available
        }
}
