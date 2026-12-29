package com.example.nudgeselfdemo

import android.graphics.Rect

/**
 * Compact JSON payload produced from live accessibility nodes, paired with the
 * local `id -> Rect` map so screen coordinates never need to be sent to the cloud LLM.
 */
data class SerializedScreen(
    val json: String,
    val nodeBounds: Map<Int, Rect>,
    val validIds: Set<Int>,
    val hasPasswordField: Boolean,
    val nodeCount: Int
)

/**
 * Converts [UiNodeSnapshot] items into the compact Nudge v1 JSON schema.
 *
 * Filtering rules reflect real-device logs from WhatsApp and MIUI Home:
 * - Drops pure layout wrapper containers (no text/hint/desc and no interactive flags)
 *   even when they carry a resource ID, cutting LLM token usage roughly in half.
 * - Keeps unlabeled interactive controls that only have a resource ID (e.g. `gmail_button`).
 * - Keeps non-clickable nodes with meaningful accessibility descriptions (e.g. `voice_note_btn`).
 * - Normalizes `isShowingHintText=true` placeholders into `hint` instead of `text`.
 */
object UiTreeSerializer {

    fun serialize(
        goal: String,
        history: List<String>,
        appPackage: String,
        nodes: List<UiNodeSnapshot>,
        maxNodes: Int = 180
    ): SerializedScreen {
        val nodeBounds = LinkedHashMap<Int, Rect>()
        val validIds = LinkedHashSet<Int>()
        var hasPasswordField = false
        val nodeObjects = ArrayList<String>(minOf(nodes.size, maxNodes))

        var nextId = 1
        for (node in nodes) {
            if (!node.isVisibleToUser || node.boundsInScreen.isEmpty) continue
            if (node.isPassword) {
                hasPasswordField = true
            }
            if (!shouldIncludeInPrompt(node)) continue
            if (nodeObjects.size >= maxNodes) break

            val id = nextId++
            nodeBounds[id] = node.boundsInScreen
            validIds.add(id)

            val shortCls = node.className.substringAfterLast('.')
            val shortResId = shortenResourceId(node.viewIdResourceName)

            val effectiveHint = when {
                node.hintText.isNotBlank() -> node.hintText.trim()
                node.isShowingHintText && node.text.isNotBlank() -> node.text.trim()
                else -> ""
            }
            val effectiveText = if (node.isShowingHintText) "" else node.text.trim()
            val effectiveDesc = node.contentDescription.trim()

            val fields = ArrayList<String>(11)
            fields.add("\"id\":$id")
            if (shortCls.isNotEmpty()) fields.add("\"cls\":\"${escapeJson(shortCls)}\"")
            if (effectiveText.isNotEmpty()) fields.add("\"text\":\"${escapeJson(effectiveText)}\"")
            if (effectiveHint.isNotEmpty()) fields.add("\"hint\":\"${escapeJson(effectiveHint)}\"")
            if (effectiveDesc.isNotEmpty()) fields.add("\"desc\":\"${escapeJson(effectiveDesc)}\"")
            if (shortResId.isNotEmpty()) fields.add("\"res_id\":\"${escapeJson(shortResId)}\"")
            if (node.isClickable) fields.add("\"clickable\":true")
            if (node.isEditable) fields.add("\"editable\":true")
            if (node.isFocused) fields.add("\"focused\":true")
            if (node.isCheckable) fields.add("\"checked\":${node.isChecked}")
            if (node.isPassword) fields.add("\"password\":true")

            nodeObjects.add("{${fields.joinToString(",")}}")
        }

        val historyJson = history.joinToString(",") { "\"${escapeJson(it)}\"" }
        val json = buildString {
            append('{')
            append("\"goal\":\"").append(escapeJson(goal.trim())).append("\",")
            append("\"history\":[").append(historyJson).append("],")
            append("\"app\":\"").append(escapeJson(appPackage)).append("\",")
            append("\"nodes\":[").append(nodeObjects.joinToString(",")).append(']')
            append('}')
        }

        return SerializedScreen(
            json = json,
            nodeBounds = nodeBounds,
            validIds = validIds,
            hasPasswordField = hasPasswordField,
            nodeCount = nodeObjects.size
        )
    }

    internal fun shouldIncludeInPrompt(node: UiNodeSnapshot): Boolean {
        val hasLabel = node.text.isNotBlank() ||
            node.hintText.isNotBlank() ||
            node.contentDescription.isNotBlank()
        val isInteractive = node.isEditable ||
            node.isClickable ||
            node.isLongClickable ||
            node.isCheckable ||
            node.isFocused ||
            node.isPassword
        return hasLabel || isInteractive
    }

    internal fun shortenResourceId(fullResId: String): String {
        if (fullResId.isBlank()) return ""
        val idx = fullResId.indexOf(":id/")
        return if (idx >= 0) {
            "id/${fullResId.substring(idx + 4)}"
        } else {
            fullResId.substringAfterLast('/')
        }
    }

    internal fun escapeJson(value: String): String = buildString(value.length + 4) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
    }
}
