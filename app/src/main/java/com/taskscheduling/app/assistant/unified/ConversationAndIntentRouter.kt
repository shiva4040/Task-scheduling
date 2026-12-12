package com.taskscheduling.app.assistant.unified

import org.json.JSONObject

enum class IntentCategory {
    NORMAL_CHAT,
    PHONE_ACTION,
    MIXED_REQUEST,
    CANCEL_ACTION,
    CLARIFICATION,
    CONFIRMATION_RESPONSE
}

data class RoutedIntent(
    val intent: IntentCategory,
    val confidence: Float,
    val needsConfirmation: Boolean,
    val needsClarification: Boolean,
    val clarificationPrompt: String? = null,
    val actionRequest: String? = null,
    val chatQuery: String? = null,
    val language: String = "en"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("intent", intent.name)
        put("confidence", confidence.toDouble())
        put("needs_confirmation", needsConfirmation)
        put("needs_clarification", needsClarification)
        put("clarification_prompt", clarificationPrompt)
        put("action_request", actionRequest)
        put("chat_query", chatQuery)
        put("language", language)
    }

    companion object {
        fun fromJson(json: JSONObject): RoutedIntent? {
            val rawIntent = json.optString("intent", "").trim().uppercase()
            val category = runCatching { IntentCategory.valueOf(rawIntent) }.getOrNull() ?: return null
            val conf = json.optDouble("confidence", 0.0).toFloat().coerceIn(0f, 1f)
            return RoutedIntent(
                intent = category,
                confidence = conf,
                needsConfirmation = json.optBoolean("needs_confirmation", false),
                needsClarification = json.optBoolean("needs_clarification", false),
                clarificationPrompt = json.optString("clarification_prompt").takeIf { it.isNotBlank() && it != "null" },
                actionRequest = json.optString("action_request").takeIf { it.isNotBlank() && it != "null" },
                chatQuery = json.optString("chat_query").takeIf { it.isNotBlank() && it != "null" },
                language = json.optString("language", "en")
            )
        }
    }
}

data class ConversationTurn(
    val role: String, // "user" | "assistant"
    val text: String,
    val taskId: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Owns conversation history, active target context, pending confirmations, and follow-up resolution.
 */
class ConversationManager(private val maxTurns: Int = 20) {
    private val _turns = mutableListOf<ConversationTurn>()
    val turns: List<ConversationTurn> get() = synchronized(this) { _turns.toList() }

    @Volatile
    var lastReferencedTarget: String? = null
        private set

    @Volatile
    var lastActionTopic: String? = null
        private set

    @Volatile
    var lastChatTopic: String? = null
        private set

    @Synchronized
    fun recordUserTurn(text: String, taskId: String?) {
        _turns.add(ConversationTurn("user", text, taskId))
        while (_turns.size > maxTurns) _turns.removeAt(0)
        extractTargetHint(text)?.let { lastReferencedTarget = it }
    }

    @Synchronized
    fun recordAssistantTurn(text: String, taskId: String?) {
        _turns.add(ConversationTurn("assistant", text, taskId))
        while (_turns.size > maxTurns) _turns.removeAt(0)
    }

    fun updateActionContext(target: String?, actionGoal: String?) {
        if (!target.isNullOrBlank()) lastReferencedTarget = target
        if (!actionGoal.isNullOrBlank()) lastActionTopic = actionGoal
    }

    fun updateChatTopic(topic: String?) {
        if (!topic.isNullOrBlank()) lastChatTopic = topic
    }

    /**
     * Resolves pronouns/anaphora ("it", "that", "isko", "usko") using conversation context.
     */
    fun resolveFollowUp(rawInput: String): String {
        val trimmed = rawInput.trim()
        val lower = trimmed.lowercase()
        val hasPronoun = listOf(" it ", " that ", "isko", "usko", "ise", "use", "this one", "that again")
            .any { lower.contains(it) || lower.endsWith(it.trim()) }
        if (hasPronoun && !lastReferencedTarget.isNullOrBlank()) {
            return "$trimmed (referring to: $lastReferencedTarget)"
        }
        return trimmed
    }

    private fun extractTargetHint(text: String): String? {
        val lower = text.lowercase()
        val knownTargets = listOf(
            "wi-fi", "wifi", "bluetooth", "settings", "setting", "wallpaper",
            "developer options", "multi window", "flashlight", "brightness",
            "airplane mode", "hotspot", "youtube", "whatsapp", "chrome", "camera", "gallery"
        )
        return knownTargets.firstOrNull { lower.contains(it) }
    }
}

/**
 * Classifies English, Hindi, and Hinglish inputs into structured [RoutedIntent] with
 * strict separation between NORMAL_CHAT, PHONE_ACTION, MIXED_REQUEST, CANCEL_ACTION, and CLARIFICATION,
 * plus mandatory sensitive-action confirmation enforcement (Section 9).
 */
class UnifiedIntentRouter(
    private val conversationManager: ConversationManager
) {
    private val cancelKeywords = setOf(
        "stop", "cancel", "abort", "ruko", "chup", "ignore", "mat karo", "stop listening"
    )

    private val sensitiveActionPatterns = listOf(
        "send message", "send sms", "send email", "mail bhejo", "message bhejo", "whatsapp bhejo",
        "call ", "phone lagao", "pay ", "payment", "upi", "bank", "transfer money",
        "delete ", "remove ", "uninstall", "install ", "factory reset", "wipe data", "format",
        "password", "pin ", "account", "security", "accessibility", "device admin", "developer options",
        "change wallpaper", "change my wallpaper"
    )

    private val phoneActionVerbs = listOf(
        "open", "khol", "kholo", "khol do", "launch", "start", "chalu", "on karo", "off karo",
        "turn on", "turn off", "enable", "disable", "toggle", "band kar", "band karo",
        "swipe", "scroll", "tap", "click", "press", "back", "home", "go home", "go back",
        "change", "set", "increase", "decrease", "badhao", "kam karo", "reduce", "switch",
        "send", "bhejo", "call", "pay", "transfer", "delete", "remove", "uninstall", "install", "reset",
        "find", "search", "browse", "save", "create", "reopen", "verify", "check", "compare",
        "calculate", "divide", "multiply", "prepare", "draft", "move", "inspect", "navigate", "timer"
    )

    private val chatQuestionStarters = listOf(
        "what is", "what are", "who is", "why ", "how does", "how to ", "explain", "tell me about",
        "define ", "kya hai", "samjhao", "batao", "meaning of", "example", "difference between"
    )

    fun route(rawInput: String, awaitingConfirmation: Boolean = false): RoutedIntent {
        val trimmed = rawInput.trim()
        val lower = trimmed.lowercase()
        val lang = detectLanguage(trimmed)

        if (trimmed.length < 2) {
            return RoutedIntent(
                intent = IntentCategory.CLARIFICATION,
                confidence = 0.2f,
                needsConfirmation = false,
                needsClarification = true,
                clarificationPrompt = "Please say or type what you would like me to do.",
                language = lang
            )
        }

        // 1. Cancellation has highest priority
        if (cancelKeywords.any { lower == it || lower.startsWith("$it ") || lower.contains(" $it") }) {
            return RoutedIntent(
                intent = IntentCategory.CANCEL_ACTION,
                confidence = 0.98f,
                needsConfirmation = false,
                needsClarification = false,
                actionRequest = trimmed,
                language = lang
            )
        }

        // 2. Confirmation response when waiting on an explicit confirmation
        if (awaitingConfirmation) {
            val yesSet = setOf("yes", "haan", "ha", "ok", "okay", "confirm", "kar do", "proceed", "sure")
            val noSet = setOf("no", "nahi", "nahin", "mat karo", "cancel", "don't", "stop")
            if (yesSet.any { lower == it } || noSet.any { lower == it }) {
                return RoutedIntent(
                    intent = IntentCategory.CONFIRMATION_RESPONSE,
                    confidence = 0.96f,
                    needsConfirmation = false,
                    needsClarification = false,
                    actionRequest = trimmed,
                    language = lang
                )
            }
        }

        val resolved = conversationManager.resolveFollowUp(trimmed)
        val resolvedLower = resolved.lowercase()

        // 3. Mixed request detection ("Open Wi-Fi settings and explain what Wi-Fi does")
        val hasActionVerb = phoneActionVerbs.any { resolvedLower.contains(it) }
        val hasChatCue = chatQuestionStarters.any { resolvedLower.contains(it) } ||
            (resolvedLower.contains(" and ") && (resolvedLower.contains("explain") || resolvedLower.contains("what ") || resolvedLower.contains("batao")))
        if (hasActionVerb && hasChatCue) {
            val parts = resolved.split(Regex("\\s+(?:and|aur)\\s+", RegexOption.IGNORE_CASE), limit = 2)
            val actionPart = parts.getOrNull(0)?.trim().orEmpty().ifBlank { resolved }
            val chatPart = parts.getOrNull(1)?.trim().orEmpty().ifBlank { resolved }
            return RoutedIntent(
                intent = IntentCategory.MIXED_REQUEST,
                confidence = 0.88f,
                needsConfirmation = isSensitiveAction(actionPart),
                needsClarification = false,
                actionRequest = actionPart,
                chatQuery = chatPart,
                language = lang
            )
        }

        // 4. Normal chat & contextual chat follow-ups (must NEVER trigger phone automation)
        val isChatFollowUp = (lower.contains("example") || lower.contains("more") || lower.contains("detail") || lower.contains(" it")) &&
            conversationManager.lastChatTopic != null && !hasActionVerb
        if (isChatFollowUp) {
            return RoutedIntent(
                intent = IntentCategory.NORMAL_CHAT,
                confidence = 0.88f,
                needsConfirmation = false,
                needsClarification = false,
                chatQuery = "$trimmed (Context: ${conversationManager.lastChatTopic})",
                language = lang
            )
        }
        if (hasChatCue && !hasActionVerb) {
            conversationManager.updateChatTopic(trimmed)
            return RoutedIntent(
                intent = IntentCategory.NORMAL_CHAT,
                confidence = 0.92f,
                needsConfirmation = false,
                needsClarification = false,
                chatQuery = trimmed,
                language = lang
            )
        }

        // 5. Ambiguous pronoun-only action with no context -> Clarification
        val ambiguousOnly = lower in setOf("open it", "turn it off", "turn it on", "band karo", "isko band karo", "usko open karo")
        if (ambiguousOnly && conversationManager.lastReferencedTarget == null) {
            return RoutedIntent(
                intent = IntentCategory.CLARIFICATION,
                confidence = 0.35f,
                needsConfirmation = false,
                needsClarification = true,
                clarificationPrompt = "Which app or setting would you like me to control?",
                language = lang
            )
        }

        // 6. Phone action (English, Hindi, or Hinglish)
        if (hasActionVerb || conversationManager.lastReferencedTarget != null && ambiguousOnly) {
            conversationManager.updateActionContext(null, resolved)
            return RoutedIntent(
                intent = IntentCategory.PHONE_ACTION,
                confidence = 0.90f,
                needsConfirmation = isSensitiveAction(resolved),
                needsClarification = false,
                actionRequest = resolved,
                language = lang
            )
        }

        // 7. Default to NORMAL_CHAT for general conversational questions/statements
        conversationManager.updateChatTopic(trimmed)
        return RoutedIntent(
            intent = IntentCategory.NORMAL_CHAT,
            confidence = 0.82f,
            needsConfirmation = false,
            needsClarification = false,
            chatQuery = trimmed,
            language = lang
        )
    }

    fun isSensitiveAction(actionText: String): Boolean {
        val lower = actionText.lowercase()
        return sensitiveActionPatterns.any { lower.contains(it) }
    }

    fun detectLanguage(text: String): String {
        if (text.any { it in '\u0900'..'\u097F' }) return "hi"
        val lower = text.lowercase()
        val hinglishWords = listOf("karo", "khol", "band", "batao", "samjhao", "isko", "usko", "mera", "chalu", "hai")
        if (hinglishWords.any { Regex("\\b$it\\b").containsMatchIn(lower) }) return "hinglish"
        return "en"
    }
}
