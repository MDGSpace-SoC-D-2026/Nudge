package com.example.nudgeselfdemo

import java.io.File

/**
 * A single reusable step captured from a completed Gemini workflow.
 * Stores structural node metadata (never raw screen coordinates or passwords).
 */
data class CachedStep(
    val appPackage: String,
    val command: NudgeActionCommand,
    val direction: SwipeDirection? = null,
    val targetResId: String = "",
    val targetDesc: String = "",
    val targetHint: String = "",
    val targetText: String = "",
    val targetClass: String = "",
    val instruction: String
)

data class CachedWorkflow(
    val id: String,
    val originalGoal: String,
    val canonicalGoal: String,
    val appHint: String?,
    val embedding: FloatArray,
    val steps: List<CachedStep>,
    val lastUsedMs: Long,
    val useCount: Int = 1
)

data class CacheMatch(
    val workflow: CachedWorkflow,
    val similarity: Float
)

data class ResolvedCachedStep(
    val stepIndex: Int,
    val step: CachedStep,
    val command: NudgeCommand
)

/**
 * Local semantic workflow cache:
 * - Vectorizes normalized user goals using [GoalEmbedder] (512-dim L2-normalized embedding).
 * - Matches incoming goals via cosine similarity (dot product) >= [similarityThreshold],
 *   while rejecting cross-app mismatches (e.g. WhatsApp vs Gmail).
 * - Replays steps structurally against live [UiNodeSnapshot]s so changing chat lengths or
 *   contact names never break a cached flow.
 * - Persists to a single JSON file on device with LRU eviction (zero external deps).
 */
class SemanticFlowCache(
    private val storageFile: File? = null,
    private val similarityThreshold: Float = DEFAULT_SIMILARITY_THRESHOLD,
    private val maxWorkflows: Int = DEFAULT_MAX_WORKFLOWS
) {
    private val workflows = ArrayList<CachedWorkflow>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun size(): Int = workflows.size

    @Synchronized
    fun findBestMatch(rawGoal: String): CacheMatch? {
        if (workflows.isEmpty()) return null
        val normalized = GoalEmbedder.normalize(rawGoal)
        if (normalized.tokens.isEmpty()) return null
        val queryVec = GoalEmbedder.embed(normalized)

        var best: CacheMatch? = null
        for (wf in workflows) {
            // Never match across two explicitly different apps (e.g. WhatsApp vs Gmail)
            if (normalized.appHint != null && wf.appHint != null && normalized.appHint != wf.appHint) {
                continue
            }
            val sim = GoalEmbedder.cosineSimilarity(queryVec, wf.embedding)
            if (sim >= similarityThreshold && (best == null || sim > best.similarity)) {
                best = CacheMatch(wf, sim)
            }
        }
        return best
    }

    @Synchronized
    fun markUsed(workflowId: String, nowMs: Long = System.currentTimeMillis()) {
        val idx = workflows.indexOfFirst { it.id == workflowId }
        if (idx < 0) return
        val existing = workflows[idx]
        workflows[idx] = existing.copy(
            lastUsedMs = nowMs,
            useCount = existing.useCount + 1
        )
        persistToDisk()
    }

    /**
     * Saves or updates a completed workflow. Ignores empty flows or flows ending in STOP.
     */
    @Synchronized
    fun saveWorkflow(
        rawGoal: String,
        steps: List<CachedStep>,
        nowMs: Long = System.currentTimeMillis()
    ): CachedWorkflow? {
        val cleanSteps = steps.filter { it.command != NudgeActionCommand.STOP && it.command != NudgeActionCommand.FALLBACK }
        if (cleanSteps.isEmpty()) return null

        val normalized = GoalEmbedder.normalize(rawGoal)
        if (normalized.tokens.isEmpty()) return null
        val embedding = GoalEmbedder.embed(normalized)

        val existingIdx = workflows.indexOfFirst {
            it.canonicalGoal == normalized.canonicalText && it.appHint == normalized.appHint
        }

        val saved = if (existingIdx >= 0) {
            val prev = workflows[existingIdx]
            prev.copy(
                originalGoal = rawGoal.trim(),
                embedding = embedding,
                steps = cleanSteps,
                lastUsedMs = nowMs,
                useCount = prev.useCount + 1
            ).also { workflows[existingIdx] = it }
        } else {
            CachedWorkflow(
                id = "wf_${nowMs}_${workflows.size}",
                originalGoal = rawGoal.trim(),
                canonicalGoal = normalized.canonicalText,
                appHint = normalized.appHint,
                embedding = embedding,
                steps = cleanSteps,
                lastUsedMs = nowMs,
                useCount = 1
            ).also { workflows.add(it) }
        }

        // LRU eviction if over cap
        while (workflows.size > maxWorkflows) {
            val oldestIdx = workflows.indices.minByOrNull { workflows[it].lastUsedMs } ?: break
            workflows.removeAt(oldestIdx)
        }

        persistToDisk()
        return saved
    }

    /**
     * Attempts to resolve the current cached step (or look ahead by 1 concrete target step
     * if the user already moved past the current screen) against live accessibility nodes.
     *
     * Safety rules:
     * - Never look ahead to `SWIPE_HINT` or `DONE` (they have no target node to verify).
     * - Never auto-replay `DONE` from cache; returning `null` at the final `DONE` step
     *   hands off to Gemini to confirm completion on the actual screen.
     */
    fun resolveStep(
        workflow: CachedWorkflow,
        startIndex: Int,
        foregroundPackage: String,
        nodes: List<UiNodeSnapshot>
    ): ResolvedCachedStep? {
        if (startIndex >= workflow.steps.size) return null

        val current = workflow.steps[startIndex]
        if (current.command == NudgeActionCommand.DONE) {
            // Do not blindly declare DONE from cache without verifying the screen state.
            return null
        }

        if (current.appPackage.isEmpty() || current.appPackage == foregroundPackage) {
            val cmd = resolveSingleStep(current, nodes)
            if (cmd != null) {
                return ResolvedCachedStep(startIndex, current, cmd)
            }
        }

        // Only peek ahead by 1 step when the next step is a concrete POINT/TYPE_HINT target
        // with a strong anchor (res_id, desc, or hint) so transitions cannot skip to DONE/SWIPE.
        val nextIndex = startIndex + 1
        if (nextIndex < workflow.steps.size) {
            val next = workflow.steps[nextIndex]
            val isConcreteTarget = (next.command == NudgeActionCommand.POINT ||
                next.command == NudgeActionCommand.TYPE_HINT) &&
                (next.targetResId.isNotBlank() || next.targetDesc.isNotBlank() || next.targetHint.isNotBlank())
            if (isConcreteTarget && (next.appPackage.isEmpty() || next.appPackage == foregroundPackage)) {
                val cmd = resolveSingleStep(next, nodes)
                if (cmd != null) {
                    return ResolvedCachedStep(nextIndex, next, cmd)
                }
            }
        }
        return null
    }

    private fun resolveSingleStep(
        step: CachedStep,
        nodes: List<UiNodeSnapshot>
    ): NudgeCommand? = when (step.command) {
        NudgeActionCommand.DONE -> NudgeCommand.Done(step.instruction)
        NudgeActionCommand.SWIPE_HINT -> step.direction?.let { NudgeCommand.SwipeHint(it, step.instruction) }
        NudgeActionCommand.POINT, NudgeActionCommand.TYPE_HINT -> {
            val target = findMatchingNode(step, nodes) ?: return null
            if (step.command == NudgeActionCommand.POINT) {
                NudgeCommand.Point(target.boundsInScreen, step.instruction)
            } else {
                NudgeCommand.TypeHint(target.boundsInScreen, step.instruction)
            }
        }
        NudgeActionCommand.STOP, NudgeActionCommand.FALLBACK -> null
    }

    internal fun findMatchingNode(
        step: CachedStep,
        nodes: List<UiNodeSnapshot>
    ): UiNodeSnapshot? {
        val visible = nodes.filter { it.isVisibleToUser && !it.boundsInScreen.isEmpty }
        if (visible.isEmpty()) return null

        // 1. Exact shortened resource ID match (strongest, immune to dynamic node order)
        if (step.targetResId.isNotBlank()) {
            val byId = visible.filter {
                UiTreeSerializer.shortenResourceId(it.viewIdResourceName) == step.targetResId
            }
            if (byId.size == 1) return byId[0]
            if (byId.size > 1) {
                // Disambiguate using desc, hint, text, or class
                val narrowed = byId.firstOrNull { n ->
                    (step.targetDesc.isNotBlank() && n.contentDescription.equals(step.targetDesc, ignoreCase = true)) ||
                        (step.targetText.isNotBlank() && n.text.equals(step.targetText, ignoreCase = true)) ||
                        (step.targetHint.isNotBlank() && n.hintText.equals(step.targetHint, ignoreCase = true))
                }
                if (narrowed != null) return narrowed
                val byClass = byId.firstOrNull {
                    step.targetClass.isNotBlank() && it.className.substringAfterLast('.') == step.targetClass
                }
                if (byClass != null) return byClass
            }
        }

        // 2. Exact contentDescription match
        if (step.targetDesc.isNotBlank()) {
            visible.firstOrNull {
                it.contentDescription.equals(step.targetDesc, ignoreCase = true)
            }?.let { return it }
        }

        // 3. Exact hint match (handles empty EditTexts like WhatsApp composer)
        if (step.targetHint.isNotBlank()) {
            visible.firstOrNull {
                it.hintText.equals(step.targetHint, ignoreCase = true) ||
                    (it.isShowingHintText && it.text.equals(step.targetHint, ignoreCase = true))
            }?.let { return it }
        }

        // 4. Exact visible text match
        if (step.targetText.isNotBlank()) {
            visible.firstOrNull {
                !it.isShowingHintText && it.text.equals(step.targetText, ignoreCase = true)
            }?.let { return it }
        }

        return null
    }

    private fun persistToDisk() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(encodeCacheJson(workflows), Charsets.UTF_8)
        }
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.isFile) return
        runCatching {
            val raw = file.readText(Charsets.UTF_8)
            val parsed = decodeCacheJson(raw)
            workflows.clear()
            workflows.addAll(parsed)
        }
    }

    companion object {
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.72f
        const val DEFAULT_MAX_WORKFLOWS = 50
        const val CACHE_FILE_NAME = "nudge_flow_cache.json"

        /**
         * Builds a [CachedStep] from a live Gemini response and the node it targeted.
         */
        fun stepFromLlm(
            appPackage: String,
            response: NudgeLlmResponse,
            targetNode: UiNodeSnapshot?
        ): CachedStep {
            val hint = targetNode?.let {
                when {
                    it.hintText.isNotBlank() -> it.hintText.trim()
                    it.isShowingHintText && it.text.isNotBlank() -> it.text.trim()
                    else -> ""
                }
            }.orEmpty()
            val text = targetNode?.let {
                if (it.isShowingHintText) "" else it.text.trim()
            }.orEmpty()
            return CachedStep(
                appPackage = appPackage,
                command = response.command,
                direction = response.direction,
                targetResId = targetNode?.let { UiTreeSerializer.shortenResourceId(it.viewIdResourceName) }.orEmpty(),
                targetDesc = targetNode?.contentDescription?.trim().orEmpty(),
                targetHint = hint,
                targetText = text,
                targetClass = targetNode?.className?.substringAfterLast('.').orEmpty(),
                instruction = response.instruction
            )
        }

        internal fun encodeCacheJson(list: List<CachedWorkflow>): String {
            val items = list.joinToString("\n") { wf ->
                // Compact line-delimited record format (fast, deterministic, pure Kotlin, zero deps)
                val meta = listOf(
                    wf.id,
                    wf.originalGoal,
                    wf.canonicalGoal,
                    wf.appHint.orEmpty(),
                    wf.lastUsedMs.toString(),
                    wf.useCount.toString()
                ).joinToString("\u001F") { sanitizeRecord(it) }
                val stepLines = wf.steps.joinToString("\u001E") { s ->
                    listOf(
                        s.appPackage,
                        s.command.name,
                        s.direction?.name.orEmpty(),
                        s.targetResId,
                        s.targetDesc,
                        s.targetHint,
                        s.targetText,
                        s.targetClass,
                        s.instruction
                    ).joinToString("\u001F") { sanitizeRecord(it) }
                }
                "$meta\t$stepLines"
            }
            return items
        }

        internal fun decodeCacheJson(raw: String): List<CachedWorkflow> {
            if (raw.isBlank()) return emptyList()
            val out = ArrayList<CachedWorkflow>()
            for (line in raw.lineSequence()) {
                if (line.isBlank()) continue
                val parts = line.split('\t')
                if (parts.size < 2) continue
                val meta = parts[0].split('\u001F')
                if (meta.size < 6) continue

                val stepChunks = parts[1].split('\u001E').filter { it.isNotBlank() }
                val steps = ArrayList<CachedStep>(stepChunks.size)
                for (chunk in stepChunks) {
                    val f = chunk.split('\u001F')
                    if (f.size < 9) continue
                    val cmd = runCatching { NudgeActionCommand.valueOf(f[1]) }.getOrNull() ?: continue
                    val dir = f[2].takeIf { it.isNotEmpty() }?.let {
                        runCatching { SwipeDirection.valueOf(it) }.getOrNull()
                    }
                    steps.add(
                        CachedStep(
                            appPackage = f[0],
                            command = cmd,
                            direction = dir,
                            targetResId = f[3],
                            targetDesc = f[4],
                            targetHint = f[5],
                            targetText = f[6],
                            targetClass = f[7],
                            instruction = f[8]
                        )
                    )
                }
                if (steps.isEmpty()) continue
                val canonical = meta[2]
                val appHint = meta[3].takeIf { it.isNotEmpty() }
                out.add(
                    CachedWorkflow(
                        id = meta[0],
                        originalGoal = meta[1],
                        canonicalGoal = canonical,
                        appHint = appHint,
                        embedding = GoalEmbedder.embed(
                            GoalEmbedder.NormalizedGoal(
                                canonicalText = canonical,
                                tokens = canonical.split(" ").filter { it.isNotBlank() },
                                appHint = appHint
                            )
                        ),
                        steps = steps,
                        lastUsedMs = meta[4].toLongOrNull() ?: 0L,
                        useCount = meta[5].toIntOrNull() ?: 1
                    )
                )
            }
            return out
        }

        private fun sanitizeRecord(value: String): String =
            value.replace('\t', ' ')
                .replace('\n', ' ')
                .replace('\r', ' ')
                .replace('\u001E', ' ')
                .replace('\u001F', ' ')
    }
}
