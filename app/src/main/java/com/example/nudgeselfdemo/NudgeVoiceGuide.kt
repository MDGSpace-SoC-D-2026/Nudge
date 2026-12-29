package com.example.nudgeselfdemo

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Speaks each new visual instruction aloud via [TextToSpeech], suppressing
 * duplicate speech when minor UI content updates occur while the user types.
 */
class NudgeVoiceGuide(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var isReady: Boolean = false
    private var pendingUtterance: String? = null
    private var lastSpokenInstruction: String? = null

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val engine = tts ?: return
        
        applyLocale(NudgeSessionController.selectedLocale.value)
        engine.setSpeechRate(0.95f)
        isReady = true

        pendingUtterance?.let { text ->
            pendingUtterance = null
            speakInternal(text)
        }
    }

    fun updateLocale(locale: Locale) {
        if (isReady) {
            applyLocale(locale)
        }
    }

    private fun applyLocale(locale: Locale) {
        val engine = tts ?: return
        val result = engine.setLanguage(locale)
        android.util.Log.d("NudgeTTS", "Set language $locale result: $result")
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            android.util.Log.w("NudgeTTS", "Language $locale not supported, falling back to English")
            engine.setLanguage(Locale.US) // Fallback
        }
    }

    fun speakIfChanged(command: NudgeCommand) {
        val text = command.spokenText().trim()
        if (text.isEmpty() || text == lastSpokenInstruction) return
        lastSpokenInstruction = text

        if (isReady) {
            speakInternal(text)
        } else {
            pendingUtterance = text
        }
    }

    fun stopSpeaking() {
        pendingUtterance = null
        lastSpokenInstruction = null
        if (isReady) {
            tts?.stop()
        }
    }

    fun reset() {
        stopSpeaking()
    }

    fun shutdown() {
        stopSpeaking()
        tts?.shutdown()
        tts = null
        isReady = false
    }

    private fun speakInternal(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nudge_${text.hashCode()}")
    }
}
