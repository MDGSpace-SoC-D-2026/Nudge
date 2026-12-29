package com.example.nudgeselfdemo

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent

enum class TargetApp(val packageName: String, val displayName: String) {
    WHATSAPP("com.whatsapp", "WhatsApp"),
    GMAIL("com.google.android.gm", "Gmail")
}

data class UserGoal(
    val targetApp: TargetApp,
    val recipientName: String? = null
)

data class UiNodeSnapshot(
    val packageName: String,
    val className: String = "",
    val text: String = "",
    val hintText: String = "",
    val contentDescription: String = "",
    val viewIdResourceName: String = "",
    val boundsInScreen: Rect = Rect(),
    val isClickable: Boolean = false,
    val isLongClickable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEditable: Boolean = false,
    val isFocused: Boolean = false,
    val isPassword: Boolean = false,
    val isVisibleToUser: Boolean = true,
    val isShowingHintText: Boolean = false
) {
    /** User-entered text, stripping placeholder hint text when reported by the system. */
    val effectiveText: String
        get() {
            if (isShowingHintText) return ""
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            if (hintText.isNotBlank() && trimmed.equals(hintText.trim(), ignoreCase = true)) {
                return ""
            }
            return trimmed
        }

    val labelText: String
        get() = text.ifBlank { contentDescription }
}

/**
 * Deterministic state machine that inspects visible accessibility nodes and emits
 * purely visual + voice [NudgeCommand]s for WhatsApp and Gmail workflows.
 */
class AppFlowDecisionEngine(
    private val ownPackageName: String = "com.example.nudgeselfdemo"
) {
    var activeGoal: UserGoal? = null
        private set

    private var homeSwipeCount: Int = 0
    private var lastHomeSignature: String = ""
    private var seenWhatsAppMessageText: Boolean = false
    private var gmailSawCompose: Boolean = false
    private var gmailBodyHadText: Boolean = false
    private var gmailRecipientConfirmed: Boolean = false

    fun startSession(goal: UserGoal) {
        activeGoal = goal
        homeSwipeCount = 0
        lastHomeSignature = ""
        seenWhatsAppMessageText = false
        gmailSawCompose = false
        gmailBodyHadText = false
        gmailRecipientConfirmed = false
    }

    fun stopSession() {
        activeGoal = null
        homeSwipeCount = 0
        lastHomeSignature = ""
        seenWhatsAppMessageText = false
        gmailSawCompose = false
        gmailBodyHadText = false
        gmailRecipientConfirmed = false
    }

    fun evaluate(
        foregroundPackage: String,
        nodes: List<UiNodeSnapshot>,
        eventType: Int = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    ): NudgeCommand? {
        val goal = activeGoal ?: return null
        val visibleNodes = nodes.filter { it.isVisibleToUser && !it.boundsInScreen.isEmpty }

        if (foregroundPackage != goal.targetApp.packageName) {
            return evaluateHomeScreen(goal, foregroundPackage, visibleNodes, eventType)
        }

        homeSwipeCount = 0
        return when (goal.targetApp) {
            TargetApp.WHATSAPP -> evaluateWhatsApp(goal, visibleNodes)
            TargetApp.GMAIL -> evaluateGmail(goal, visibleNodes)
        }
    }

    private fun evaluateHomeScreen(
        goal: UserGoal,
        foregroundPackage: String,
        nodes: List<UiNodeSnapshot>,
        eventType: Int
    ): NudgeCommand {
        val appLabel = goal.targetApp.displayName

        // If the user is still inside Nudge's own screen, prompt them to go Home first.
        if (foregroundPackage == ownPackageName) {
            return NudgeCommand.SwipeHint(
                direction = SwipeDirection.UP,
                instruction = "Go to your Home screen to find $appLabel"
            )
        }

        // Look for the target app icon on the current Home panel or App Drawer.
        val appIcon = findAppIconNode(nodes, appLabel)
        if (appIcon != null) {
            homeSwipeCount = 0
            return NudgeCommand.Point(
                targetBounds = appIcon.boundsInScreen,
                instruction = "Tap $appLabel to open it"
            )
        }

        // Count panel/drawer swipes only on actual scroll events or distinct panel shifts.
        val signature = nodes
            .mapNotNull { it.labelText.takeIf { s -> s.isNotBlank() } }
            .take(15)
            .joinToString("|")
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            (lastHomeSignature.isNotEmpty() && signature != lastHomeSignature)
        ) {
            homeSwipeCount++
        }
        lastHomeSignature = signature

        return when {
            homeSwipeCount < 3 -> NudgeCommand.SwipeHint(
                direction = SwipeDirection.LEFT,
                instruction = "Swipe left to find $appLabel"
            )
            homeSwipeCount < 6 -> NudgeCommand.SwipeHint(
                direction = SwipeDirection.RIGHT,
                instruction = "Swipe right to find $appLabel"
            )
            else -> NudgeCommand.SwipeHint(
                direction = SwipeDirection.UP,
                instruction = "Swipe up to open all apps and find $appLabel"
            )
        }
    }

    private fun findAppIconNode(nodes: List<UiNodeSnapshot>, appLabel: String): UiNodeSnapshot? {
        val exactMatches = nodes.filter { node ->
            val t = node.text.trim()
            val d = node.contentDescription.trim()
            t.equals(appLabel, ignoreCase = true) || d.equals(appLabel, ignoreCase = true)
        }
        if (exactMatches.isNotEmpty()) {
            return exactMatches.minByOrNull { it.boundsInScreen.width() * it.boundsInScreen.height() }
        }

        // Fallback: launcher icon descriptions such as "WhatsApp, 2 notifications"
        return nodes.filter { node ->
            val d = node.contentDescription.trim()
            node.isClickable &&
                d.startsWith(appLabel, ignoreCase = true) &&
                !node.isEditable
        }.minByOrNull { it.boundsInScreen.width() * it.boundsInScreen.height() }
    }

    private fun evaluateWhatsApp(goal: UserGoal, nodes: List<UiNodeSnapshot>): NudgeCommand? {
        val recipient = goal.recipientName

        val messageBox = nodes.firstOrNull { node ->
            node.isEditable && (
                node.viewIdResourceName.endsWith(":id/entry") ||
                    node.hintText.contains("message", ignoreCase = true) ||
                    node.text.equals("Message", ignoreCase = true) ||
                    node.text.equals("Type a message", ignoreCase = true)
                )
        }

        val sendButton = nodes.firstOrNull { node ->
            val isSendDesc = node.contentDescription.equals("Send", ignoreCase = true) ||
                node.text.equals("Send", ignoreCase = true)
            val isSendId = node.viewIdResourceName.endsWith(":id/send")
            (isSendDesc || isSendId) &&
                !node.contentDescription.contains("voice", ignoreCase = true) &&
                !node.isEditable
        }

        // Stage 3 & 4: Inside a WhatsApp chat screen
        if (messageBox != null) {
            val typedMessage = messageBox.effectiveText
                .takeUnless {
                    it.equals("Message", ignoreCase = true) ||
                        it.equals("Type a message", ignoreCase = true)
                }
                .orEmpty()

            if (typedMessage.isNotEmpty()) {
                seenWhatsAppMessageText = true
                return if (sendButton != null) {
                    NudgeCommand.Point(
                        targetBounds = sendButton.boundsInScreen,
                        instruction = "Tap the green Send button"
                    )
                } else {
                    NudgeCommand.TypeHint(
                        targetBounds = messageBox.boundsInScreen,
                        instruction = "Tap the green Send button to send your message"
                    )
                }
            }

            if (seenWhatsAppMessageText) {
                seenWhatsAppMessageText = false
                return NudgeCommand.Done("Message sent!")
            }

            return NudgeCommand.TypeHint(
                targetBounds = messageBox.boundsInScreen,
                instruction = "Tap here and type your message using the keyboard"
            )
        }

        // Stage 2: Search input is active on WhatsApp chats/search screen
        val searchInput = nodes.firstOrNull { node ->
            node.isEditable && (
                node.viewIdResourceName.contains("search", ignoreCase = true) ||
                    node.hintText.contains("search", ignoreCase = true) ||
                    node.hintText.contains("Ask Meta AI", ignoreCase = true) ||
                    node.contentDescription.contains("search", ignoreCase = true)
                )
        }

        if (searchInput != null) {
            val query = searchInput.effectiveText
                .takeUnless {
                    it.equals("Search", ignoreCase = true) ||
                        it.equals("Search…", ignoreCase = true) ||
                        it.contains("Ask Meta AI", ignoreCase = true)
                }
                .orEmpty()

            if (query.isEmpty()) {
                val prompt = if (!recipient.isNullOrBlank()) {
                    "Type $recipient's name on your keyboard"
                } else {
                    "Type the person's name on your keyboard"
                }
                return NudgeCommand.TypeHint(
                    targetBounds = searchInput.boundsInScreen,
                    instruction = prompt
                )
            }

            val matchingRow = findWhatsAppSearchResult(nodes, searchInput, recipient ?: query)
            if (matchingRow != null) {
                val tapPrompt = if (!recipient.isNullOrBlank()) {
                    "Tap $recipient to open their chat"
                } else {
                    "Tap the contact to open their chat"
                }
                return NudgeCommand.Point(
                    targetBounds = matchingRow.boundsInScreen,
                    instruction = tapPrompt
                )
            }

            val keepTyping = if (!recipient.isNullOrBlank()) {
                "Keep typing $recipient's name, then tap their chat"
            } else {
                "Tap the contact when it appears in the results"
            }
            return NudgeCommand.TypeHint(
                targetBounds = searchInput.boundsInScreen,
                instruction = keepTyping
            )
        }

        // Stage 1: Main WhatsApp Chats list — locate Search icon or Search bar
        val searchTrigger = nodes.firstOrNull { node ->
            !node.isEditable && (
                node.viewIdResourceName.contains("menuitem_search", ignoreCase = true) ||
                    node.viewIdResourceName.contains("search_bar", ignoreCase = true) ||
                    node.viewIdResourceName.contains("my_search_bar", ignoreCase = true) ||
                    node.contentDescription.equals("Search", ignoreCase = true) ||
                    node.text.contains("Ask Meta AI or Search", ignoreCase = true) ||
                    node.text.equals("Search", ignoreCase = true)
                )
        }

        if (searchTrigger != null) {
            val prompt = if (!recipient.isNullOrBlank()) {
                "Tap here to search for $recipient"
            } else {
                "Tap here to search for a person"
            }
            return NudgeCommand.Point(
                targetBounds = searchTrigger.boundsInScreen,
                instruction = prompt
            )
        }

        return null
    }

    private fun findWhatsAppSearchResult(
        nodes: List<UiNodeSnapshot>,
        searchInput: UiNodeSnapshot,
        query: String
    ): UiNodeSnapshot? {
        val belowSearch = nodes.filter { node ->
            !node.isEditable &&
                node.boundsInScreen.top > searchInput.boundsInScreen.bottom &&
                node.boundsInScreen.height() > 20
        }

        val matchingTextNode = belowSearch.firstOrNull { node ->
            node.text.contains(query, ignoreCase = true) ||
                node.contentDescription.contains(query, ignoreCase = true)
        }
        if (matchingTextNode != null) {
            // Prefer clickable row container enclosing the matching text if available
            val enclosingRow = belowSearch.firstOrNull { row ->
                row.isClickable && row.boundsInScreen.contains(matchingTextNode.boundsInScreen)
            }
            return enclosingRow ?: matchingTextNode
        }

        return belowSearch.firstOrNull { node ->
            node.isClickable && (
                node.viewIdResourceName.contains("contact", ignoreCase = true) ||
                    node.viewIdResourceName.contains("row", ignoreCase = true) ||
                    node.viewIdResourceName.contains("conversation", ignoreCase = true)
                )
        }
    }

    private fun evaluateGmail(goal: UserGoal, nodes: List<UiNodeSnapshot>): NudgeCommand? {
        val recipient = goal.recipientName

        val sendButton = nodes.firstOrNull { node ->
            !node.isEditable && (
                node.contentDescription.equals("Send", ignoreCase = true) ||
                    node.viewIdResourceName.endsWith(":id/send")
                )
        }

        val toField = nodes.firstOrNull { node ->
            node.isEditable && (
                node.viewIdResourceName.endsWith(":id/to") ||
                    node.viewIdResourceName.contains("peoplekit_autocomplete_text", ignoreCase = true) ||
                    node.contentDescription.startsWith("To", ignoreCase = true) ||
                    node.hintText.equals("To", ignoreCase = true)
                )
        }

        val bodyField = nodes.firstOrNull { node ->
            node.isEditable && (
                node.viewIdResourceName.endsWith(":id/body") ||
                    node.viewIdResourceName.contains("compose_body", ignoreCase = true) ||
                    node.hintText.contains("Compose email", ignoreCase = true) ||
                    node.contentDescription.contains("Compose email", ignoreCase = true)
                )
        }

        val isComposeScreen = toField != null || bodyField != null || sendButton != null

        if (isComposeScreen) {
            gmailSawCompose = true

            // Step 4: Body has text -> point to Send button
            val bodyText = bodyField?.effectiveText
                ?.takeUnless { it.equals("Compose email", ignoreCase = true) }
                .orEmpty()

            if (bodyText.isNotEmpty()) {
                gmailBodyHadText = true
                if (sendButton != null) {
                    return NudgeCommand.Point(
                        targetBounds = sendButton.boundsInScreen,
                        instruction = "Tap Send to send your email"
                    )
                }
            }

            // Look for contact autocomplete suggestion dropdown in "To"
            val suggestion = findGmailAutocompleteSuggestion(nodes, toField, bodyField, recipient)
            if (suggestion != null && !gmailRecipientConfirmed) {
                return NudgeCommand.Point(
                    targetBounds = suggestion.boundsInScreen,
                    instruction = "Tap this contact to add the recipient"
                )
            }

            // Detect if a recipient chip is already present or body is already focused
            val hasRecipientChip = hasGmailRecipientChip(nodes, toField, bodyField)
            val toText = toField?.effectiveText
                ?.takeUnless { it.equals("To", ignoreCase = true) }
                .orEmpty()
            val looksLikeCompletedEmail = toText.contains("@") &&
                toText.substringAfter("@").contains(".")

            if (hasRecipientChip || bodyField?.isFocused == true || looksLikeCompletedEmail) {
                gmailRecipientConfirmed = true
            }

            // Step 2: Point to "To" field until recipient is entered/selected
            if (!gmailRecipientConfirmed && toField != null) {
                val prompt = if (!recipient.isNullOrBlank()) {
                    "Tap here and type $recipient's email or name"
                } else {
                    "Tap here and type the recipient's email or name"
                }
                return NudgeCommand.TypeHint(
                    targetBounds = toField.boundsInScreen,
                    instruction = prompt
                )
            }

            // Step 3: Point to "Compose email" body field
            if (bodyField != null) {
                return NudgeCommand.TypeHint(
                    targetBounds = bodyField.boundsInScreen,
                    instruction = "Tap here and write your email"
                )
            }

            return null
        }

        // Back on Inbox after composing & writing email -> Done!
        if (gmailSawCompose && gmailBodyHadText) {
            gmailSawCompose = false
            gmailBodyHadText = false
            gmailRecipientConfirmed = false
            return NudgeCommand.Done("Email sent!")
        }

        // Step 1: On Gmail Inbox -> find Compose button
        val composeButton = nodes.firstOrNull { node ->
            !node.isEditable && (
                node.viewIdResourceName.endsWith(":id/compose_button") ||
                    node.text.equals("Compose", ignoreCase = true) ||
                    node.contentDescription.equals("Compose", ignoreCase = true)
                )
        }

        if (composeButton != null) {
            return NudgeCommand.Point(
                targetBounds = composeButton.boundsInScreen,
                instruction = "Tap Compose to start a new email"
            )
        }

        return null
    }

    private fun findGmailAutocompleteSuggestion(
        nodes: List<UiNodeSnapshot>,
        toField: UiNodeSnapshot?,
        bodyField: UiNodeSnapshot?,
        recipient: String?
    ): UiNodeSnapshot? {
        val toTyped = toField?.effectiveText.orEmpty()
        if (toTyped.isBlank()) return null

        val topBound = toField?.boundsInScreen?.bottom ?: 0
        val bottomBound = bodyField?.boundsInScreen?.bottom ?: Int.MAX_VALUE

        return nodes.firstOrNull { node ->
            !node.isEditable &&
                node.isClickable &&
                node.boundsInScreen.top >= topBound &&
                node.boundsInScreen.top <= bottomBound &&
                (
                    node.viewIdResourceName.contains("autocomplete", ignoreCase = true) ||
                        node.viewIdResourceName.contains("peoplekit_row", ignoreCase = true) ||
                        node.text.contains("@") ||
                        (!recipient.isNullOrBlank() && node.text.contains(recipient, ignoreCase = true))
                    )
        }
    }

    private fun hasGmailRecipientChip(
        nodes: List<UiNodeSnapshot>,
        toField: UiNodeSnapshot?,
        bodyField: UiNodeSnapshot?
    ): Boolean {
        val maxBottom = bodyField?.boundsInScreen?.top ?: Int.MAX_VALUE
        val minTop = (toField?.boundsInScreen?.top ?: 0) - 40
        return nodes.any { node ->
            !node.isEditable &&
                node.boundsInScreen.top >= minTop &&
                node.boundsInScreen.bottom <= maxBottom &&
                (
                    node.viewIdResourceName.contains("chip", ignoreCase = true) ||
                        node.viewIdResourceName.contains("recipient_chip", ignoreCase = true) ||
                        (node.isClickable && node.text.contains("@"))
                    )
        }
    }

    companion object {
        /**
         * Parses user goal phrases such as:
         * - "Send a WhatsApp message to Rahul"
         * - "Send an email to Priya"
         * - "Guide me on WhatsApp"
         * - "Guide me on Gmail"
         */
        fun parseGoal(rawInput: String): UserGoal? {
            val cleaned = rawInput.trim()
            if (cleaned.isEmpty()) return null

            val lower = cleaned.lowercase()
            val targetApp = when {
                "whatsapp" in lower || "whats app" in lower -> TargetApp.WHATSAPP
                "gmail" in lower || "email" in lower || "mail" in lower -> TargetApp.GMAIL
                else -> return null
            }

            val recipient = extractRecipient(cleaned)
            return UserGoal(targetApp = targetApp, recipientName = recipient)
        }

        private fun extractRecipient(input: String): String? {
            // Match "to <Name>" before trailing phrases like "on WhatsApp" or "using Gmail"
            val toRegex = Regex(
                """\bto\s+([A-Za-z0-9@._+\-]+(?:\s+[A-Za-z0-9@._+\-]+){0,2})""",
                RegexOption.IGNORE_CASE
            )
            val match = toRegex.find(input)
            if (match != null) {
                var candidate = match.groupValues[1].trim()
                candidate = candidate.replace(
                    Regex("""\b(on|via|in|using)\s+(whatsapp|gmail)\b.*$""", RegexOption.IGNORE_CASE),
                    ""
                ).trim().trimEnd('.', ',', '!', '?')

                val ignored = setOf("someone", "a person", "person", "a contact", "contact", "friend")
                if (candidate.isNotBlank() && candidate.lowercase() !in ignored) {
                    return candidate
                }
            }
            return null
        }
    }
}
