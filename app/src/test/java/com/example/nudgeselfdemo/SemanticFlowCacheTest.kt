package com.example.nudgeselfdemo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SemanticFlowCacheTest {

    @Test
    fun embedder_treatsWifeAndSonPhotoGoalsAsSameWorkflow() {
        val wife = GoalEmbedder.embed("I want to send a photo to my wife on WhatsApp")
        val son = GoalEmbedder.embed("send a photo on WhatsApp to my son")
        val sim = GoalEmbedder.cosineSimilarity(wife, son)
        assertTrue("Expected high similarity for wife/son photo goals, got $sim", sim >= 0.90f)
    }

    @Test
    fun embedder_matchesSynonymAndRecipientVariations() {
        val base = GoalEmbedder.embed("I want to send a photo to my grandson on WhatsApp")
        val variant = GoalEmbedder.embed("Help me attach a picture to Rahul on WhatsApp")
        val unrelated = GoalEmbedder.embed("Turn on mobile hotspot in Settings")

        val simVariant = GoalEmbedder.cosineSimilarity(base, variant)
        val simUnrelated = GoalEmbedder.cosineSimilarity(base, unrelated)

        assertTrue("Expected variant similarity >= 0.72, got $simVariant", simVariant >= 0.72f)
        assertTrue("Expected unrelated similarity < 0.35, got $simUnrelated", simUnrelated < 0.35f)
    }

    @Test
    fun cache_rejectsCrossAppMismatch() {
        val cache = SemanticFlowCache(storageFile = null)
        cache.saveWorkflow(
            rawGoal = "Send a photo on WhatsApp to my wife",
            steps = listOf(
                CachedStep(
                    appPackage = "com.whatsapp",
                    command = NudgeActionCommand.POINT,
                    targetResId = "id/input_attach_button",
                    targetDesc = "Attach",
                    instruction = "Tap the Attach button"
                )
            )
        )

        val sameApp = cache.findBestMatch("Send a picture to my son on WhatsApp")
        val diffApp = cache.findBestMatch("Send a picture to my son on Gmail")

        assertNotNull(sameApp)
        assertNull(diffApp)
    }

    @Test
    fun cache_resolvesStepStructurallyByResIdAndPersistsAcrossReload() {
        val tempFile = File.createTempFile("nudge_cache_test", ".dat")
        tempFile.deleteOnExit()

        try {
            val writer = SemanticFlowCache(storageFile = tempFile)
            val saved = writer.saveWorkflow(
                rawGoal = "Send a photo to my wife on WhatsApp",
                steps = listOf(
                    CachedStep(
                        appPackage = "com.whatsapp",
                        command = NudgeActionCommand.POINT,
                        targetResId = "id/input_attach_button",
                        targetDesc = "Attach",
                        targetClass = "ImageButton",
                        instruction = "Tap the Attach paperclip button"
                    ),
                    CachedStep(
                        appPackage = "com.whatsapp",
                        command = NudgeActionCommand.DONE,
                        instruction = "Photo sent!"
                    )
                )
            )
            assertNotNull(saved)

            // Reload into a brand-new instance from disk
            val reader = SemanticFlowCache(storageFile = tempFile)
            assertEquals(1, reader.size())

            val match = reader.findBestMatch("send a photo on WhatsApp to my son")
            assertNotNull(match)

            val liveNodes = listOf(
                UiNodeSnapshot(
                    packageName = "com.whatsapp",
                    className = "android.widget.EditText",
                    text = "Message",
                    viewIdResourceName = "com.whatsapp:id/entry",
                    isEditable = true,
                    isShowingHintText = true
                ),
                UiNodeSnapshot(
                    packageName = "com.whatsapp",
                    className = "android.widget.ImageButton",
                    contentDescription = "Attach",
                    viewIdResourceName = "com.whatsapp:id/input_attach_button",
                    isClickable = true
                )
            )

            val resolved = reader.resolveStep(
                workflow = match!!.workflow,
                startIndex = 0,
                foregroundPackage = "com.whatsapp",
                nodes = liveNodes
            )
            assertNotNull(resolved)
            assertEquals(0, resolved!!.stepIndex)
            assertTrue(resolved.command is NudgeCommand.Point)
            assertEquals("Tap the Attach paperclip button", resolved.command.spokenText())
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun cache_returnsNullForMissingTargetSoCallerFallsBackToGemini() {
        val cache = SemanticFlowCache(storageFile = null)
        val wf = cache.saveWorkflow(
            rawGoal = "Turn on hotspot in Settings",
            steps = listOf(
                CachedStep(
                    appPackage = "com.android.settings",
                    command = NudgeActionCommand.POINT,
                    targetText = "Hotspot & tethering",
                    instruction = "Tap Hotspot & tethering"
                )
            )
        )!!

        val unrelatedScreen = listOf(
            UiNodeSnapshot(
                packageName = "com.android.settings",
                className = "android.widget.TextView",
                text = "Display"
            )
        )

        val resolved = cache.resolveStep(wf, 0, "com.android.settings", unrelatedScreen)
        assertNull(resolved)
    }

    @Test
    fun cache_neverSkipsAheadToDoneOrAutoCompletesFromCache() {
        val cache = SemanticFlowCache(storageFile = null)
        val wf = cache.saveWorkflow(
            rawGoal = "Share location on WhatsApp",
            steps = listOf(
                CachedStep(
                    appPackage = "com.whatsapp",
                    command = NudgeActionCommand.POINT,
                    targetResId = "id/input_attach_button",
                    targetDesc = "Attach",
                    instruction = "Tap the Attach button"
                ),
                CachedStep(
                    appPackage = "com.whatsapp",
                    command = NudgeActionCommand.DONE,
                    instruction = "Your location is shared!"
                )
            )
        )!!

        val unrelatedWhatsAppScreen = listOf(
            UiNodeSnapshot(
                packageName = "com.whatsapp",
                className = "android.widget.TextView",
                text = "Chats"
            )
        )

        // When Attach is missing during a transition, do NOT skip ahead to DONE.
        assertNull(cache.resolveStep(wf, 0, "com.whatsapp", unrelatedWhatsAppScreen))
        // Even at the DONE step itself, return null so Gemini verifies completion.
        assertNull(cache.resolveStep(wf, 1, "com.whatsapp", unrelatedWhatsAppScreen))
    }
}
