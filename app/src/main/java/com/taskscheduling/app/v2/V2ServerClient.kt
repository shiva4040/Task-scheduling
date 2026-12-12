package com.taskscheduling.app.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class V2UiNode(
    val text: String = "",
    val contentDesc: String = "",
    val resourceId: String = "",
    val className: String = "",
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val bounds: List<Int> = listOf(0, 0, 0, 0),
    val centerX: Int = 0,
    val centerY: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("text", text)
        put("content_desc", contentDesc)
        put("resource_id", resourceId)
        put("class_name", className)
        put("clickable", clickable)
        put("scrollable", scrollable)
        put("bounds", JSONArray(bounds))
        put("center_x", centerX)
        put("center_y", centerY)
    }
}

data class V2StepHistoryItem(
    val stepNumber: Int,
    val actionType: String,
    val label: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val targetElement: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("step_number", stepNumber)
        put("action_type", actionType)
        put("label", label)
        put("x", x)
        put("y", y)
        if (targetElement != null) put("target_element", targetElement)
    }
}

data class V2PlannedStep(
    val actionType: String,
    val x: Int,
    val y: Int,
    val endX: Int? = null,
    val endY: Int? = null,
    val textInput: String? = null,
    val durationMs: Long = 300L,
    val waitAfterMs: Long = 1500L,
    val label: String = "",
    val explanation: String = "",
    val targetElement: String? = null,
    val confidence: Float = 0.9f,
    val isDone: Boolean = false,
    val isError: Boolean = false,
    val engineUsed: String = "local_hybrid",
    val latencyMs: Int = 0,
    val stepNumber: Int = 1,
    val expectedScreen: String = "",
    val targetUiElement: String? = targetElement,
    val gestureType: String = actionType,
    val expectedResult: String = "",
    val verificationCondition: String = "",
    val tapCount: Int = 1,
    val usedVisionFallback: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val scrollStrategy: String? = null,
    val maxScrollAttempts: Int = 1,
    val stepFraction: Float? = null
)

data class V2VerifyResult(
    val verified: Boolean,
    val confidence: Float,
    val reason: String,
    val shouldRevise: Boolean,
    val engineUsed: String,
    val latencyMs: Int
)

data class V2HealthInfo(
    val status: String,
    val version: String,
    val modelMode: String
)

data class V2ValidateIntentResult(
    val valid: Boolean,
    val canHandle: Boolean,
    val understoodIntent: String,
    val clarificationNeeded: String?,
    val suggestedStepsPreview: List<String>
)

data class V2PlanWorkflowResult(
    val goal: String,
    val device: String,
    val executionMode: String,
    val requiresConfirmation: Boolean,
    val steps: List<V2PlannedStep>,
    val engineUsed: String,
    val isConversational: Boolean = false,
    val chatReply: String? = null
)

/**
 * Validates structured AI plans and individual steps before execution (Phase 2).
 * Rejects missing, malformed, out-of-bounds, or contradictory plans/steps.
 */
object V2PlanValidator {
    private val validActionTypes = setOf(
        "TAP", "DOUBLE_TAP", "LONG_PRESS",
        "SWIPE", "SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT",
        "SCROLL", "PINCH_IN", "PINCH_OUT",
        "BACK", "HOME", "WAIT", "VERIFY_SCREEN", "TEXT_INPUT",
        "LAUNCH_APP", "CHAT_REPLY", "DONE"
    )

    data class ValidationResult(val isValid: Boolean, val reason: String = "")

    fun validatePlan(plan: V2PlanWorkflowResult): ValidationResult {
        if (plan.isConversational) {
            return if (!plan.chatReply.isNullOrBlank()) ValidationResult(true)
            else ValidationResult(false, "Conversational plan missing chatReply")
        }
        if (plan.steps.isEmpty()) {
            return ValidationResult(false, "Plan has zero steps")
        }
        for (step in plan.steps) {
            val stepRes = validateStep(step)
            if (!stepRes.isValid) return stepRes
        }
        return ValidationResult(true)
    }

    fun validateStep(step: V2PlannedStep, screenWidth: Int = 0, screenHeight: Int = 0): ValidationResult {
        val action = step.actionType.trim().uppercase()
        if (action !in validActionTypes) {
            return ValidationResult(false, "Unsupported actionType: '${step.actionType}'")
        }
        if (step.isError) {
            return ValidationResult(false, "Step marked as error: ${step.explanation}")
        }
        if (step.isDone && action != "DONE" && action != "CHAT_REPLY") {
            return ValidationResult(false, "Contradictory step: isDone=true with actionType=$action")
        }
        if (action == "TEXT_INPUT" && step.textInput.isNullOrBlank()) {
            return ValidationResult(false, "TEXT_INPUT step missing textInput")
        }
        if (step.x < 0 || step.y < 0 || (step.endX ?: 0) < 0 || (step.endY ?: 0) < 0) {
            return ValidationResult(false, "Negative coordinates in step ${step.stepNumber}")
        }
        if (screenWidth > 0 && screenHeight > 0 && (step.x > screenWidth || step.y > screenHeight)) {
            return ValidationResult(false, "Coordinates (${step.x},${step.y}) exceed screen (${screenWidth}x${screenHeight})")
        }
        return ValidationResult(true)
    }
}

/**
 * Lightweight HTTP client for the Task Scheduling v2 Laptop/Remote FastAPI Server.
 */
class V2ServerClient(
    private val connectTimeoutMs: Int = 15000,
    private val readTimeoutMs: Int = 180000
) {

    suspend fun validateIntent(
        serverUrl: String,
        goal: String,
        deviceContext: DeviceContextInfo,
        preferredMode: String = "local_hybrid",
        apiToken: String = ""
    ): Result<V2ValidateIntentResult> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("goal", goal)
                put("device_context", deviceContext.toJson())
                put("preferred_mode", preferredMode)
            }
            val resp = postJson("${serverUrl.trimEnd('/')}/v2/validate-intent", payload, apiToken)
            val stepsArr = resp.optJSONArray("suggested_steps_preview")
            val preview = mutableListOf<String>()
            if (stepsArr != null) {
                for (i in 0 until stepsArr.length()) {
                    preview.add(stepsArr.optString(i))
                }
            }
            V2ValidateIntentResult(
                valid = resp.optBoolean("valid", true),
                canHandle = resp.optBoolean("can_handle", true),
                understoodIntent = resp.optString("understood_intent", goal),
                clarificationNeeded = if (resp.isNull("clarification_needed")) null else resp.optString("clarification_needed"),
                suggestedStepsPreview = preview
            )
        }
    }

    suspend fun checkHealth(serverUrl: String): Result<V2HealthInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = serverUrl.trimEnd('/')
            val conn = (URL("$cleanBase/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = connectTimeoutMs
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) error("Server health HTTP $code: $body")
            val json = JSONObject(body)
            V2HealthInfo(
                status = json.optString("status", "ok"),
                version = json.optString("version", "2.0.0"),
                modelMode = json.optString("model_mode", "local_hybrid")
            )
        }
    }

    suspend fun registerDevice(
        serverUrl: String,
        deviceContext: DeviceContextInfo,
        apiToken: String = ""
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            postJson("${serverUrl.trimEnd('/')}/v2/register-device", deviceContext.toJson(), apiToken)
            Unit
        }
    }

    suspend fun planWorkflow(
        serverUrl: String,
        goal: String,
        deviceContext: DeviceContextInfo,
        executionMode: String = "slow",
        preferredMode: String? = null,
        maxSteps: Int = 15,
        apiToken: String = ""
    ): Result<V2PlanWorkflowResult> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("goal", goal)
                put("device_context", deviceContext.toJson())
                put("execution_mode", executionMode)
                put("max_steps", maxSteps)
                if (preferredMode != null) put("preferred_mode", preferredMode)
            }
            val resp = postJson("${serverUrl.trimEnd('/')}/v2/plan-workflow", payload, apiToken)
            val arr = resp.optJSONArray("steps") ?: JSONArray()
            val steps = mutableListOf<V2PlannedStep>()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                steps.add(parsePlannedStep(s, i + 1))
            }
            V2PlanWorkflowResult(
                goal = resp.optString("goal", goal),
                device = resp.optString("device", ""),
                executionMode = resp.optString("execution_mode", executionMode),
                requiresConfirmation = resp.optBoolean("requires_confirmation", false),
                steps = steps,
                engineUsed = resp.optString("engine_used", "local_hybrid"),
                isConversational = resp.optBoolean("is_conversational", false),
                chatReply = if (resp.isNull("chat_reply")) null else resp.optString("chat_reply").takeIf { it.isNotBlank() }
            )
        }
    }

    private fun parsePlannedStep(resp: JSONObject, defaultStepNumber: Int = 1): V2PlannedStep {
        val gp = resp.optJSONObject("gesture_parameters")
        val targetEl = if (resp.isNull("target_element")) null else resp.optString("target_element")
        val targetUi = if (resp.isNull("target_ui_element")) targetEl else resp.optString("target_ui_element")
        return V2PlannedStep(
            actionType = resp.optString("action_type", "WAIT"),
            x = resp.optInt("x", 0),
            y = resp.optInt("y", 0),
            endX = if (resp.isNull("end_x")) null else resp.optInt("end_x"),
            endY = if (resp.isNull("end_y")) null else resp.optInt("end_y"),
            textInput = if (resp.isNull("text_input")) null else resp.optString("text_input"),
            durationMs = resp.optLong("duration_ms", 300L),
            waitAfterMs = resp.optLong("wait_after_ms", 1500L),
            label = resp.optString("label", ""),
            explanation = resp.optString("explanation", ""),
            targetElement = targetEl,
            confidence = resp.optDouble("confidence", 0.9).toFloat(),
            isDone = resp.optBoolean("is_done", false),
            isError = resp.optBoolean("is_error", false),
            engineUsed = resp.optString("engine_used", "local_hybrid"),
            latencyMs = resp.optInt("latency_ms", 0),
            stepNumber = resp.optInt("step_number", defaultStepNumber),
            expectedScreen = resp.optString("expected_screen", ""),
            targetUiElement = targetUi,
            gestureType = resp.optString("gesture_type", resp.optString("action_type", "WAIT")),
            expectedResult = resp.optString("expected_result", ""),
            verificationCondition = resp.optString("verification_condition", ""),
            tapCount = gp?.optInt("tap_count", 1) ?: 1,
            usedVisionFallback = resp.optBoolean("used_vision_fallback", false),
            requiresConfirmation = resp.optBoolean("requires_confirmation", false),
            scrollStrategy = if (gp == null || gp.isNull("scroll_strategy")) null else gp.optString("scroll_strategy"),
            maxScrollAttempts = gp?.optInt("max_scroll_attempts", 1) ?: 1,
            stepFraction = if (gp == null || gp.isNull("step_fraction")) null else gp.optDouble("step_fraction", 0.45).toFloat()
        )
    }

    suspend fun planNextStep(
        serverUrl: String,
        goal: String,
        screenshotBase64: String?,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo,
        history: List<V2StepHistoryItem>,
        stepIndex: Int,
        maxSteps: Int = 12,
        preferredMode: String? = null,
        apiToken: String = "",
        executionMode: String = "slow",
        visionFallbackOnly: Boolean = true,
        plannedSteps: List<String> = emptyList()
    ): Result<V2PlannedStep> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("goal", goal)
                if (screenshotBase64 != null) put("screenshot_base64", screenshotBase64)
                put("ui_nodes", JSONArray().apply { uiNodes.forEach { put(it.toJson()) } })
                put("device_context", deviceContext.toJson())
                put("history", JSONArray().apply { history.forEach { put(it.toJson()) } })
                put("step_index", stepIndex)
                put("max_steps", maxSteps)
                put("execution_mode", executionMode)
                put("vision_fallback_only", visionFallbackOnly)
                if (plannedSteps.isNotEmpty()) put("planned_steps", JSONArray(plannedSteps))
                if (preferredMode != null) put("preferred_mode", preferredMode)
            }
            val resp = postJson("${serverUrl.trimEnd('/')}/v2/plan-step", payload, apiToken)
            val gp = resp.optJSONObject("gesture_parameters")
            val targetEl = if (resp.isNull("target_element")) null else resp.optString("target_element")
            val targetUi = if (resp.isNull("target_ui_element")) targetEl else resp.optString("target_ui_element")
            V2PlannedStep(
                actionType = resp.optString("action_type", "WAIT"),
                x = resp.optInt("x", 0),
                y = resp.optInt("y", 0),
                endX = if (resp.isNull("end_x")) null else resp.optInt("end_x"),
                endY = if (resp.isNull("end_y")) null else resp.optInt("end_y"),
                textInput = if (resp.isNull("text_input")) null else resp.optString("text_input"),
                durationMs = resp.optLong("duration_ms", 300L),
                waitAfterMs = resp.optLong("wait_after_ms", 1500L),
                label = resp.optString("label", ""),
                explanation = resp.optString("explanation", ""),
                targetElement = targetEl,
                confidence = resp.optDouble("confidence", 0.9).toFloat(),
                isDone = resp.optBoolean("is_done", false),
                isError = resp.optBoolean("is_error", false),
                engineUsed = resp.optString("engine_used", "local_hybrid"),
                latencyMs = resp.optInt("latency_ms", 0),
                stepNumber = resp.optInt("step_number", stepIndex),
                expectedScreen = resp.optString("expected_screen", ""),
                targetUiElement = targetUi,
                gestureType = resp.optString("gesture_type", resp.optString("action_type", "WAIT")),
                expectedResult = resp.optString("expected_result", ""),
                verificationCondition = resp.optString("verification_condition", ""),
                tapCount = gp?.optInt("tap_count", 1) ?: 1,
                usedVisionFallback = resp.optBoolean("used_vision_fallback", false),
                requiresConfirmation = resp.optBoolean("requires_confirmation", false)
            )
        }
    }

    suspend fun verifyAction(
        serverUrl: String,
        goal: String,
        executedSteps: List<V2StepHistoryItem>,
        screenshotBase64: String?,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo,
        preferredMode: String? = null,
        apiToken: String = ""
    ): Result<V2VerifyResult> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("goal", goal)
                put("executed_steps", JSONArray().apply { executedSteps.forEach { put(it.toJson()) } })
                if (screenshotBase64 != null) put("screenshot_base64", screenshotBase64)
                put("ui_nodes", JSONArray().apply { uiNodes.forEach { put(it.toJson()) } })
                put("device_context", deviceContext.toJson())
                if (preferredMode != null) put("preferred_mode", preferredMode)
            }
            val resp = postJson("${serverUrl.trimEnd('/')}/v2/verify-action", payload, apiToken)
            V2VerifyResult(
                verified = resp.optBoolean("verified", true),
                confidence = resp.optDouble("confidence", 0.85).toFloat(),
                reason = resp.optString("reason", ""),
                shouldRevise = resp.optBoolean("should_revise", false),
                engineUsed = resp.optString("engine_used", "local_hybrid"),
                latencyMs = resp.optInt("latency_ms", 0)
            )
        }
    }

    suspend fun transcribeAudioOnline(
        serverUrl: String,
        wavBytes: ByteArray,
        language: String = "en",
        apiToken: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val boundary = "----TSBoundary${UUID.randomUUID()}"
            val url = URL("${serverUrl.trimEnd('/')}/v2/stt")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = connectTimeoutMs
                readTimeout = 10000
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                if (apiToken.isNotBlank()) setRequestProperty("X-TS-Token", apiToken.trim())
            }

            DataOutputStream(BufferedOutputStream(conn.outputStream)).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"language\"\r\n\r\n")
                out.writeBytes("$language\r\n")

                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"audio\"; filename=\"utterance.wav\"\r\n")
                out.writeBytes("Content-Type: audio/wav\r\n\r\n")
                out.write(wavBytes)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }

            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) error("Online STT HTTP $code: $body")
            JSONObject(body).optString("text", "").trim()
        }
    }

    private suspend fun postJson(endpoint: String, payload: JSONObject, apiToken: String = ""): JSONObject {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            if (apiToken.isNotBlank()) setRequestProperty("X-TS-Token", apiToken.trim())
        }
        val handle = kotlin.coroutines.coroutineContext.job.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) error("Server HTTP $code: $body")
            return JSONObject(body)
        } finally {
            handle.dispose()
            conn.disconnect()
        }
    }
}
