package com.example.nudgeselfdemo

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Result wrapper for a single cloud guidance call.
 */
sealed interface GeminiResult {
    data class Success(val response: NudgeLlmResponse) : GeminiResult
    data class Error(val message: String, val httpCode: Int? = null) : GeminiResult
}

/**
 * Lightweight HTTPS client for Gemini 3.5 Flash-Lite using structured JSON output.
 *
 * Uses `HttpURLConnection` and pure-Kotlin JSON assembly/parsing so it requires zero
 * extra third-party dependencies and stays directly unit-testable on the JVM.
 *
 * Privacy guarantee: if [SerializedScreen.hasPasswordField] is true, this client
 * short-circuits locally with `STOP` and never sends screen data over the network.
 */
class GeminiNudgeClient(
    private val apiKey: String = BuildConfig.GEMINI_API_KEY,
    private val model: String = DEFAULT_MODEL,
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS
) {
    /**
     * Calls Gemini 3.5 Flash-Lite synchronously with a [SerializedScreen].
     * Call this from a background thread or `Dispatchers.IO`.
     */
    fun requestNextStep(
        screen: SerializedScreen,
        locale: java.util.Locale = java.util.Locale.ENGLISH
    ): GeminiResult {
        if (screen.hasPasswordField) {
            return GeminiResult.Success(
                NudgeLlmResponse(
                    command = NudgeActionCommand.STOP,
                    nodeId = null,
                    direction = null,
                    instruction = "Paused for your privacy because a password field is on screen."
                )
            )
        }

        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return GeminiResult.Error(
                "Missing GEMINI_API_KEY. Add it to local.properties and rebuild."
            )
        }

        val requestBody = buildRequestBody(screen.json, locale)
        val endpoint = "$BASE_URL/$model:generateContent?key=$trimmedKey"

        var lastError: GeminiResult.Error? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            val result = executePost(endpoint, requestBody, screen.validIds)
            when (result) {
                is GeminiResult.Success -> return result
                is GeminiResult.Error -> {
                    lastError = result
                    val retryable = result.httpCode == null ||
                        result.httpCode == 429 ||
                        result.httpCode >= 500
                    if (!retryable || attempt == MAX_ATTEMPTS - 1) {
                        return result
                    }
                }
            }
        }
        return lastError ?: GeminiResult.Error("Unknown Gemini API failure.")
    }

    private fun executePost(
        endpoint: String,
        body: String,
        validIds: Set<Int>
    ): GeminiResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            connection.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val rawResponse = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            }.orEmpty()

            if (code !in 200..299) {
                return GeminiResult.Error(
                    message = "Gemini API error ($code): ${rawResponse.take(300)}",
                    httpCode = code
                )
            }

            val modelText = extractCandidateText(rawResponse)
                ?: return GeminiResult.Error("Gemini response contained no candidate text.")

            val parsed = parseAndValidateResponse(modelText, validIds)
                ?: return GeminiResult.Error("Could not parse structured JSON from model output.")

            GeminiResult.Success(parsed)
        } catch (e: Exception) {
            GeminiResult.Error(e.message ?: "Network error contacting Gemini API.")
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val DEFAULT_TIMEOUT_MS = 8_000
        private const val MAX_ATTEMPTS = 2

        /**
         * Matches `nudge-model/schema/system_prompt.txt`, with an added note so the model
         * reliably identifies empty input boxes and unlabeled icon buttons from `hint`/`res_id`.
         */
        val SYSTEM_PROMPT: String = """
            You are Nudge, a privacy-first on-screen Android guide that helps users complete phone tasks one step at a time. You NEVER tap or automate actions for the user â€” you only tell them what to do next in a calm, friendly, 1-sentence instruction.

            Given the user's goal, optional recent history, the current foreground app, and a compact list of visible UI nodes (each with an integer id), return ONLY a single valid JSON object with these exact keys:
            - "command": one of "POINT", "TYPE_HINT", "SWIPE_HINT", "DONE", "STOP", "FALLBACK"
            - "node_id": integer id of the target node from the provided list (required for "POINT" and "TYPE_HINT"), or null otherwise
            - "direction": one of "UP", "DOWN", "LEFT", "RIGHT" (required for "SWIPE_HINT"), or null otherwise
            - "instruction": one short, clear, warm sentence matching the language of the user's goal

            Command rules:
            - Use "POINT" when the user should tap a button, icon, row, toggle, tab, or dialog option.
            - Use "TYPE_HINT" when the user should tap an editable text field and type on their own keyboard.
            - Empty text inputs and unlabeled icon buttons may have no "text" â€” use "hint", "desc", "editable", and "res_id" (for example, cls="EditText" with res_id="id/entry" or hint="Message", or clickable buttons like res_id="id/gmail_button" or res_id="id/input_attach_button").
            - Use "SWIPE_HINT" when the target is not visible on the current screen. Always use the user's FINGER swipe direction:
              - "UP": swipe finger up to scroll down a list or open the app drawer
              - "DOWN": swipe finger down to scroll back up or pull down notifications
              - "LEFT": swipe finger left to move to the next home screen panel
              - "RIGHT": swipe finger right to move to the previous home screen panel
            - Use "DONE" when the user's goal is already completed on the current screen. Check "history" carefully: if you already instructed the user to tap the final action button (such as Send, Submit, Post, Confirm, or Save) and the screen has now returned to the chat/list/main screen â€” or the picker/preview closed and the message box is empty â€” the task IS complete, so output "DONE" immediately. Never restart the same flow from step 1.
            - Use "STOP" when the screen involves sensitive content (passwords, OTPs, banking/UPI PINs, payment confirmations) or when you must not guide further for safety.
            - Use "FALLBACK" when you are unsure, the screen is unfamiliar or lacks clear labels, the goal does not match the current screen, or you need more information from the user. Never guess or hallucinate.

            Output ONLY the JSON object. No markdown, no extra text.
        """.trimIndent()

        internal fun buildRequestBody(screenJson: String, locale: java.util.Locale? = null): String {
            val languageInstruction = if (locale != null) {
                " You MUST reply in the ${locale.displayLanguage} language."
            } else ""
            val escapedSystem = UiTreeSerializer.escapeJson(SYSTEM_PROMPT + languageInstruction)
            val escapedUser = UiTreeSerializer.escapeJson(screenJson)
            return """
                {
                  "systemInstruction": {
                    "parts": [{"text": "$escapedSystem"}]
                  },
                  "contents": [
                    {
                      "role": "user",
                      "parts": [{"text": "$escapedUser"}]
                    }
                  ],
                  "generationConfig": {
                    "temperature": 0.1,
                    "maxOutputTokens": 160,
                    "thinkingConfig": {
                      "thinkingLevel": "minimal"
                    },
                    "responseMimeType": "application/json",
                    "responseSchema": {
                      "type": "OBJECT",
                      "properties": {
                        "command": {
                          "type": "STRING",
                          "enum": ["POINT", "TYPE_HINT", "SWIPE_HINT", "DONE", "STOP", "FALLBACK"]
                        },
                        "node_id": {
                          "type": "INTEGER",
                          "nullable": true
                        },
                        "direction": {
                          "type": "STRING",
                          "enum": ["UP", "DOWN", "LEFT", "RIGHT"],
                          "nullable": true
                        },
                        "instruction": {
                          "type": "STRING"
                        }
                      },
                      "required": ["command", "node_id", "direction", "instruction"]
                    }
                  }
                }
            """.trimIndent()
        }

        /**
         * Extracts the first candidate's `parts[0].text` string from a Gemini REST response.
         */
        internal fun extractCandidateText(rawResponse: String): String? {
            val candidatesIdx = rawResponse.indexOf("\"candidates\"")
            if (candidatesIdx < 0) return null
            val partsIdx = rawResponse.indexOf("\"parts\"", candidatesIdx)
            if (partsIdx < 0) return null
            return extractJsonStringField(rawResponse, "text", startFrom = partsIdx)
        }

        /**
         * Parses the model's JSON object (tolerating accidental markdown code fences) and
         * validates it against [validIds].
         */
        internal fun parseAndValidateResponse(
            rawModelText: String,
            validIds: Set<Int>
        ): NudgeLlmResponse? {
            val stripped = rawModelText.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val objStart = stripped.indexOf('{')
            val objEnd = stripped.lastIndexOf('}')
            if (objStart < 0 || objEnd <= objStart) return null
            val json = stripped.substring(objStart, objEnd + 1)

            val commandStr = extractJsonStringField(json, "command") ?: return null
            val command = runCatching { NudgeActionCommand.valueOf(commandStr.uppercase()) }
                .getOrNull() ?: return null

            val nodeId = extractJsonNullableIntField(json, "node_id")
            val dirStr = extractJsonStringField(json, "direction")
            val direction = dirStr?.let {
                runCatching { SwipeDirection.valueOf(it.uppercase()) }.getOrNull()
            }
            val instruction = extractJsonStringField(json, "instruction").orEmpty()

            return NudgeLlmResponse(
                command = command,
                nodeId = nodeId,
                direction = direction,
                instruction = instruction
            ).validate(validIds)
        }

        private fun extractJsonStringField(
            json: String,
            fieldName: String,
            startFrom: Int = 0
        ): String? {
            val keyRegex = Regex("\"${Regex.escape(fieldName)}\"\\s*:\\s*")
            val match = keyRegex.find(json, startFrom) ?: return null
            var i = match.range.last + 1
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length) return null
            if (json.startsWith("null", i)) return null
            if (json[i] != '"') return null
            i++

            val sb = StringBuilder()
            while (i < json.length) {
                val ch = json[i]
                if (ch == '\\' && i + 1 < json.length) {
                    val next = json[i + 1]
                    when (next) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (i + 5 < json.length) {
                                val hex = json.substring(i + 2, i + 6)
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                i += 4
                            }
                        }
                        else -> sb.append(next)
                    }
                    i += 2
                } else if (ch == '"') {
                    return sb.toString()
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return null
        }

        private fun extractJsonNullableIntField(
            json: String,
            fieldName: String
        ): Int? {
            val keyRegex = Regex("\"${Regex.escape(fieldName)}\"\\s*:\\s*(null|-?\\d+)")
            val match = keyRegex.find(json) ?: return null
            val raw = match.groupValues[1]
            return if (raw == "null") null else raw.toIntOrNull()
        }
    }
}
