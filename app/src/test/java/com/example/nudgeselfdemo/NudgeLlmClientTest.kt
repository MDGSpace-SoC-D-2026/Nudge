package com.example.nudgeselfdemo

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NudgeLlmClientTest {

    @Test
    fun serialize_dropsLayoutWrappersButKeepsResIdButtonsAndDescOnlyControls() {
        val nodes = listOf(
            // Pure layout wrapper with res_id -> should be dropped from prompt JSON
            UiNodeSnapshot(
                packageName = "com.whatsapp",
                className = "android.widget.FrameLayout",
                viewIdResourceName = "com.whatsapp:id/action_bar_root",
                boundsInScreen = Rect(0, 0, 1080, 2392)
            ),
            // Empty WhatsApp EditText reporting hint inside text via isShowingHintText
            UiNodeSnapshot(
                packageName = "com.whatsapp",
                className = "android.widget.EditText",
                text = "Message",
                hintText = "",
                viewIdResourceName = "com.whatsapp:id/entry",
                boundsInScreen = Rect(158, 2225, 491, 2309),
                isEditable = true,
                isClickable = true,
                isShowingHintText = true
            ),
            // Unlabeled clickable button identifiable only by res_id (like MIUI Home widget)
            UiNodeSnapshot(
                packageName = "com.miui.home",
                className = "android.widget.FrameLayout",
                viewIdResourceName = "com.google.android.googlequicksearchbox:id/gmail_button",
                boundsInScreen = Rect(110, 425, 308, 558),
                isClickable = true
            ),
            // Non-clickable touch-hold button with description only (WhatsApp voice note button)
            UiNodeSnapshot(
                packageName = "com.whatsapp",
                className = "android.widget.ImageButton",
                contentDescription = "Voice message, Button.",
                viewIdResourceName = "com.whatsapp:id/voice_note_btn",
                boundsInScreen = Rect(919, 2197, 1054, 2332),
                isClickable = false
            )
        )

        val serialized = UiTreeSerializer.serialize(
            goal = "Attach a photo",
            history = listOf("Opened chat"),
            appPackage = "com.whatsapp",
            nodes = nodes
        )

        assertEquals(3, serialized.nodeCount)
        assertFalse(serialized.hasPasswordField)
        assertFalse(serialized.json.contains("action_bar_root"))
        assertTrue(serialized.json.contains("\"hint\":\"Message\""))
        assertFalse(serialized.json.contains("\"text\":\"Message\""))
        assertTrue(serialized.json.contains("\"res_id\":\"id/gmail_button\""))
        assertTrue(serialized.json.contains("\"res_id\":\"id/voice_note_btn\""))
        assertEquals(setOf(1, 2, 3), serialized.validIds)
    }

    @Test
    fun serialize_flagsPasswordFieldForLocalStop() {
        val nodes = listOf(
            UiNodeSnapshot(
                packageName = "com.example.bank",
                className = "android.widget.EditText",
                hintText = "Enter PIN",
                boundsInScreen = Rect(100, 500, 900, 620),
                isEditable = true,
                isPassword = true
            )
        )

        val serialized = UiTreeSerializer.serialize(
            goal = "Log in",
            history = emptyList(),
            appPackage = "com.example.bank",
            nodes = nodes
        )

        assertTrue(serialized.hasPasswordField)
    }

    @Test
    fun parseAndValidateResponse_acceptsValidPointAndSwipe() {
        val point = GeminiNudgeClient.parseAndValidateResponse(
            """{"command":"POINT","node_id":2,"direction":null,"instruction":"Tap the Attach button"}""",
            validIds = setOf(1, 2, 3)
        )
        assertEquals(NudgeActionCommand.POINT, point?.command)
        assertEquals(2, point?.nodeId)
        assertNull(point?.direction)

        val swipe = GeminiNudgeClient.parseAndValidateResponse(
            "```json\n{\"command\":\"SWIPE_HINT\",\"node_id\":null,\"direction\":\"UP\",\"instruction\":\"Scroll down to see more settings\"}\n```",
            validIds = setOf(1, 2, 3)
        )
        assertEquals(NudgeActionCommand.SWIPE_HINT, swipe?.command)
        assertNull(swipe?.nodeId)
        assertEquals(SwipeDirection.UP, swipe?.direction)
    }

    @Test
    fun parseAndValidateResponse_degradesHallucinatedNodeIdToFallback() {
        val invalid = GeminiNudgeClient.parseAndValidateResponse(
            """{"command":"POINT","node_id":99,"direction":null,"instruction":"Tap Send"}""",
            validIds = setOf(1, 2, 3)
        )
        assertEquals(NudgeActionCommand.FALLBACK, invalid?.command)
        assertNull(invalid?.nodeId)
    }

    @Test
    fun requestNextStep_shortCircuitsLocallyWhenPasswordFieldPresent() {
        val client = GeminiNudgeClient(apiKey = "")
        val screen = SerializedScreen(
            json = "{}",
            nodeBounds = emptyMap(),
            validIds = emptySet(),
            hasPasswordField = true,
            nodeCount = 0
        )

        val result = client.requestNextStep(screen)
        assertTrue(result is GeminiResult.Success)
        assertEquals(
            NudgeActionCommand.STOP,
            (result as GeminiResult.Success).response.command
        )
    }

    @Test
    fun extractCandidateText_readsNestedGeminiResponse() {
        val raw = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"command\":\"TYPE_HINT\",\"node_id\":1,\"direction\":null,\"instruction\":\"Type your message\"}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val text = GeminiNudgeClient.extractCandidateText(raw)
        val parsed = GeminiNudgeClient.parseAndValidateResponse(text.orEmpty(), setOf(1))
        assertEquals(NudgeActionCommand.TYPE_HINT, parsed?.command)
        assertEquals(1, parsed?.nodeId)
        assertEquals("Type your message", parsed?.instruction)
    }
}
