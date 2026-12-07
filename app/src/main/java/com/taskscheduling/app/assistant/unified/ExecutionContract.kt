package com.taskscheduling.app.assistant.unified

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

enum class ExecutionStatus {
    VERIFIED_SUCCESS,
    PARTIAL,
    FAILED,
    TIMEOUT,
    CANCELLED,
    BLOCKED_BY_ANDROID
}

enum class RecoveryErrorType {
    ELEMENT_NOT_FOUND,
    SCREEN_MISMATCH,
    GESTURE_REJECTED,
    PERMISSION_MISSING,
    SECURE_SCREEN,
    APP_NOT_INSTALLED,
    TIMEOUT,
    UNEXPECTED_DIALOG,
    SERVER_UNREACHABLE,
    USER_CANCELLED,
    BLOCKED_BY_ANDROID
}

data class EvidenceVerificationResult(
    val verified: Boolean,
    val evidence: String,
    val confidence: Float
) {
    val effectiveStatus: ExecutionStatus
        get() = when {
            verified && confidence >= 0.7f -> ExecutionStatus.VERIFIED_SUCCESS
            confidence in 0.35f..0.69f -> ExecutionStatus.PARTIAL
            else -> ExecutionStatus.FAILED
        }
}

data class StructuredExecutionResult(
    val taskId: String,
    val status: ExecutionStatus,
    val goal: String,
    val stepsTaken: Int,
    val retriesUsed: Int = 0,
    val finalForegroundApp: String? = null,
    val finalScreenSummary: String = "",
    val failureReason: String? = null,
    val userActionNeeded: String? = null,
    val errorType: RecoveryErrorType? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("taskId", taskId)
        put("status", status.name)
        put("goal", goal)
        put("stepsTaken", stepsTaken)
        put("retriesUsed", retriesUsed)
        put("finalForegroundApp", finalForegroundApp)
        put("finalScreenSummary", finalScreenSummary)
        put("failureReason", failureReason)
        put("userActionNeeded", userActionNeeded)
    }
}

/**
 * Enforces the Two-Stage AI Response Contract:
 * - Exactly one Stage-1 Acknowledgement per taskId.
 * - Exactly one Stage-2 Completion generated strictly from verified [StructuredExecutionResult].
 * - Neutral truthful fallback when LLM response generation is unavailable.
 */
class TwoStageResponseGenerator(
    private val llmTextGenerator: (suspend (prompt: String) -> Result<String>)? = null
) {
    private val acknowledgedTaskIds = ConcurrentHashMap.newKeySet<String>()
    private val completedTaskIds = ConcurrentHashMap.newKeySet<String>()

    suspend fun generateAcknowledgement(
        taskId: String,
        originalCommand: String,
        intent: RoutedIntent
    ): String? {
        if (!acknowledgedTaskIds.add(taskId)) return null

        val prompt = """
            Generate a short, natural spoken acknowledgement (1 sentence, no fake completion claim) in language=${intent.language}.
            User Command: "$originalCommand"
            Intent: ${intent.intent.name}
            Example: "Okay, opening Settings."
        """.trimIndent()

        val aiResp = llmTextGenerator?.invoke(prompt)?.getOrNull()?.trim()
        if (!aiResp.isNullOrBlank()) return aiResp

        val target = intent.actionRequest ?: originalCommand
        return when (intent.language) {
            "hi" -> "ठीक है, \"$target\" शुरू कर रही हूँ।"
            "hinglish" -> "Theek hai, \"$target\" shuru kar rahi hoon."
            else -> "Okay, working on \"$target\"."
        }
    }

    suspend fun generateCompletion(
        result: StructuredExecutionResult,
        language: String = "en"
    ): String? {
        if (!completedTaskIds.add(result.taskId)) return null

        val prompt = """
            Generate a concise, truthful final response in language=$language strictly from this verified execution result.
            Never claim success if status is not VERIFIED_SUCCESS.
            Result JSON: ${result.toJson()}
        """.trimIndent()

        val aiResp = llmTextGenerator?.invoke(prompt)?.getOrNull()?.trim()
        if (!aiResp.isNullOrBlank()) return aiResp

        // Neutral truthful status fallback (never fake success)
        return when (result.status) {
            ExecutionStatus.VERIFIED_SUCCESS -> when (language) {
                "hi" -> "पूरा हो गया: ${result.goal} (${result.finalScreenSummary.ifBlank { "सत्यापित" }})।"
                "hinglish" -> "Done: ${result.goal} verified (${result.stepsTaken} steps)."
                else -> "Completed and verified: ${result.goal}."
            }
            ExecutionStatus.PARTIAL ->
                "Partially completed (${result.stepsTaken} steps): ${result.failureReason ?: "Verification confidence was low."}"
            ExecutionStatus.CANCELLED ->
                "Cancelled: ${result.goal} was stopped."
            ExecutionStatus.TIMEOUT ->
                "Timed out while running: ${result.goal}."
            ExecutionStatus.BLOCKED_BY_ANDROID ->
                "Blocked by Android restriction: ${result.userActionNeeded ?: result.failureReason ?: "Manual action required."}"
            ExecutionStatus.FAILED ->
                "Could not complete ${result.goal}: ${result.failureReason ?: "Verification failed."}"
        }
    }
}
