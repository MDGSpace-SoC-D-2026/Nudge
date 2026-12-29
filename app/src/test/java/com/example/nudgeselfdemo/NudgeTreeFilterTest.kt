package com.example.nudgeselfdemo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NudgeTreeFilterTest {

    @Test
    fun shouldKeepNode_keepsEmptyEditableMessageBox() {
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = false,
                isCheckable = false,
                isEditable = true,
                isFocused = false,
                isPassword = false
            )
        )
    }

    @Test
    fun shouldKeepNode_keepsNodeWithOnlyHintOrResourceId() {
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "Message",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = false,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "com.whatsapp:id/entry",
                isClickable = false,
                isLongClickable = false,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )
    }

    @Test
    fun shouldKeepNode_dropsEmptyDecorativeContainer() {
        assertFalse(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = false,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )
    }

    @Test
    fun shouldKeepNode_dropsZeroSizeNode() {
        assertFalse(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = false,
                text = "Message",
                hintText = "Message",
                contentDescription = "Send",
                viewIdResourceName = "com.whatsapp:id/entry",
                isClickable = true,
                isLongClickable = true,
                isCheckable = true,
                isEditable = true,
                isFocused = true,
                isPassword = true
            )
        )
    }
}
