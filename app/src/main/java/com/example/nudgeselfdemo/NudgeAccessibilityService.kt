package com.example.nudgeselfdemo

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared session controller connecting [MainActivity] and [NudgeAccessibilityService].
 */
object NudgeSessionController {
    private val _isServiceConnected = MutableStateFlow(false)
    val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

    private val _activeGoal = MutableStateFlow<UserGoal?>(null)
    val activeGoal: StateFlow<UserGoal?> = _activeGoal.asStateFlow()

    private val _activeFreeformGoal = MutableStateFlow<String?>(null)
    val activeFreeformGoal: StateFlow<String?> = _activeFreeformGoal.asStateFlow()

    private val _selectedLocale = MutableStateFlow(java.util.Locale.Builder().setLanguage("en").setRegion("US").build())
    val selectedLocale: StateFlow<java.util.Locale> = _selectedLocale.asStateFlow()

    private val _currentCommand = MutableStateFlow<NudgeCommand?>(null)
    val currentCommand: StateFlow<NudgeCommand?> = _currentCommand.asStateFlow()

    private var onStartListener: ((UserGoal) -> Unit)? = null
    private var onStartFreeformListener: ((String) -> Unit)? = null
    private var onStopListener: (() -> Unit)? = null

    fun attachService(
        onStart: (UserGoal) -> Unit,
        onStartFreeform: (String) -> Unit,
        onStop: () -> Unit
    ) {
        onStartListener = onStart
        onStartFreeformListener = onStartFreeform
        onStopListener = onStop
        _isServiceConnected.value = true
        _activeGoal.value?.let(onStart)
        _activeFreeformGoal.value?.let(onStartFreeform)
    }

    fun detachService() {
        onStartListener = null
        onStartFreeformListener = null
        onStopListener = null
        _isServiceConnected.value = false
        _currentCommand.value = null
    }

    fun startGuide(goal: UserGoal) {
        _activeFreeformGoal.value = null
        _activeGoal.value = goal
        _currentCommand.value = null
        onStartListener?.invoke(goal)
    }

    fun startFreeformGuide(goalText: String) {
        val cleaned = goalText.trim()
        if (cleaned.isEmpty()) return
        _activeGoal.value = null
        _activeFreeformGoal.value = cleaned
        _currentCommand.value = null
        onStartFreeformListener?.invoke(cleaned)
    }

    fun stopGuide() {
        _activeGoal.value = null
        _activeFreeformGoal.value = null
        _currentCommand.value = null
        onStopListener?.invoke()
    }

    private var onLocaleChangedListener: ((java.util.Locale) -> Unit)? = null

    fun setOnLocaleChangedListener(listener: (java.util.Locale) -> Unit) {
        onLocaleChangedListener = listener
    }

    fun setLocale(locale: java.util.Locale) {
        _selectedLocale.value = locale
        onLocaleChangedListener?.invoke(locale)
    }

    internal fun publishCommand(command: NudgeCommand?) {
        _currentCommand.value = command
    }

    internal fun markCompleted() {
        _activeGoal.value = null
        _activeFreeformGoal.value = null
        _currentCommand.value = null
    }
}

/**
 * AccessibilityService that observes window/content/text/scroll events and drives
 * visual + voice guidance only. Never performs automated clicks or gestures.
 */
class NudgeAccessibilityService : AccessibilityService() {

    private val decisionEngine by lazy { AppFlowDecisionEngine(packageName) }
    
    private val geminiClient by lazy { GeminiNudgeClient() }
    private val flowCache by lazy {
        SemanticFlowCache(storageFile = File(filesDir, SemanticFlowCache.CACHE_FILE_NAME))
    }
    private val llmExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val llmInFlight = AtomicBoolean(false)
    private val llmSessionId = AtomicLong(0L)

    private var activeFreeformGoal: String? = null
    private var activeCachedWorkflow: CachedWorkflow? = null
    private var activeCachedStepIndex: Int = 0
    private var lastReplayedStepIndex: Int = -1
    private val recordingSteps = ArrayList<CachedStep>(12)
    private val stepHistory = ArrayDeque<String>(MAX_HISTORY_ITEMS)
    private var lastLlmScreenKey: String = ""
    private var lastLlmRequestMs: Long = 0L
    private var pendingLlmRunnable: Runnable? = null

    private var pointerOverlay: NudgePointerOverlay? = null
    private var voiceGuide: NudgeVoiceGuide? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingDoneDismiss: Runnable? = null
    private var lastTreeLogTimeMs: Long = 0L
    private var lastTreeLogSignature: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        pointerOverlay = NudgePointerOverlay(this).apply { attach() }
        voiceGuide = NudgeVoiceGuide(this)

        NudgeSessionController.attachService(
            onStart = { goal -> handleStartSession(goal) },
            onStartFreeform = { goalText -> handleStartFreeformSession(goalText) },
            onStop = { handleStopSession() }
        )

        NudgeSessionController.setOnLocaleChangedListener { locale ->
            voiceGuide?.updateLocale(locale)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (decisionEngine.activeGoal == null && activeFreeformGoal == null && !DEBUG_LOG_TREE) return

        val relevant = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> true
            else -> false
        }
        if (!relevant) return

        evaluateCurrentWindow(event.eventType)
    }

    override fun onInterrupt() {
        voiceGuide?.stopSpeaking()
    }

    override fun onDestroy() {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        llmExecutor.shutdownNow()
        NudgeSessionController.detachService()
        pointerOverlay?.release()
        pointerOverlay = null
        voiceGuide?.shutdown()
        voiceGuide = null
        super.onDestroy()
    }

    private fun handleStartSession(goal: UserGoal) {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        activeFreeformGoal = null
        activeCachedWorkflow = null
        activeCachedStepIndex = 0
        lastReplayedStepIndex = -1
        recordingSteps.clear()
        stepHistory.clear()
        lastLlmScreenKey = ""
        pointerOverlay?.attach()
        decisionEngine.startSession(goal)
        voiceGuide?.reset()
        evaluateCurrentWindow(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
    }

    private fun handleStartFreeformSession(goalText: String) {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        decisionEngine.stopSession()
        val cleaned = goalText.trim()
        activeFreeformGoal = cleaned
        recordingSteps.clear()
        stepHistory.clear()
        lastLlmScreenKey = ""
        lastLlmRequestMs = 0L
        activeCachedStepIndex = 0
        lastReplayedStepIndex = -1

        val match = flowCache.findBestMatch(cleaned)
        if (match != null) {
            activeCachedWorkflow = match.workflow
            flowCache.markUsed(match.workflow.id)
            Log.d(
                CACHE_LOG_TAG,
                "HIT sim=${"%.2f".format(match.similarity)} " +
                    "'$cleaned' -> '${match.workflow.canonicalGoal}' (${match.workflow.steps.size} steps)"
            )
        } else {
            activeCachedWorkflow = null
            Log.d(CACHE_LOG_TAG, "MISS '$cleaned' (cached=${flowCache.size()})")
        }

        pointerOverlay?.attach()
        voiceGuide?.reset()
        evaluateCurrentWindow(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
    }

    private fun handleStopSession() {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        activeFreeformGoal = null
        activeCachedWorkflow = null
        activeCachedStepIndex = 0
        lastReplayedStepIndex = -1
        recordingSteps.clear()
        stepHistory.clear()
        lastLlmScreenKey = ""
        decisionEngine.stopSession()
        voiceGuide?.stopSpeaking()
        pointerOverlay?.hide()
    }

    private fun evaluateCurrentWindow(eventType: Int) {
        val activeRoot = rootInActiveWindow ?: return
        activeRoot.refresh()
        val foregroundPackage = activeRoot.packageName?.toString().orEmpty()
        if (foregroundPackage.isEmpty()) return

        val snapshots = ArrayList<UiNodeSnapshot>(160)
        val rootsToWalk = collectTargetWindowRoots(activeRoot, foregroundPackage)
        for (root in rootsToWalk) {
            if (snapshots.size >= MAX_COLLECTED_NODES) break
            collectNodes(root, snapshots, maxNodes = MAX_COLLECTED_NODES)
        }

        if (DEBUG_LOG_TREE) {
            logTreeSnapshot(foregroundPackage, rootsToWalk.size, snapshots)
        }

        val freeformGoal = activeFreeformGoal
        if (freeformGoal != null) {
            scheduleLlmEvaluation(freeformGoal, foregroundPackage, snapshots, eventType)
            return
        }

        if (decisionEngine.activeGoal == null) return

        val command = decisionEngine.evaluate(
            foregroundPackage = foregroundPackage,
            nodes = snapshots,
            eventType = eventType
        ) ?: return

        showCommandAndMaybeFinish(command, shouldStopSession = command is NudgeCommand.Done)
    }

    private fun scheduleLlmEvaluation(
        goalText: String,
        foregroundPackage: String,
        snapshots: List<UiNodeSnapshot>,
        eventType: Int
    ) {
        // Avoid sending Nudge's own screen to the cloud LLM right after tapping Start Guide.
        if (foregroundPackage == packageName) {
            val localPrompt = NudgeCommand.SwipeHint(
                direction = SwipeDirection.UP,
                instruction = "Go to your Home screen or open the app you need help with."
            )
            NudgeSessionController.publishCommand(localPrompt)
            pointerOverlay?.showCommand(localPrompt)
            voiceGuide?.speakIfChanged(localPrompt)
            return
        }

        val serialized = UiTreeSerializer.serialize(
            goal = goalText,
            history = stepHistory.toList(),
            appPackage = foregroundPackage,
            nodes = snapshots
        )

        // Immediate local privacy STOP without touching cache replay or the network.
        if (serialized.hasPasswordField) {
            cancelPendingLlm()
            val stopCmd = NudgeCommand.Done(
                "Paused for your privacy because a password field is on screen."
            )
            showCommandAndMaybeFinish(stopCmd, shouldStopSession = true)
            return
        }

        // Fast path: replay matching cached workflow step locally (0ms LLM latency).
        val cachedWorkflow = activeCachedWorkflow
        if (cachedWorkflow != null) {
            val resolved = flowCache.resolveStep(
                workflow = cachedWorkflow,
                startIndex = activeCachedStepIndex,
                foregroundPackage = foregroundPackage,
                nodes = snapshots
            )
            if (resolved != null) {
                if (resolved.stepIndex != lastReplayedStepIndex) {
                    lastReplayedStepIndex = resolved.stepIndex
                    activeCachedStepIndex = resolved.stepIndex + 1
                    Log.d(
                        CACHE_LOG_TAG,
                        "REPLAY step=${resolved.stepIndex}/${cachedWorkflow.steps.size} " +
                            "${resolved.step.command.name} (pkg=$foregroundPackage)"
                    )
                    recordHistory("[${resolved.step.command.name}] ${resolved.step.instruction}")
                    val finish = resolved.step.command == NudgeActionCommand.DONE
                    showCommandAndMaybeFinish(resolved.command, shouldStopSession = finish)
                }
                return
            }
            // No matching step on this screen — fall back seamlessly to Gemini for this step.
            Log.d(
                CACHE_LOG_TAG,
                "FALLBACK_TO_LLM at step=$activeCachedStepIndex (pkg=$foregroundPackage)"
            )
        }

        val nodesSignature = serialized.json.substringAfter("\"nodes\":[")
        val screenKey = "$foregroundPackage|${serialized.nodeCount}|${nodesSignature.hashCode()}"
        if (screenKey == lastLlmScreenKey) return

        // Hide the stale circle immediately on window transitions so the overlay feels responsive.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            pointerOverlay?.hide()
        }

        cancelPendingLlm()
        val capturedSession = llmSessionId.get()
        // Shorter debounce on full screen transitions, longer on noisy content/scroll events.
        val debounceMs = if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            LLM_WINDOW_CHANGE_DEBOUNCE_MS
        } else {
            LLM_DEBOUNCE_MS
        }
        val runnable = Runnable {
            if (activeFreeformGoal == null || llmSessionId.get() != capturedSession) return@Runnable
            if (llmInFlight.get()) return@Runnable

            val now = System.currentTimeMillis()
            val waitMs = LLM_MIN_INTERVAL_MS - (now - lastLlmRequestMs)
            if (waitMs > 0L) {
                pendingLlmRunnable?.let { mainHandler.postDelayed(it, waitMs) }
                return@Runnable
            }

            lastLlmScreenKey = screenKey
            lastLlmRequestMs = now
            llmInFlight.set(true)

            llmExecutor.execute {
                val startMs = System.currentTimeMillis()
                val result = try {
                    val locale = NudgeSessionController.selectedLocale.value
                    geminiClient.requestNextStep(serialized, locale)
                } finally {
                    llmInFlight.set(false)
                }
                val elapsedMs = System.currentTimeMillis() - startMs

                mainHandler.post {
                    if (activeFreeformGoal == null || llmSessionId.get() != capturedSession) {
                        return@post
                    }
                    when (result) {
                        is GeminiResult.Success -> {
                            val res = result.response
                            Log.d(
                                LLM_LOG_TAG,
                                "${res.command.name} node=${res.nodeId} in ${elapsedMs}ms " +
                                    "(pkg=$foregroundPackage nodes=${serialized.nodeCount})"
                            )
                            val cmd = res.toNudgeCommand(serialized.nodeBounds) ?: return@post
                            val targetBounds = res.nodeId?.let { serialized.nodeBounds[it] }
                            val targetNode = targetBounds?.let { bounds ->
                                snapshots.firstOrNull { it.boundsInScreen == bounds }
                            }
                            recordWorkflowStep(
                                SemanticFlowCache.stepFromLlm(foregroundPackage, res, targetNode)
                            )
                            recordHistory("[${res.command.name}] ${res.instruction}")
                            val finish = res.command == NudgeActionCommand.DONE ||
                                res.command == NudgeActionCommand.STOP
                            if (res.command == NudgeActionCommand.DONE && activeCachedWorkflow == null) {
                                val saved = flowCache.saveWorkflow(goalText, recordingSteps)
                                if (saved != null) {
                                    Log.d(
                                        CACHE_LOG_TAG,
                                        "SAVED '${saved.canonicalGoal}' (${saved.steps.size} steps, total=${flowCache.size()})"
                                    )
                                }
                            }
                            showCommandAndMaybeFinish(cmd, shouldStopSession = finish)
                        }
                        is GeminiResult.Error -> {
                            Log.e(LLM_LOG_TAG, "Error in ${elapsedMs}ms: ${result.message}")
                            // Allow retry on the next screen change instead of getting stuck.
                            lastLlmScreenKey = ""
                            val errCmd = NudgeCommand.Done(result.message)
                            NudgeSessionController.publishCommand(errCmd)
                            pointerOverlay?.showCommand(errCmd)
                        }
                    }
                }
            }
        }
        pendingLlmRunnable = runnable
        mainHandler.postDelayed(runnable, debounceMs)
    }

    private fun recordWorkflowStep(step: CachedStep) {
        if (step.command == NudgeActionCommand.STOP || step.command == NudgeActionCommand.FALLBACK) {
            return
        }
        val prev = recordingSteps.lastOrNull()
        if (prev != null &&
            prev.appPackage == step.appPackage &&
            prev.command == step.command &&
            prev.targetResId == step.targetResId &&
            prev.targetDesc == step.targetDesc &&
            prev.targetText == step.targetText
        ) {
            return
        }
        recordingSteps.add(step)
    }

    private fun recordHistory(instruction: String) {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) return
        if (stepHistory.peekLast() == trimmed) return
        if (stepHistory.size >= MAX_HISTORY_ITEMS) {
            stepHistory.removeFirst()
        }
        stepHistory.addLast(trimmed)
    }

    private fun showCommandAndMaybeFinish(command: NudgeCommand, shouldStopSession: Boolean) {
        NudgeSessionController.publishCommand(command)
        val overlay = pointerOverlay
        if (overlay != null) {
            overlay.showCommand(command) {
                // Speak only after the overlay has updated & invalidated on the main thread
                // so the circle and voice stay synced instead of voice leading the visual.
                mainHandler.post {
                    voiceGuide?.speakIfChanged(command)
                }
            }
        } else {
            voiceGuide?.speakIfChanged(command)
        }

        if (shouldStopSession) {
            decisionEngine.stopSession()
            activeFreeformGoal = null
            activeCachedWorkflow = null
            activeCachedStepIndex = 0
            lastReplayedStepIndex = -1
            recordingSteps.clear()
            cancelPendingLlm()
            cancelPendingDismiss()
            val dismissRunnable = Runnable {
                pointerOverlay?.hide()
                NudgeSessionController.markCompleted()
            }
            pendingDoneDismiss = dismissRunnable
            mainHandler.postDelayed(dismissRunnable, 2800L)
        }
    }

    private fun cancelPendingLlm() {
        pendingLlmRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLlmRunnable = null
    }

    /**
     * Returns the active window root plus any extra application windows (dialogs, bottom sheets,
     * floating toolbars) while skipping keyboards and accessibility overlays.
     */
    private fun collectTargetWindowRoots(
        activeRoot: AccessibilityNodeInfo,
        foregroundPackage: String
    ): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(3)
        roots.add(activeRoot)
        val seenWindowIds = HashSet<Int>()
        seenWindowIds.add(activeRoot.windowId)

        val interactiveWindows = windows ?: return roots
        for (window in interactiveWindows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            if (window.id in seenWindowIds) continue
            val windowRoot = window.root ?: continue
            windowRoot.refresh()
            val pkg = windowRoot.packageName?.toString().orEmpty()
            if (pkg == foregroundPackage) {
                seenWindowIds.add(window.id)
                roots.add(windowRoot)
            }
        }
        return roots
    }

    private fun cancelPendingDismiss() {
        pendingDoneDismiss?.let { mainHandler.removeCallbacks(it) }
        pendingDoneDismiss = null
    }

    private fun logTreeSnapshot(
        foregroundPackage: String,
        windowCount: Int,
        nodes: List<UiNodeSnapshot>
    ) {
        val now = System.currentTimeMillis()
        val signature = buildString {
            append(foregroundPackage).append('|').append(windowCount).append('|').append(nodes.size)
            for (node in nodes.take(25)) {
                append('|').append(node.viewIdResourceName.substringAfterLast('/'))
                append(':').append(node.text.take(12))
                append(':').append(node.hintText.take(12))
            }
        }
        // Avoid flooding Logcat during rapid animations; still log immediately on screen changes.
        if (signature == lastTreeLogSignature && now - lastTreeLogTimeMs < TREE_LOG_THROTTLE_MS) {
            return
        }
        lastTreeLogSignature = signature
        lastTreeLogTimeMs = now

        Log.d(
            TREE_LOG_TAG,
            "=== pkg=$foregroundPackage windows=$windowCount nodes=${nodes.size} ==="
        )
        nodes.forEachIndexed { index, n ->
            val shortCls = n.className.substringAfterLast('.')
            val shortId = n.viewIdResourceName.substringAfter(":id/", "")
            val flags = buildString {
                if (n.isEditable) append('E')
                if (n.isClickable) append('C')
                if (n.isLongClickable) append("LC")
                if (n.isCheckable) append('K')
                if (n.isChecked) append('X')
                if (n.isFocused) append('F')
                if (n.isPassword) append('P')
            }
            val b = n.boundsInScreen
            Log.d(
                TREE_LOG_TAG,
                "[$index] $shortCls id=$shortId flags=[$flags] " +
                    "text=\"${n.text}\" hint=\"${n.hintText}\" desc=\"${n.contentDescription}\" " +
                    "bounds=[${b.left},${b.top},${b.right},${b.bottom}]"
            )
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<UiNodeSnapshot>,
        maxNodes: Int
    ) {
        if (out.size >= maxNodes) return

        val bounds = Rect()
        if (node.isVisibleToUser) {
            node.getBoundsInScreen(bounds)

            val text = node.text?.toString().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString().orEmpty()
            } else {
                ""
            }
            val desc = node.contentDescription?.toString().orEmpty()
            val resId = node.viewIdResourceName.orEmpty()
            val showingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.isShowingHintText
            } else {
                false
            }

            if (shouldKeepNode(
                    hasNonEmptyBounds = !bounds.isEmpty,
                    text = text,
                    hintText = hint,
                    contentDescription = desc,
                    viewIdResourceName = resId,
                    isClickable = node.isClickable,
                    isLongClickable = node.isLongClickable,
                    isCheckable = node.isCheckable,
                    isEditable = node.isEditable,
                    isFocused = node.isFocused,
                    isPassword = node.isPassword
                )
            ) {
                out.add(
                    UiNodeSnapshot(
                        packageName = node.packageName?.toString().orEmpty(),
                        className = node.className?.toString().orEmpty(),
                        text = text,
                        hintText = hint,
                        contentDescription = desc,
                        viewIdResourceName = resId,
                        boundsInScreen = bounds,
                        isClickable = node.isClickable,
                        isLongClickable = node.isLongClickable,
                        isCheckable = node.isCheckable,
                        isChecked = node.isChecked,
                        isEditable = node.isEditable,
                        isFocused = node.isFocused,
                        isPassword = node.isPassword,
                        isVisibleToUser = node.isVisibleToUser,
                        isShowingHintText = showingHint
                    )
                )
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            val child = node.getChild(i) ?: continue
            collectNodes(child, out, maxNodes)
        }
    }

    companion object {
        internal const val MAX_COLLECTED_NODES = 400
        // Flip to true only when debugging missing accessibility nodes via `adb logcat -s NudgeTree`.
        internal const val DEBUG_LOG_TREE = false
        private const val TREE_LOG_TAG = "NudgeTree"
        private const val TREE_LOG_THROTTLE_MS = 1200L
        private const val LLM_LOG_TAG = "NudgeGemini"
        private const val CACHE_LOG_TAG = "NudgeCache"
        private const val LLM_WINDOW_CHANGE_DEBOUNCE_MS = 100L
        private const val LLM_DEBOUNCE_MS = 350L
        private const val LLM_MIN_INTERVAL_MS = 850L
        private const val MAX_HISTORY_ITEMS = 8

        /**
         * Keeps interactive, editable, labeled, hinted, password, or resource-ID'd nodes
         * while skipping empty decorative layout containers so they don't consume the
         * node budget before reaching controls like an empty chat message box.
         * Children of skipped containers are still traversed.
         */
        internal fun shouldKeepNode(
            hasNonEmptyBounds: Boolean,
            text: String,
            hintText: String,
            contentDescription: String,
            viewIdResourceName: String,
            isClickable: Boolean,
            isLongClickable: Boolean,
            isCheckable: Boolean,
            isEditable: Boolean,
            isFocused: Boolean,
            isPassword: Boolean
        ): Boolean {
            if (!hasNonEmptyBounds) return false
            return isEditable ||
                isClickable ||
                isLongClickable ||
                isCheckable ||
                isFocused ||
                isPassword ||
                text.isNotBlank() ||
                hintText.isNotBlank() ||
                contentDescription.isNotBlank() ||
                viewIdResourceName.isNotBlank()
        }
    }
}
