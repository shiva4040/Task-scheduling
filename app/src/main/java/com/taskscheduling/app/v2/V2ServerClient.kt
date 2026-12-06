package com.taskscheduling.app.v2

import kotlinx.coroutines.Dispatchers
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
    val durationMs: Long = 150L,
    val waitAfterMs: Long = 600L,
    val label: String = "",
    val explanation: String = "",
    val targetElement: String? = null,
    val confidence: Float = 0.9f,
    val isDone: Boolean = false,
    val isError: Boolean = false,
    val engineUsed: String = "local_hybrid",
    val latencyMs: Int = 0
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

/**
 * Lightweight HTTP client for the Task Scheduling v2 Laptop/Remote FastAPI Server.
 */
class V2ServerClient(
    private val connectTimeoutMs: Int = 4000,
    private val readTimeoutMs: Int = 20000
) {

    suspend fun validateIntent(
        serverUrl: String,
        goal: String,
        deviceContext: DeviceContextInfo,
        apiToken: String = ""
    ): Result<V2ValidateIntentResult> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject().apply {
                put("goal", goal)
                put("device_context", deviceContext.toJson())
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
        apiToken: String = ""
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
                if (preferredMode != null) put("preferred_mode", preferredMode)
            }
            val resp = postJson("${serverUrl.trimEnd('/')}/v2/plan-step", payload, apiToken)
            V2PlannedStep(
                actionType = resp.optString("action_type", "WAIT"),
                x = resp.optInt("x", 0),
                y = resp.optInt("y", 0),
                endX = if (resp.isNull("end_x")) null else resp.optInt("end_x"),
                endY = if (resp.isNull("end_y")) null else resp.optInt("end_y"),
                textInput = if (resp.isNull("text_input")) null else resp.optString("text_input"),
                durationMs = resp.optLong("duration_ms", 150L),
                waitAfterMs = resp.optLong("wait_after_ms", 600L),
                label = resp.optString("label", ""),
                explanation = resp.optString("explanation", ""),
                targetElement = if (resp.isNull("target_element")) null else resp.optString("target_element"),
                confidence = resp.optDouble("confidence", 0.9).toFloat(),
                isDone = resp.optBoolean("is_done", false),
                isError = resp.optBoolean("is_error", false),
                engineUsed = resp.optString("engine_used", "local_hybrid"),
                latencyMs = resp.optInt("latency_ms", 0)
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

    private fun postJson(endpoint: String, payload: JSONObject, apiToken: String = ""): JSONObject {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            if (apiToken.isNotBlank()) setRequestProperty("X-TS-Token", apiToken.trim())
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (code !in 200..299) error("Server HTTP $code: $body")
        return JSONObject(body)
    }
}
