package com.example.nudgeselfdemo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NudgeTreeFilterTest {

    @Test
    fun shouldKeepNode_keepsVisibleInteractiveNodes() {
        // Editable node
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

        // Clickable node
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = true,
                isLongClickable = false,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )

        // Focused node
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
                isEditable = false,
                isFocused = true,
                isPassword = false
            )
        )

        // Password node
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
                isEditable = false,
                isFocused = false,
                isPassword = true
            )
        )
    }

    @Test
    fun shouldKeepNode_keepsCheckableAndLongClickableControls() {
        // Long clickable control
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = true,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )

        // Checkable control
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = false,
                isCheckable = true,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )
    }

    @Test
    fun shouldKeepNode_keepsNodeWithTextHintDescOrResourceId() {
        // Text
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "Settings",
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

        // Hint text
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

        // Content description
        assertTrue(
            NudgeAccessibilityService.shouldKeepNode(
                hasNonEmptyBounds = true,
                text = "",
                hintText = "",
                contentDescription = "Search icon",
                viewIdResourceName = "",
                isClickable = false,
                isLongClickable = false,
                isCheckable = false,
                isEditable = false,
                isFocused = false,
                isPassword = false
            )
        )

        // Resource ID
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
    fun shouldKeepNode_dropsDecorativeNonInteractiveContainers() {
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
    fun shouldKeepNode_dropsZeroAreaOrInvisibleBoundsNode() {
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
