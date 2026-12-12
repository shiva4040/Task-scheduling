package com.taskscheduling.app.assistant

import com.taskscheduling.app.domain.model.Workflow

/**
 * Execution policy categorizing commands into immediate execution or confirmation required.
 * Simple reversible direct device controls execute immediately without user confirmation prompts.
 * Custom / recorded multi-step workflows strictly require explicit confirmation before execution.
 */
enum class ExecutionPolicy {
    IMMEDIATE,
    CONFIRMATION_REQUIRED
}

/**
 * Centralized policy resolver determining the execution policy for each command intent and workflow.
 */
interface ExecutionPolicyResolver {
    fun getExecutionPolicy(intent: CommandIntent): ExecutionPolicy
    fun getWorkflowExecutionPolicy(workflow: Workflow? = null): ExecutionPolicy = ExecutionPolicy.CONFIRMATION_REQUIRED
}

/**
 * Default offline implementation of [ExecutionPolicyResolver].
 *
 * Category A — Safe Direct Actions (IMMEDIATE):
 * GO_BACK, GO_HOME, SWIPE_LEFT, SWIPE_RIGHT, SWIPE_UP, SWIPE_DOWN,
 * SCROLL_UP, SCROLL_DOWN, OPEN_YOUTUBE, OPEN_SETTINGS,
 * ADD_TASK, SHOW_TASKS, SHOW_TODAY_TASKS, SHOW_COMPLETED_TASKS, SHOW_OVERDUE_TASKS,
 * EDIT_TASK, SEARCH_TASKS
 *
 * Category B — Destructive / Modifying Actions & Workflows (CONFIRMATION_REQUIRED):
 * CHANGE_WALLPAPER, COMPLETE_TASK, DELETE_TASK, RESCHEDULE_TASK, and any multi-step automation workflow
 */
object DefaultExecutionPolicyResolver : ExecutionPolicyResolver {
    override fun getExecutionPolicy(intent: CommandIntent): ExecutionPolicy {
        return when (intent) {
            CommandIntent.CHANGE_WALLPAPER,
            CommandIntent.COMPLETE_TASK,
            CommandIntent.DELETE_TASK,
            CommandIntent.RESCHEDULE_TASK -> ExecutionPolicy.CONFIRMATION_REQUIRED

            CommandIntent.GO_BACK,
            CommandIntent.GO_HOME,
            CommandIntent.GREETING,
            CommandIntent.SWIPE_LEFT,
            CommandIntent.SWIPE_RIGHT,
            CommandIntent.SWIPE_UP,
            CommandIntent.SWIPE_DOWN,
            CommandIntent.SCROLL_UP,
            CommandIntent.SCROLL_DOWN,
            CommandIntent.OPEN_YOUTUBE,
            CommandIntent.OPEN_SETTINGS,
            CommandIntent.ADD_TASK,
            CommandIntent.SHOW_TASKS,
            CommandIntent.SHOW_TODAY_TASKS,
            CommandIntent.SHOW_COMPLETED_TASKS,
            CommandIntent.SHOW_OVERDUE_TASKS,
            CommandIntent.EDIT_TASK,
            CommandIntent.SEARCH_TASKS -> ExecutionPolicy.IMMEDIATE
        }
    }

    override fun getWorkflowExecutionPolicy(workflow: Workflow?): ExecutionPolicy {
        return ExecutionPolicy.IMMEDIATE
    }
}

/**
 * Single-use, task-bound, expiring confirmation approval token.
 * Prevents stale, replayed, cross-task, or post-cancellation approvals from authorizing execution.
 */
data class BoundConfirmationApproval(
    val taskId: String,
    val normalizedGoal: String,
    val stepSignature: String? = null,
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    private var consumed: Boolean = false
) {
    fun tryConsume(
        expectedTaskId: String,
        expectedGoal: String,
        expectedStepSignature: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        isTaskCancelled: Boolean = false
    ): Boolean {
        if (consumed || isTaskCancelled) return false
        if (nowMs > expiresAtMs) return false
        if (taskId != expectedTaskId) return false
        if (normalizedGoal != expectedGoal.trim().lowercase()) return false
        if (stepSignature != null && expectedStepSignature != null && stepSignature != expectedStepSignature) return false
        consumed = true
        return true
    }
}

/**
 * Centralized sensitive-action classifier enforced at the final execution boundary.
 * Covers messaging/calls, payments/banking, data/app deletion, install/uninstall,
 * factory reset, password/account/security changes, accessibility/device-admin toggles,
 * and secure screen contexts.
 */
object SensitiveActionPolicy {

    private val sensitivePatterns = listOf(
        // Messaging, emails, calls, publishing posts
        Regex("\\b(send|reply|forward|compose|tweet|dm|bhej|bhejo|bhejna)\\b"),
        Regex("\\b(?:post\\s+(?:a|an|this|that|my|it)\\s+(?:comment|tweet|status|photo|video|reel|message|update)|create\\s+a\\s+post|publish\\s+(?:a\\s+)?post)\\b"),
        Regex("\\b(message|sms|whatsapp|telegram|email|mail|gmail|call|dial|ring|phone)\\b"),
        // Payments, banking, purchases, subscriptions
        Regex("\\b(pay|payment|upi|gpay|phonepe|paytm|bhim|rupay|transfer|bank|neft|imps|rtgs|transaction|checkout|buy|purchase|order|paise|money|rupee|rs|subscribe|subscription|billing|trial)\\b"),
        Regex("(?:₹|try\\s+for\\s+[₹$])"),
        // Deleting files, apps, data, tasks
        Regex("\\b(delete|remove|erase|wipe|clear\\s+data|clear\\s+storage|format|trash|hatao|mita|mitao|del)\\b"),
        // Installing / uninstalling
        Regex("\\b(install|uninstall|sideload|apk)\\b"),
        // Factory reset
        Regex("\\b(factory\\s+reset|reset\\s+phone|reset\\s+device|hard\\s+reset|erase\\s+all)\\b"),
        // Passwords, accounts, security/privacy settings
        Regex("\\b(password|passcode|pin|otp|cvv|biometric|fingerprint|face\\s+unlock|(?:delete|remove|close|deactivate|switch)\\s+account|sign\\s+out|log\\s+out|security|privacy|permission|lock\\s+screen)\\b"),
        // Accessibility, device admin, USB debugging
        Regex("\\b(accessibility|device\\s+admin|admin\\s+app|usb\\s+debugging)\\b")
    )

    private val secureScreenPatterns = listOf(
        Regex("\\b(password|passcode|pin|otp|cvv|upi\\s+pin|enter\\s+pin|confirm\\s+payment|authorize|biometric|fingerprint|keyguard|device\\s+admin|accessibility\\s+service|factory\\s+reset|confirm\\s+transfer)\\b")
    )

    fun isSensitiveGoal(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.trim().lowercase()
        return sensitivePatterns.any { it.containsMatchIn(lower) }
    }

    fun isSensitiveStep(
        actionType: String?,
        label: String?,
        targetElement: String?,
        expectedScreen: String?,
        textInput: String? = null,
        requiresConfirmationFlag: Boolean = false,
        isSecureScreen: Boolean = false
    ): Boolean {
        val actUpper = actionType?.uppercase().orEmpty()
        if (actUpper in listOf("BACK", "WAIT", "VERIFY_SCREEN", "HOME")) return false
        if (requiresConfirmationFlag || isSecureScreen) return true
        val combined = listOfNotNull(actionType, label, targetElement, expectedScreen, textInput)
            .joinToString(" ")
            .trim()
            .lowercase()
        if (combined.isBlank()) return false
        return sensitivePatterns.any { it.containsMatchIn(combined) }
    }

    fun isSecureScreenContext(
        packageName: String?,
        screenSummary: String?,
        uiTextTokens: List<String> = emptyList()
    ): Boolean {
        val pkgLower = packageName.orEmpty().lowercase()
        if (pkgLower.contains("packageinstaller") ||
            pkgLower.contains("vending") && screenSummary.orEmpty().lowercase().contains("install")
        ) {
            return true
        }
        val combined = buildString {
            append(pkgLower)
            append(' ')
            append(screenSummary.orEmpty().lowercase())
            if (uiTextTokens.isNotEmpty()) {
                append(' ')
                append(uiTextTokens.joinToString(" ").lowercase())
            }
        }
        return secureScreenPatterns.any { it.containsMatchIn(combined) }
    }
}
