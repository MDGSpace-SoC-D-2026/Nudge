package com.example.nudgeselfdemo

import android.graphics.Rect

enum class SwipeDirection {
    LEFT,
    RIGHT,
    UP,
    DOWN
}

/**
 * Commands emitted by [AppFlowDecisionEngine] to guide the user visually and by voice.
 * Nudge never executes clicks or gestures itself.
 */
sealed interface NudgeCommand {

    /** Move the floating pointer to the center of [targetBounds] and show [instruction]. */
    data class Point(
        val targetBounds: Rect,
        val instruction: String
    ) : NudgeCommand

    /** Animate a sliding pointer gesture in [direction] (e.g., across home screen panels). */
    data class SwipeHint(
        val direction: SwipeDirection,
        val instruction: String
    ) : NudgeCommand

    /** Point to an input field while waiting for the user to type using their own keyboard. */
    data class TypeHint(
        val targetBounds: Rect,
        val instruction: String
    ) : NudgeCommand

    /** Workflow finished: display [summary] briefly and dismiss the overlay. */
    data class Done(
        val summary: String
    ) : NudgeCommand
}

fun NudgeCommand.spokenText(): String = when (this) {
    is NudgeCommand.Point -> instruction
    is NudgeCommand.SwipeHint -> instruction
    is NudgeCommand.TypeHint -> instruction
    is NudgeCommand.Done -> summary
}
