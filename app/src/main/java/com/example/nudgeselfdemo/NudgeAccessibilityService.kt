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

    private val _activeGoal = MutableStateFlow<String?>(null)
    val activeGoal: StateFlow<String?> = _activeGoal.asStateFlow()

    private val _currentCommand = MutableStateFlow<NudgeCommand?>(null)
    val currentCommand: StateFlow<NudgeCommand?> = _currentCommand.asStateFlow()

    private var onStartListener: ((String) -> Unit)? = null
    private var onStopListener: (() -> Unit)? = null

    fun attachService(
        onStart: (String) -> Unit,
        onStop: () -> Unit
    ) {
        onStartListener = onStart
        onStopListener = onStop
        _isServiceConnected.value = true
        _activeGoal.value?.let(onStart)
    }

    fun detachService() {
        onStartListener = null
        onStopListener = null
        _isServiceConnected.value = false
        _currentCommand.value = null
    }

    fun startGuide(goalText: String) {
        val cleaned = goalText.trim()
        if (cleaned.isEmpty()) return
        _activeGoal.value = cleaned
        _currentCommand.value = null
        onStartListener?.invoke(cleaned)
    }

    fun stopGuide() {
        _activeGoal.value = null
        _currentCommand.value = null
        onStopListener?.invoke()
    }

    internal fun publishCommand(command: NudgeCommand?) {
        _currentCommand.value = command
    }

    internal fun markCompleted() {
        _activeGoal.value = null
        _currentCommand.value = null
    }
}

/**
 * AccessibilityService that observes window/content/text/scroll events and drives
 * visual + voice guidance only. Never performs automated clicks or gestures.
 */
class NudgeAccessibilityService : AccessibilityService() {

    private val geminiClient by lazy { GeminiNudgeClient() }
    private val llmExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val llmInFlight = AtomicBoolean(false)
    private val llmSessionId = AtomicLong(0L)

    private var activeGoal: String? = null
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
            onStart = { goalText -> handleStartSession(goalText) },
            onStop = { handleStopSession() }
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (activeGoal == null && !DEBUG_LOG_TREE) return

        val relevant = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> true
            else -> false
        }
        if (!relevant) return

        evaluateCurrentWindow()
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

    private fun handleStartSession(goalText: String) {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        activeGoal = goalText.trim()
        stepHistory.clear()
        lastLlmScreenKey = ""
        lastLlmRequestMs = 0L
        pointerOverlay?.attach()
        voiceGuide?.reset()
        evaluateCurrentWindow()
    }

    private fun handleStopSession() {
        cancelPendingDismiss()
        cancelPendingLlm()
        llmSessionId.incrementAndGet()
        activeGoal = null
        stepHistory.clear()
        lastLlmScreenKey = ""
        voiceGuide?.stopSpeaking()
        pointerOverlay?.hide()
    }

    private fun evaluateCurrentWindow() {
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

        val currentGoal = activeGoal ?: return
        scheduleLlmEvaluation(currentGoal, foregroundPackage, snapshots)
    }

    private fun scheduleLlmEvaluation(
        goalText: String,
        foregroundPackage: String,
        snapshots: List<UiNodeSnapshot>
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

        // Immediate local privacy STOP without touching the network.
        if (serialized.hasPasswordField) {
            cancelPendingLlm()
            val stopCmd = NudgeCommand.Done(
                "Paused for your privacy because a password field is on screen."
            )
            showCommandAndMaybeFinish(stopCmd, shouldStopSession = true)
            return
        }

        val nodesSignature = serialized.json.substringAfter("\"nodes\":[")
        val screenKey = "$foregroundPackage|${serialized.nodeCount}|${nodesSignature.hashCode()}"
        if (screenKey == lastLlmScreenKey) return

        cancelPendingLlm()
        val capturedSession = llmSessionId.get()
        val runnable = Runnable {
            if (activeGoal == null || llmSessionId.get() != capturedSession) return@Runnable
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
                val result = try {
                    geminiClient.requestNextStep(serialized)
                } finally {
                    llmInFlight.set(false)
                }

                mainHandler.post {
                    if (activeGoal == null || llmSessionId.get() != capturedSession) {
                        return@post
                    }
                    when (result) {
                        is GeminiResult.Success -> {
                            val res = result.response
                            val cmd = res.toNudgeCommand(serialized.nodeBounds) ?: return@post
                            recordHistory("[${res.command.name}] ${res.instruction}")
                            val finish = res.command == NudgeActionCommand.DONE ||
                                res.command == NudgeActionCommand.STOP
                            showCommandAndMaybeFinish(cmd, shouldStopSession = finish)
                        }
                        is GeminiResult.Error -> {
                            Log.e(LLM_LOG_TAG, result.message)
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
        mainHandler.postDelayed(runnable, LLM_DEBOUNCE_MS)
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
            activeGoal = null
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
