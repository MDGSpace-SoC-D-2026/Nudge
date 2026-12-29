package com.example.nudgeselfdemo

import kotlin.math.sqrt

/**
 * Pure-Kotlin goal normalizer and deterministic L2-normalized vector embedder.
 *
 * Uses feature hashing (word unigrams + word bigrams + character trigrams) into a
 * fixed-size 512-dimensional vector so cosine similarity is simply the dot product.
 * Zero ML model downloads, zero external dependencies, <0.1 ms per goal on device.
 */
object GoalEmbedder {
    const val VECTOR_DIM = 512

    private val FILLER_PHRASES = listOf(
        "i want to", "i would like to", "i need to", "can you", "could you",
        "please", "help me", "guide me", "show me how to", "how do i",
        "how to", "tell me how to", "want to", "like to", "need to"
    )

    private val STOP_WORDS = setOf(
        "a", "an", "the", "my", "your", "his", "her", "our", "their",
        "me", "to", "for", "on", "in", "at", "from", "with", "using",
        "via", "by", "of", "and", "or", "is", "it", "this", "that",
        "app", "please", "just", "quickly", "can", "could", "would"
    )

    /**
     * Common relationship words swapped across otherwise identical flows
     * (e.g. "send photo to my wife" vs "send photo to my son").
     */
    private val RELATIONSHIP_WORDS = setOf(
        "wife", "husband", "son", "daughter", "mom", "mother", "dad", "father",
        "grandson", "granddaughter", "grandma", "grandpa", "grandfather", "grandmother",
        "brother", "sister", "friend", "bhai", "didi", "mummy", "papa", "bhabhi",
        "uncle", "aunt", "cousin", "boss", "colleague", "partner", "someone",
        "anyone", "contact", "person", "group"
    )

    private val SYNONYMS = mapOf(
        "picture" to "photo",
        "pictures" to "photo",
        "photos" to "photo",
        "pic" to "photo",
        "pics" to "photo",
        "image" to "photo",
        "images" to "photo",
        "img" to "photo",
        "photograph" to "photo",
        "msg" to "message",
        "msgs" to "message",
        "messages" to "message",
        "text" to "message",
        "mail" to "email",
        "emails" to "email",
        "mails" to "email",
        "vid" to "video",
        "videos" to "video",
        "clip" to "video",
        "sending" to "send",
        "sent" to "send",
        "share" to "send",
        "sharing" to "send",
        "attach" to "send",
        "attaching" to "send",
        "calling" to "call",
        "ring" to "call",
        "dial" to "call",
        "turn" to "toggle",
        "switch" to "toggle",
        "enable" to "on",
        "disable" to "off",
        "settings" to "setting",
        "wifi" to "wifi",
        "wi-fi" to "wifi"
    )

    private val KNOWN_APPS = setOf(
        "whatsapp", "gmail", "instagram", "youtube", "settings", "setting",
        "maps", "chrome", "phone", "messages", "camera", "gallery", "photos",
        "paytm", "phonepe", "gpay", "telegram", "facebook", "spotify"
    )

    private val TO_RECIPIENT_REGEX = Regex(
        """\bto\s+(?:my\s+|the\s+|a\s+)?([a-z0-9._+\-]+)""",
        RegexOption.IGNORE_CASE
    )

    data class NormalizedGoal(
        val canonicalText: String,
        val tokens: List<String>,
        val appHint: String?
    )

    fun normalize(rawGoal: String): NormalizedGoal {
        var lower = rawGoal.lowercase()
            .replace(Regex("[^a-z0-9\\s\\-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Strip common conversational prefixes/phrases
        for (phrase in FILLER_PHRASES) {
            lower = lower.replace(phrase, " ")
        }

        // Remove recipient noun right after "to ..." so wife/son/Rahul map to the same base flow
        val rawTokens = lower.split(" ").filter { it.isNotBlank() }.toMutableList()
        val recipientTokensToDrop = HashSet<Int>()
        for (i in rawTokens.indices) {
            if (rawTokens[i] == "to") {
                var targetIdx = i + 1
                while (targetIdx < rawTokens.size && rawTokens[targetIdx] in setOf("my", "the", "a", "an")) {
                    targetIdx++
                }
                if (targetIdx < rawTokens.size) {
                    val candidate = rawTokens[targetIdx]
                    if (candidate !in KNOWN_APPS && candidate !in setOf("turn", "enable", "disable", "open", "send")) {
                        recipientTokensToDrop.add(targetIdx)
                    }
                }
            }
        }

        val cleanedTokens = ArrayList<String>(rawTokens.size)
        for (i in rawTokens.indices) {
            if (i in recipientTokensToDrop) continue
            val tok = rawTokens[i]
            if (tok in STOP_WORDS) continue
            if (tok in RELATIONSHIP_WORDS) continue
            val canonical = SYNONYMS[tok] ?: tok
            if (canonical.isNotEmpty()) {
                cleanedTokens.add(canonical)
            }
        }

        // Fallback if everything was filtered
        val finalTokens = cleanedTokens.ifEmpty {
            rawTokens.filter { it.isNotBlank() }
        }

        // Also handle regex check on original for app hint
        val appHint = finalTokens.firstOrNull { it in KNOWN_APPS }
            ?: TO_RECIPIENT_REGEX.find(rawGoal.lowercase())?.groupValues?.get(1)
                ?.takeIf { it in KNOWN_APPS }

        return NormalizedGoal(
            canonicalText = finalTokens.joinToString(" "),
            tokens = finalTokens,
            appHint = appHint
        )
    }

    /**
     * Converts a goal string into an L2-normalized [VECTOR_DIM]-dimensional embedding vector.
     */
    fun embed(rawGoal: String): FloatArray = embed(normalize(rawGoal))

    fun embed(normalized: NormalizedGoal): FloatArray {
        val vec = FloatArray(VECTOR_DIM)
        val tokens = normalized.tokens
        if (tokens.isEmpty()) return vec

        // 1. Word unigrams (strongest intent signal)
        for (tok in tokens) {
            val weight = if (tok in KNOWN_APPS) 1.35f else 1.0f
            addFeature(vec, "w:$tok", weight)
        }

        // 2. Word bigrams (captures action+object pairs like "send_photo")
        for (i in 0 until tokens.size - 1) {
            addFeature(vec, "bg:${tokens[i]}_${tokens[i + 1]}", 1.15f)
        }

        // 3. Character trigrams (typo & morphology tolerance)
        for (tok in tokens) {
            val padded = "#$tok#"
            if (padded.length >= 3) {
                for (i in 0..padded.length - 3) {
                    addFeature(vec, "c:${padded.substring(i, i + 3)}", 0.3f)
                }
            }
        }

        normalizeInPlace(vec)
        return vec
    }

    /**
     * Dot product of two L2-normalized vectors equals their cosine similarity in [-1, 1].
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
        }
        return dot
    }

    private fun addFeature(vec: FloatArray, feature: String, weight: Float) {
        val hash = fnv1a(feature)
        val index = (hash and 0x7FFFFFFF) % VECTOR_DIM
        val sign = if (((hash ushr 31) and 1) == 0) 1f else -1f
        vec[index] += sign * weight
    }

    private fun normalizeInPlace(vec: FloatArray) {
        var sumSq = 0f
        for (v in vec) sumSq += v * v
        if (sumSq <= 0f) return
        val invNorm = 1f / sqrt(sumSq)
        for (i in vec.indices) {
            vec[i] *= invNorm
        }
    }

    private fun fnv1a(value: String): Int {
        var hash = 0x811c9dc5.toInt()
        for (ch in value) {
            hash = hash xor ch.code
            hash *= 0x01000193
        }
        return hash
    }
}
