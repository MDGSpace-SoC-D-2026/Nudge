package com.example.nudgeselfdemo

import android.graphics.Rect

data class UiNodeSnapshot(
    val packageName: String,
    val className: String = "",
    val text: String = "",
    val hintText: String = "",
    val contentDescription: String = "",
    val viewIdResourceName: String = "",
    val boundsInScreen: Rect = Rect(),
    val isClickable: Boolean = false,
    val isLongClickable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEditable: Boolean = false,
    val isFocused: Boolean = false,
    val isPassword: Boolean = false,
    val isVisibleToUser: Boolean = true,
    val isShowingHintText: Boolean = false
) {
    /** User-entered text, stripping placeholder hint text when reported by the system. */
    val effectiveText: String
        get() {
            if (isShowingHintText) return ""
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            if (hintText.isNotBlank() && trimmed.equals(hintText.trim(), ignoreCase = true)) {
                return ""
            }
            return trimmed
        }

    val labelText: String
        get() = text.ifBlank { contentDescription }
}

enum class NudgeActionCommand {
    POINT,
    TYPE_HINT,
    SWIPE_HINT,
    DONE,
    STOP,
    FALLBACK
}

/**
 * Validated structured response returned by the cloud LLM following the Nudge v1 schema.
 */
data class NudgeLlmResponse(
    val command: NudgeActionCommand,
    val nodeId: Int?,
    val direction: SwipeDirection?,
    val instruction: String
) {
    /**
     * Ensures the model never references a hallucinated `node_id` or missing `direction`.
     * Invalid outputs degrade safely to [NudgeActionCommand.FALLBACK].
     */
    fun validate(validIds: Set<Int>): NudgeLlmResponse {
        val cleanInstruction = instruction.trim()
            .ifEmpty { "I'm not sure what to tap next. Try scrolling or clarify your goal." }

        return when (command) {
            NudgeActionCommand.POINT, NudgeActionCommand.TYPE_HINT -> {
                if (nodeId != null && nodeId in validIds) {
                    copy(direction = null, instruction = cleanInstruction)
                } else {
                    NudgeLlmResponse(
                        command = NudgeActionCommand.FALLBACK,
                        nodeId = null,
                        direction = null,
                        instruction = "I couldn't confidently match a control on this screen."
                    )
                }
            }
            NudgeActionCommand.SWIPE_HINT -> {
                if (direction != null) {
                    copy(nodeId = null, instruction = cleanInstruction)
                } else {
                    NudgeLlmResponse(
                        command = NudgeActionCommand.FALLBACK,
                        nodeId = null,
                        direction = null,
                        instruction = "Try scrolling slightly so I can see the next control."
                    )
                }
            }
            NudgeActionCommand.DONE,
            NudgeActionCommand.STOP,
            NudgeActionCommand.FALLBACK -> copy(
                nodeId = null,
                direction = null,
                instruction = cleanInstruction
            )
        }
    }

    /**
     * Converts a validated response into a visual/voice [NudgeCommand] using the local
     * `nodeBounds` map. Returns `null` only if a target rectangle is unexpectedly missing.
     */
    fun toNudgeCommand(nodeBounds: Map<Int, Rect>): NudgeCommand? = when (command) {
        NudgeActionCommand.POINT -> {
            val rect = nodeId?.let { nodeBounds[it] } ?: return null
            NudgeCommand.Point(rect, instruction)
        }
        NudgeActionCommand.TYPE_HINT -> {
            val rect = nodeId?.let { nodeBounds[it] } ?: return null
            NudgeCommand.TypeHint(rect, instruction)
        }
        NudgeActionCommand.SWIPE_HINT -> {
            val dir = direction ?: return null
            NudgeCommand.SwipeHint(dir, instruction)
        }
        NudgeActionCommand.DONE -> NudgeCommand.Done(instruction)
        // STOP and FALLBACK both safely clear any pointer target and present calm guidance.
        NudgeActionCommand.STOP,
        NudgeActionCommand.FALLBACK -> NudgeCommand.Done(instruction)
    }
}
