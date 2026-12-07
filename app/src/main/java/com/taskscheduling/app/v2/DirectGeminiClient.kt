package com.taskscheduling.app.v2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Direct client for Google Gemini Vision API (no local Python server required).
 * Connects AccessibilityService screenshots + UI nodes directly to Gemini for
 * closed-loop planning, gesture coordinate generation, and outcome verification.
 */
class DirectGeminiClient(
    private val connectTimeoutMs: Int = 60_000,
    private val readTimeoutMs: Int = 600_000,
    private val defaultModel: String = DEFAULT_GEMINI_MODEL
) {

    suspend fun testConnection(
        apiKey: String,
        model: String = defaultModel
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Gemini API key is empty" }
            val startMs = System.currentTimeMillis()
            val targetModel = model.ifBlank { defaultModel }
            val (json, usedModel) = callGeminiJsonWithFallback(
                apiKey = apiKey.trim(),
                primaryModel = targetModel,
                prompt = """Reply with JSON: {"status":"ok","reply":"Gemini API connected"}""",
                screenshotBase64 = null
            )
            val latencyMs = System.currentTimeMillis() - startMs
            val status = json.optString("status", "ok")
            "Connected ($usedModel • $status • ${latencyMs}ms)"
        }
    }

    suspend fun chatReply(
        query: String,
        apiKey: String,
        model: String = defaultModel
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Gemini API key is not configured" }
            val prompt = """
                Reply conversationally and concisely to the user's message in the same language (English, Hindi, or Hinglish).
                Return JSON: {"reply": "<your helpful response>"}
                User: "$query"
            """.trimIndent()
            val (json, _) = callGeminiJsonWithFallback(
                apiKey = apiKey.trim(),
                primaryModel = model.ifBlank { defaultModel },
                prompt = prompt,
                screenshotBase64 = null
            )
            json.optString("reply").ifBlank { json.toString() }
        }
    }

    suspend fun planNextStep(
        goal: String,
        screenshotBase64: String?,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo,
        history: List<V2StepHistoryItem>,
        stepIndex: Int,
        maxSteps: Int = 12,
        executionMode: String = "slow",
        apiKey: String,
        activePackage: String? = null,
        model: String = defaultModel
    ): Result<V2PlannedStep> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Gemini API key is not configured" }
            val startMs = System.currentTimeMillis()
            val prompt = buildStepPrompt(
                goal = goal,
                uiNodes = uiNodes,
                deviceContext = deviceContext,
                history = history,
                stepIndex = stepIndex,
                maxSteps = maxSteps,
                executionMode = executionMode,
                hasScreenshot = !screenshotBase64.isNullOrBlank(),
                activePackage = activePackage
            )
            val (json, usedModel) = callGeminiJsonWithFallback(
                apiKey = apiKey.trim(),
                primaryModel = model.ifBlank { defaultModel },
                prompt = prompt,
                screenshotBase64 = screenshotBase64
            )
            val latencyMs = (System.currentTimeMillis() - startMs).toInt()
            parsePlannedStep(json, stepIndex, usedModel, latencyMs, !screenshotBase64.isNullOrBlank())
        }
    }

    suspend fun verifyAction(
        goal: String,
        executedSteps: List<V2StepHistoryItem>,
        screenshotBase64: String?,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo,
        apiKey: String,
        model: String = defaultModel
    ): Result<V2VerifyResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Gemini API key is not configured" }
            val startMs = System.currentTimeMillis()
            val prompt = buildVerifyPrompt(goal, executedSteps, uiNodes, deviceContext)
            val (json, usedModel) = callGeminiJsonWithFallback(
                apiKey = apiKey.trim(),
                primaryModel = model.ifBlank { defaultModel },
                prompt = prompt,
                screenshotBase64 = screenshotBase64
            )
            val latencyMs = (System.currentTimeMillis() - startMs).toInt()
            V2VerifyResult(
                verified = json.optBoolean("verified", true),
                confidence = json.optDouble("confidence", 0.85).toFloat(),
                reason = json.optString("reason", "Verified by Gemini API"),
                shouldRevise = json.optBoolean("should_revise", false),
                engineUsed = "direct_gemini:$usedModel",
                latencyMs = latencyMs
            )
        }
    }

    private suspend fun callGeminiJsonWithFallback(
        apiKey: String,
        primaryModel: String,
        prompt: String,
        screenshotBase64: String?
    ): Pair<JSONObject, String> {
        val candidates = (listOf(primaryModel) + FALLBACK_MODELS).distinct()
        var lastError: Throwable? = null
        for ((index, candidate) in candidates.withIndex()) {
            coroutineContext.ensureActive()
            try {
                return callGeminiJson(apiKey, candidate, prompt, screenshotBase64) to candidate
            } catch (e: RetryableGeminiException) {
                lastError = e
                if (index < candidates.lastIndex) {
                    val backoffMs = (400L * (index + 1)).coerceAtMost(1600L)
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw e
                    }
                }
            }
        }
        throw (lastError ?: IllegalStateException("All Gemini fallback models failed"))
    }

    private class RetryableGeminiException(message: String) : RuntimeException(message)

    private suspend fun callGeminiJson(
        apiKey: String,
        model: String,
        prompt: String,
        screenshotBase64: String?
    ): JSONObject {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            if (!screenshotBase64.isNullOrBlank()) {
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", screenshotBase64)
                    )
                )
            }
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.1)
            )
        }

        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        val completionHandle = kotlin.coroutines.coroutineContext.job.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        val code: Int
        val body: String
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            code = conn.responseCode
            body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
        } catch (e: java.net.SocketTimeoutException) {
            throw RetryableGeminiException("Gemini API timeout ($model): ${e.message}")
        } catch (e: java.io.IOException) {
            throw RetryableGeminiException("Gemini API network error ($model): ${e.message}")
        } finally {
            completionHandle.dispose()
            conn.disconnect()
        }
        if (code in listOf(404, 429, 500, 502, 503, 504) ||
            body.contains("high demand", ignoreCase = true) ||
            body.contains("UNAVAILABLE", ignoreCase = true) ||
            body.contains("RESOURCE_EXHAUSTED", ignoreCase = true)
        ) {
            throw RetryableGeminiException("Gemini API HTTP $code ($model): $body")
        }
        if (code !in 200..299) error("Gemini API HTTP $code: $body")

        val root = JSONObject(body)
        val rawText = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text", "{}")
            .orEmpty()

        return extractJsonObject(rawText)
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val trimmed = raw.trim()
        runCatching { return JSONObject(trimmed) }
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching { return JSONObject(trimmed.substring(start, end + 1)) }
        }
        return JSONObject()
    }

    private fun parsePlannedStep(
        json: JSONObject,
        stepIndex: Int,
        model: String,
        latencyMs: Int,
        usedVision: Boolean
    ): V2PlannedStep {
        val actionType = json.optString("action_type", "WAIT").uppercase()
        val isConversational = json.optBoolean("is_conversational", false) || actionType == "CHAT_REPLY"
        val isDone = json.optBoolean("is_done", false) || actionType == "DONE" || isConversational
        val targetEl = json.optString("target_element", "").takeIf { it.isNotBlank() && it != "null" }
        val textIn = json.optString("text_input", "").takeIf { it.isNotBlank() && it != "null" }
        val endX = if (json.has("end_x") && !json.isNull("end_x")) json.optInt("end_x") else null
        val endY = if (json.has("end_y") && !json.isNull("end_y")) json.optInt("end_y") else null
        val chatReply = json.optString("chat_reply", "").takeIf { it.isNotBlank() && it != "null" }
        val explanation = chatReply ?: json.optString("explanation", "")

        return V2PlannedStep(
            actionType = if (isConversational) "CHAT_REPLY" else actionType,
            x = json.optInt("x", 0),
            y = json.optInt("y", 0),
            endX = endX,
            endY = endY,
            textInput = textIn,
            durationMs = json.optLong("duration_ms", 300L),
            waitAfterMs = json.optLong("wait_after_ms", 1200L),
            label = json.optString("label", actionType),
            explanation = explanation,
            targetElement = targetEl,
            confidence = json.optDouble("confidence", 0.9).toFloat(),
            isDone = isDone,
            isError = json.optBoolean("is_error", false),
            engineUsed = "direct_gemini:$model",
            latencyMs = latencyMs,
            stepNumber = stepIndex,
            expectedScreen = json.optString("expected_screen", ""),
            targetUiElement = targetEl,
            gestureType = actionType,
            expectedResult = json.optString("explanation", ""),
            tapCount = json.optInt("tap_count", 1).coerceIn(1, 5),
            usedVisionFallback = usedVision,
            requiresConfirmation = json.optBoolean("requires_confirmation", false)
        )
    }

    private fun buildStepPrompt(
        goal: String,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo,
        history: List<V2StepHistoryItem>,
        stepIndex: Int,
        maxSteps: Int,
        executionMode: String,
        hasScreenshot: Boolean,
        activePackage: String? = null
    ): String {
        val nodesText = formatNodes(uiNodes)
        val historyText = if (history.isEmpty()) {
            "  (None yet)"
        } else {
            history.joinToString("\n") { h ->
                "  Step ${h.stepNumber}: ${h.actionType} '${h.label}' at (${h.x},${h.y})"
            }
        }
        val visionNote = if (hasScreenshot) {
            "A live screenshot of the current screen is attached. Use BOTH the screenshot and Accessibility UI nodes to pick exact coordinates and actions."
        } else {
            "No screenshot attached; rely on the Accessibility UI nodes."
        }
        val pkgLine = if (!activePackage.isNullOrBlank()) "Current Active App Package: $activePackage\n" else ""

        return """
You are the autonomous Android UI Automation Agent for Task Scheduling, connected directly to Android AccessibilityService.
User Goal: "$goal"
Device: ${deviceContext.manufacturer} ${deviceContext.model} | UI: ${deviceContext.uiSkin} | Android ${deviceContext.androidVersion} (API ${deviceContext.apiLevel})
Screen Resolution: ${deviceContext.screenWidth}x${deviceContext.screenHeight} (${deviceContext.orientation})
${pkgLine}Current Step: $stepIndex / $maxSteps | Speed Mode: $executionMode
$visionNote

Previous Executed Steps:
$historyText

Visible Accessibility UI Nodes:
$nodesText

Choose the SINGLE best next action to progress toward the User Goal.
Allowed action_type values:
- LAUNCH_APP (requires target_element with the app name to open directly, e.g. "My Files", "Files", "Settings", "Chrome", "Gallery", "YouTube")
- TAP (requires x, y, and optionally target_element matching node text/content_desc)
- DOUBLE_TAP (requires x, y)
- LONG_PRESS (requires x, y, duration_ms >= 800)
- SWIPE_UP / SWIPE_DOWN / SWIPE_LEFT / SWIPE_RIGHT / SCROLL (requires x, y, end_x, end_y)
- TEXT_INPUT (requires target_element or x, y of input field, and text_input)
- BACK
- HOME
- WAIT (wait_after_ms)
- CHAT_REPLY (set is_conversational=true and chat_reply="..." if the user is asking a question, chatting, or asking about what is on the screen rather than requesting a UI tap/swipe)
- DONE (set is_done=true ONLY when the user's entire goal is already completed and visible on screen)

Rules:
1. If you need to open an app (such as "My Files" / "Files" to search for a file, or "Settings", etc.) and it is not currently open, prefer action_type="LAUNCH_APP" with target_element="<App Name>". If LAUNCH_APP is not applicable, swipe up on Home screen to open the app drawer.
2. NEVER tap inside "com.taskscheduling.app" (the assistant app itself) unless the goal is explicitly about Task Scheduling.
3. NEVER set is_done=true or action_type="DONE" until the final goal is actually achieved on screen (e.g., if searching for a file named "Shiva", do NOT stop until you have opened the file manager, typed "Shiva" in search, and the search results are shown!).
4. If the user is asking a question or conversational message (not a UI action), return action_type="CHAT_REPLY", is_conversational=true, and put your helpful answer in "chat_reply".
5. Prefer exact node center coordinates (x, y) from the UI nodes or visual element centers from the screenshot.
6. For scrolling a list or finding off-screen items, use SWIPE_UP (e.g., x=${deviceContext.screenWidth / 2}, y=${(deviceContext.screenHeight * 0.72).toInt()}, end_x=${deviceContext.screenWidth / 2}, end_y=${(deviceContext.screenHeight * 0.28).toInt()}).
7. Respond ONLY with a single JSON object matching this schema:
{
  "action_type": "TAP",
  "x": 400,
  "y": 600,
  "end_x": null,
  "end_y": null,
  "text_input": null,
  "target_element": "exact text or content_desc if visible",
  "label": "Short human-readable step description",
  "explanation": "Why this step moves toward the goal",
  "expected_screen": "Expected screen after action",
  "duration_ms": 250,
  "wait_after_ms": 1200,
  "tap_count": 1,
  "is_done": false,
  "is_error": false,
  "requires_confirmation": false,
  "confidence": 0.95
}
        """.trimIndent()
    }

    private fun buildVerifyPrompt(
        goal: String,
        executedSteps: List<V2StepHistoryItem>,
        uiNodes: List<V2UiNode>,
        deviceContext: DeviceContextInfo
    ): String {
        val nodesText = formatNodes(uiNodes, limit = 35)
        val stepsText = executedSteps.joinToString("\n") { s ->
            "  Step ${s.stepNumber}: ${s.actionType} '${s.label}'"
        }.ifBlank { "  (None)" }

        return """
You are verifying whether an Android UI automation goal succeeded based on the final screenshot and Accessibility UI nodes.
User Goal: "$goal"
Device: ${deviceContext.manufacturer} ${deviceContext.model} (${deviceContext.screenWidth}x${deviceContext.screenHeight})

Executed Steps:
$stepsText

Final Screen Accessibility Nodes:
$nodesText

Respond ONLY with JSON:
{
  "verified": true,
  "confidence": 0.92,
  "reason": "Brief explanation of what the screen shows vs the goal",
  "should_revise": false
}
        """.trimIndent()
    }

    private fun formatNodes(nodes: List<V2UiNode>, limit: Int = 50): String {
        val lines = mutableListOf<String>()
        for ((idx, n) in nodes.take(limit).withIndex()) {
            val label = n.text.ifBlank { n.contentDesc }.ifBlank { n.resourceId.substringAfterLast('/') }
            if (label.isBlank() && !n.clickable && !n.scrollable) continue
            lines.add(
                "[$idx] label='${label.take(60)}' clickable=${n.clickable} scrollable=${n.scrollable} center=(${n.centerX},${n.centerY}) bounds=${n.bounds}"
            )
        }
        return if (lines.isEmpty()) "(No accessibility nodes captured)" else lines.joinToString("\n")
    }

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        private val FALLBACK_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-3.1-flash-lite",
            "gemini-flash-lite-latest",
            "gemini-flash-latest",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        )
    }
}
