package com.taskscheduling.app.v2

import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.CoordinateAction
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.ExecutionSpeedMode
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.domain.model.WorkflowStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import java.util.UUID

/**
 * Abstraction over device screenshot, UI tree capture, and gesture execution
 * so [V2AutomationOrchestrator] can run on real Android AccessibilityService and in unit tests.
 */
interface V2DeviceDriver {
    suspend fun captureScreenshotBase64(): String?
    fun captureUiNodes(): List<V2UiNode>
    fun collectDeviceContext(): DeviceContextInfo
    suspend fun executeStep(step: WorkflowStep): Boolean
    suspend fun performHome(): Boolean
    suspend fun performBack(): Boolean
    fun launchAppByCommand(appName: String): Boolean = false
    fun getActivePackageName(): String? = null
}

class AccessibilityV2DeviceDriver(
    private val service: TaskSchedulingAccessibilityService
) : V2DeviceDriver {

    private val gestureMutex = Mutex()

    override suspend fun captureScreenshotBase64(): String? = service.takeScreenshotBase64()

    override fun captureUiNodes(): List<V2UiNode> = service.captureUiNodes()

    override fun collectDeviceContext(): DeviceContextInfo = DeviceContextProvider.collect(service)

    override suspend fun executeStep(step: WorkflowStep): Boolean = gestureMutex.withLock {
        coroutineContext.ensureActive()
        // Primary detection & native Accessibility action whenever possible
        val handledNatively = when (step.actionType) {
            ActionType.TAP,
            ActionType.LONG_PRESS,
            ActionType.SCROLL,
            ActionType.SWIPE_UP,
            ActionType.SWIPE_DOWN,
            ActionType.TEXT_INPUT -> service.performAccessibilityNodeAction(
                targetElement = step.targetElement,
                actionType = step.actionType,
                textInput = step.textInput
            )
            else -> false
        }
        if (handledNatively) return true

        // Fallback to smooth coordinate gestures only when native Accessibility action cannot execute
        return when (step.actionType) {
            ActionType.HOME -> service.performHome()
            ActionType.BACK -> service.performBack()
            ActionType.WAIT, ActionType.VERIFY_SCREEN -> {
                delay(step.waitDurationMs.coerceAtLeast(150L))
                true
            }
            ActionType.DOUBLE_TAP -> service.performDoubleTap(step.startX, step.startY)
            ActionType.PINCH_IN -> service.performPinch(step.startX, step.startY, pinchIn = true, durationMs = step.durationMs.coerceAtLeast(400L))
            ActionType.PINCH_OUT -> service.performPinch(step.startX, step.startY, pinchIn = false, durationMs = step.durationMs.coerceAtLeast(400L))
            ActionType.SWIPE,
            ActionType.SWIPE_UP,
            ActionType.SWIPE_DOWN,
            ActionType.SWIPE_LEFT,
            ActionType.SWIPE_RIGHT,
            ActionType.SCROLL,
            ActionType.DRAG -> {
                val ex = step.endX ?: step.startX
                val ey = step.endY ?: step.startY
                service.performSwipe(step.startX, step.startY, ex, ey, step.durationMs.coerceAtLeast(250L))
            }
            ActionType.LONG_PRESS -> service.performLongPress(step.startX, step.startY, step.durationMs.coerceAtLeast(800L))
            else -> service.performTap(step.startX, step.startY, step.durationMs.coerceAtLeast(80L))
        }
    }

    override suspend fun performHome(): Boolean = service.performHome()

    override suspend fun performBack(): Boolean = service.performBack()

    override fun launchAppByCommand(appName: String): Boolean {
        val clean = appName.trim().lowercase()
        if (clean == "setting" || clean == "settings") {
            return try {
                val intent = android.content.Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                service.startActivity(intent)
                true
            } catch (_: Exception) {
                service.launchInstalledAppByName("Settings")
            }
        }
        return service.launchInstalledAppByName(appName)
    }

    override fun getActivePackageName(): String? = service.rootInActiveWindow?.packageName?.toString()
}

data class V2ExecutionResult(
    val success: Boolean,
    val usedCachedWorkflow: Boolean,
    val verifiedAtEnd: Boolean,
    val revisedWorkflow: Boolean,
    val stepsExecuted: Int,
    val workflowId: String? = null,
    val message: String,
    val taskId: String = UUID.randomUUID().toString()
)

/**
 * Orchestrates Task Scheduling v2 execution:
 * 1. Cache-first instant replay of locally recorded steps (zero AI latency, works offline).
 * 2. End-of-action verification via the v2 server, with automatic revision if the final screen is wrong.
 * 3. First-time AI discovery loop (screenshot + UI nodes + device context -> server -> execute -> save).
 */
class V2AutomationOrchestrator(
    private val persistenceRepository: WorkflowPersistenceRepository,
    private val serverClient: V2ServerClient,
    private val deviceDriver: V2DeviceDriver,
    private val serverUrlProvider: () -> String,
    private val serverTokenProvider: () -> String = { "" },
    private val modelModeProvider: () -> String = { "local_hybrid" },
    private val aiAgentEnabledProvider: () -> Boolean = { true },
    private val executionSpeedModeProvider: () -> ExecutionSpeedMode = { ExecutionSpeedMode.SLOW },
    private val geminiApiKeyProvider: () -> String = { "" },
    private val directGeminiClient: DirectGeminiClient = DirectGeminiClient(),
    private val confirmationProvider: (suspend (String) -> Boolean)? = null
) {

    private fun isDirectGeminiMode(): Boolean {
        val mode = modelModeProvider().lowercase()
        return mode == "direct_gemini" || mode == "online_gemini_direct"
    }

    private suspend fun requireBoundaryConfirmation(
        goal: String,
        stepLabel: String,
        actionType: String? = null,
        targetElement: String? = null,
        expectedScreen: String? = null,
        textInput: String? = null,
        explicitFlag: Boolean = false,
        uiNodes: List<V2UiNode> = emptyList(),
        activePackage: String? = null,
        isGoalLevel: Boolean = false
    ): Boolean {
        val isSecure = com.taskscheduling.app.assistant.SensitiveActionPolicy.isSecureScreenContext(
            packageName = activePackage,
            screenSummary = expectedScreen,
            uiTextTokens = uiNodes.mapNotNull { n ->
                "${n.text} ${n.contentDesc} ${n.resourceId}".trim().takeIf { it.isNotBlank() }
            }
        )
        val isStepSensitive = com.taskscheduling.app.assistant.SensitiveActionPolicy.isSensitiveStep(
            actionType = actionType,
            label = stepLabel,
            targetElement = targetElement,
            expectedScreen = expectedScreen,
            textInput = textInput,
            requiresConfirmationFlag = explicitFlag,
            isSecureScreen = isSecure
        )
        val isGoalSensitive = com.taskscheduling.app.assistant.SensitiveActionPolicy.isSensitiveGoal(goal)
        if (!isStepSensitive && !isGoalSensitive) {
            return true
        }
        val provider = confirmationProvider ?: return false // Fail closed when provider is unavailable
        val prompt = if (isGoalLevel && !isStepSensitive) {
            "Confirm goal-level sensitive action: $goal"
        } else {
            "Confirm sensitive action ($stepLabel) for: $goal"
        }
        return runCatching { provider.invoke(prompt) }.getOrDefault(false)
    }

    private fun blockedResult(
        revisedWorkflow: Boolean,
        stepsExecuted: Int
    ): V2ExecutionResult = V2ExecutionResult(
        success = false,
        usedCachedWorkflow = false,
        verifiedAtEnd = false,
        revisedWorkflow = revisedWorkflow,
        stepsExecuted = stepsExecuted,
        message = "Blocked: explicit user confirmation is required and was unavailable, rejected, or cancelled."
    )

    suspend fun executeGoal(
        goal: String,
        maxSteps: Int = 10,
        onStatusUpdate: ((String) -> Unit)? = null
    ): V2ExecutionResult {
        val cached = findMatchingCachedWorkflow(goal)

        // Fast Path: Replay locally recorded steps immediately (works offline too!)
        if (cached != null && cached.steps.isNotEmpty()) {
            val cachedGoalApproved = requireBoundaryConfirmation(
                goal = goal,
                stepLabel = cached.name,
                isGoalLevel = true
            )
            if (!cachedGoalApproved) {
                return blockedResult(revisedWorkflow = false, stepsExecuted = 0)
            }
            onStatusUpdate?.invoke("Running recorded '${cached.name}' (${cached.steps.size} steps)...")
            var executed = 0
            for (step in cached.steps) {
                val stepApproved = requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = step.label.ifBlank { step.description },
                    actionType = step.actionType.name,
                    targetElement = step.targetElement,
                    expectedScreen = step.targetScreen,
                    textInput = step.textInput
                )
                if (!stepApproved) {
                    return blockedResult(revisedWorkflow = false, stepsExecuted = executed)
                }
                val ok = deviceDriver.executeStep(step)
                if (!ok) break
                executed++
                delay(step.waitAfter.coerceIn(150L, 1500L))
            }

            // End-of-action verification (only at the end of the action, not every step)
            if (aiAgentEnabledProvider()) {
                onStatusUpdate?.invoke("Verifying final outcome...")
                val finalScreenshot = deviceDriver.captureScreenshotBase64()
                val finalNodes = deviceDriver.captureUiNodes()
                val deviceCtx = deviceDriver.collectDeviceContext()
                val history = cached.steps.mapIndexed { idx, s ->
                    V2StepHistoryItem(idx + 1, s.actionType.name, s.label, s.startX, s.startY, s.targetElement)
                }

                val verifyResult = if (isDirectGeminiMode()) {
                    directGeminiClient.verifyAction(
                        goal = goal,
                        executedSteps = history,
                        screenshotBase64 = finalScreenshot,
                        uiNodes = finalNodes,
                        deviceContext = deviceCtx,
                        apiKey = geminiApiKeyProvider()
                    ).getOrNull()
                } else {
                    serverClient.verifyAction(
                        serverUrl = serverUrlProvider(),
                        goal = goal,
                        executedSteps = history,
                        screenshotBase64 = finalScreenshot,
                        uiNodes = finalNodes,
                        deviceContext = deviceCtx,
                        preferredMode = modelModeProvider(),
                        apiToken = serverTokenProvider()
                    ).getOrNull()
                }

                if (verifyResult != null && !verifyResult.verified && verifyResult.shouldRevise) {
                    onStatusUpdate?.invoke("Unexpected screen detected; revising steps with AI...")
                    deviceDriver.performHome()
                    delay(400L)
                    val revised = runDiscoveryAndSave(goal, maxSteps, existingWorkflowId = cached.id, onStatusUpdate = onStatusUpdate)
                    return revised.copy(revisedWorkflow = true)
                }

                return V2ExecutionResult(
                    success = executed == cached.steps.size,
                    usedCachedWorkflow = true,
                    verifiedAtEnd = verifyResult?.verified ?: true,
                    revisedWorkflow = false,
                    stepsExecuted = executed,
                    workflowId = cached.id,
                    message = verifyResult?.reason?.ifBlank { "Completed cached workflow" } ?: "Completed cached workflow"
                )
            }

            return V2ExecutionResult(
                success = executed == cached.steps.size,
                usedCachedWorkflow = true,
                verifiedAtEnd = false,
                revisedWorkflow = false,
                stepsExecuted = executed,
                workflowId = cached.id,
                message = "Completed cached workflow offline"
            )
        }

        // First-Time AI Discovery Path
        if (!aiAgentEnabledProvider()) {
            return V2ExecutionResult(
                success = false,
                usedCachedWorkflow = false,
                verifiedAtEnd = false,
                revisedWorkflow = false,
                stepsExecuted = 0,
                message = "No recorded workflow found and v2 AI agent is disabled"
            )
        }

        return runDiscoveryAndSave(goal, maxSteps, existingWorkflowId = null, onStatusUpdate = onStatusUpdate)
    }

    private suspend fun runDiscoveryAndSave(
        goal: String,
        maxSteps: Int,
        existingWorkflowId: String?,
        onStatusUpdate: ((String) -> Unit)?
    ): V2ExecutionResult {
        val deviceCtx = deviceDriver.collectDeviceContext()
        val recordedSteps = mutableListOf<WorkflowStep>()
        val history = mutableListOf<V2StepHistoryItem>()
        val speedMode = executionSpeedModeProvider()

        // Direct Gemini API + Accessibility closed-loop (no local server required)
        if (isDirectGeminiMode()) {
            return runDirectGeminiDiscoveryLoop(
                goal = goal,
                maxSteps = maxSteps,
                existingWorkflowId = existingWorkflowId,
                deviceCtx = deviceCtx,
                speedMode = speedMode,
                onStatusUpdate = onStatusUpdate
            )
        }

        // 1. Fetch complete structured API plan first (Gemini / OpenAI / Hybrid)
        val apiPlan = serverClient.planWorkflow(
            serverUrl = serverUrlProvider(),
            goal = goal,
            deviceContext = deviceCtx,
            executionMode = speedMode.name.lowercase(),
            preferredMode = modelModeProvider(),
            maxSteps = maxSteps,
            apiToken = serverTokenProvider()
        ).getOrNull()

        if (apiPlan != null && apiPlan.isConversational && !apiPlan.chatReply.isNullOrBlank()) {
            return V2ExecutionResult(
                success = true,
                usedCachedWorkflow = false,
                verifiedAtEnd = true,
                revisedWorkflow = false,
                stepsExecuted = 0,
                message = apiPlan.chatReply
            )
        }

        if (apiPlan != null && apiPlan.steps.isNotEmpty()) {
            // Show ONLY the API-returned steps first in popup & chat
            val planText = apiPlan.steps.joinToString("\n") { s ->
                val target = s.targetUiElement ?: s.targetElement ?: s.expectedScreen
                val tapNote = if (s.tapCount > 1) " (${s.tapCount}x)" else ""
                "${s.stepNumber}. [${s.gestureType}]$tapNote $target — ${s.expectedResult.ifBlank { s.label }}"
            }
            onStatusUpdate?.invoke(planText)

            if (!requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = "API plan",
                    explicitFlag = apiPlan.requiresConfirmation,
                    activePackage = deviceDriver.getActivePackageName(),
                    isGoalLevel = true
                )
            ) {
                return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = 0)
            }

            // Hardcoded Rule 1: Always go to Home Screen first before executing API steps
            deviceDriver.performHome()
            val homeStep = WorkflowStep(
                id = UUID.randomUUID().toString(),
                order = 0,
                type = ActionType.HOME,
                description = "Go to Home Screen (Hardcoded Base Rule)",
                stepNumber = 0,
                label = "Go to Home Screen",
                actionType = ActionType.HOME,
                isVerified = true
            )
            recordedSteps.add(homeStep)
            history.add(V2StepHistoryItem(0, ActionType.HOME.name, homeStep.label, 0, 0, null))
            delay(350L)

            // Execute the exact API-returned actions underneath (strictly bound to API plan)
            for (planned in apiPlan.steps) {
                val actionType = mapActionType(planned.actionType)
                if (actionType == ActionType.HOME) {
                    // Already on Home Screen via Hardcoded Rule 1; skip duplicate HOME
                    continue
                }
                val targetName = planned.targetUiElement ?: planned.targetElement
                val activePkg = deviceDriver.getActivePackageName()?.lowercase().orEmpty()
                if (!requireBoundaryConfirmation(
                        goal = goal,
                        stepLabel = planned.label.ifBlank { planned.actionType },
                        actionType = planned.actionType,
                        targetElement = targetName,
                        expectedScreen = planned.expectedScreen,
                        textInput = planned.textInput,
                        explicitFlag = planned.requiresConfirmation,
                        activePackage = activePkg
                    )
                ) {
                    return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size)
                }

                // Hardcoded Rule 2: Open apps directly via Android command & skip if already open
                if (!targetName.isNullOrBlank() && actionType == ActionType.TAP &&
                    (planned.expectedScreen.contains("home", ignoreCase = true) ||
                        targetName.equals("Settings", ignoreCase = true) ||
                        targetName.equals("Gallery", ignoreCase = true))
                ) {
                    val alreadyInSettings = targetName.contains("setting", ignoreCase = true) && activePkg.contains("settings")
                    val alreadyInGallery = targetName.contains("gallery", ignoreCase = true) && activePkg.contains("gallery")
                    if (alreadyInSettings || alreadyInGallery) {
                        continue
                    }
                    if (deviceDriver.launchAppByCommand(targetName)) {
                        delay(speedMode.transitionWaitMs)
                        continue
                    }
                }
                var nodes = if (actionType != ActionType.HOME && actionType != ActionType.BACK && actionType != ActionType.WAIT) {
                    deviceDriver.captureUiNodes()
                } else emptyList()

                fun matchTarget(list: List<V2UiNode>, name: String?): V2UiNode? {
                    if (name.isNullOrBlank()) return null
                    val q = name.lowercase()
                    return list.firstOrNull { n ->
                        val c = "${n.text} ${n.contentDesc} ${n.resourceId}".lowercase()
                        c == q || c.contains(q) || (c.trim().length >= 3 && q.contains(c.trim()))
                    }
                }

                var matchedNode = matchTarget(nodes, targetName)
                if (matchedNode == null && !targetName.isNullOrBlank() && actionType in listOf(ActionType.TAP, ActionType.DOUBLE_TAP, ActionType.LONG_PRESS)) {
                    // Scroll incrementally (left-biased x works on both split-pane tablets and phones) to find off-screen items
                    val scrollX = (deviceCtx.screenWidth * 0.22f).toInt().coerceAtLeast(100)
                    val scrollStartY = (deviceCtx.screenHeight * 0.72f).toInt()
                    val scrollEndY = (deviceCtx.screenHeight * 0.28f).toInt()
                    for (attempt in 1..4) {
                        val scrollStep = WorkflowStep(
                            id = UUID.randomUUID().toString(),
                            order = planned.stepNumber,
                            type = ActionType.SWIPE_UP,
                            startX = scrollX,
                            startY = scrollStartY,
                            endX = scrollX,
                            endY = scrollEndY,
                            duration = speedMode.swipeDurationMs,
                            waitAfter = 400L,
                            description = "Scroll to locate $targetName (attempt $attempt)",
                            stepNumber = planned.stepNumber,
                            label = "Scroll for $targetName",
                            actionType = ActionType.SWIPE_UP,
                            coordinate = CoordinateAction(scrollX, scrollStartY, scrollX, scrollEndY),
                            durationMs = speedMode.swipeDurationMs,
                            isVerified = true
                        )
                        deviceDriver.executeStep(scrollStep)
                        delay(450L)
                        nodes = deviceDriver.captureUiNodes()
                        matchedNode = matchTarget(nodes, targetName)
                        if (matchedNode != null) {
                            recordedSteps.add(scrollStep)
                            break
                        }
                    }
                }

                var execX = matchedNode?.centerX ?: planned.x
                var execY = matchedNode?.centerY ?: planned.y
                if (matchedNode == null && !targetName.isNullOrBlank() && actionType in listOf(ActionType.TAP, ActionType.DOUBLE_TAP, ActionType.LONG_PRESS)) {
                    val screenshot = deviceDriver.captureScreenshotBase64()
                    if (screenshot != null) {
                        val visionStep = serverClient.planNextStep(
                            serverUrl = serverUrlProvider(),
                            goal = "$goal (current step: ${planned.stepNumber}. ${planned.gestureType} $targetName)",
                            screenshotBase64 = screenshot,
                            uiNodes = nodes,
                            deviceContext = deviceCtx,
                            history = history,
                            stepIndex = planned.stepNumber,
                            maxSteps = maxSteps,
                            preferredMode = modelModeProvider(),
                            apiToken = serverTokenProvider(),
                            executionMode = speedMode.name.lowercase(),
                            visionFallbackOnly = false
                        ).getOrNull()
                        if (visionStep != null && visionStep.confidence >= 0.65f && (visionStep.x > 0 || visionStep.y > 0)) {
                            execX = visionStep.x
                            execY = visionStep.y
                        }
                    }
                }

                val effectiveDurationMs = maxOf(
                    planned.durationMs,
                    when (actionType) {
                        ActionType.LONG_PRESS -> speedMode.longPressDurationMs
                        ActionType.PINCH_IN, ActionType.PINCH_OUT -> speedMode.pinchDurationMs
                        ActionType.SWIPE, ActionType.SWIPE_UP, ActionType.SWIPE_DOWN, ActionType.SWIPE_LEFT, ActionType.SWIPE_RIGHT, ActionType.SCROLL -> speedMode.swipeDurationMs
                        else -> planned.durationMs
                    }
                )

                val step = WorkflowStep(
                    id = UUID.randomUUID().toString(),
                    order = planned.stepNumber,
                    type = actionType,
                    startX = execX,
                    startY = execY,
                    endX = planned.endX,
                    endY = planned.endY,
                    duration = effectiveDurationMs,
                    waitAfter = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                    description = planned.expectedResult.ifBlank { planned.label },
                    stepNumber = planned.stepNumber,
                    label = planned.label.ifBlank { "${actionType.label}: ${targetName ?: ""}".trim() },
                    actionType = actionType,
                    coordinate = CoordinateAction(execX, execY, planned.endX, planned.endY),
                    durationMs = effectiveDurationMs,
                    explanation = planned.expectedResult,
                    targetScreen = planned.expectedScreen.ifBlank { null },
                    targetElement = targetName,
                    textInput = planned.textInput,
                    waitDurationMs = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                    expectedScreenState = planned.verificationCondition.ifBlank { null },
                    isVerified = true
                )

                val taps = planned.tapCount.coerceIn(1, 10)
                val isScrollStep = actionType in listOf(ActionType.SCROLL, ActionType.SWIPE_UP, ActionType.SWIPE_DOWN) &&
                    !targetName.isNullOrBlank() &&
                    (planned.maxScrollAttempts > 1 || planned.scrollStrategy == "top_to_bottom_scan")

                if (isScrollStep) {
                    val q = targetName!!.lowercase()
                    fun hasTargetVisible(): Boolean = deviceDriver.captureUiNodes().any { n ->
                        val c = "${n.text} ${n.contentDesc} ${n.resourceId}".lowercase()
                        c == q || c.contains(q)
                    }

                    if (!hasTargetVisible()) {
                        val w = deviceCtx.screenWidth.coerceAtLeast(720)
                        val h = deviceCtx.screenHeight.coerceAtLeast(1280)
                        val cx = w / 2
                        val frac = (planned.stepFraction ?: 0.45f).coerceIn(0.25f, 0.7f)
                        val deltaY = (h * frac).toInt()

                        // Top-to-bottom scan: scroll up once first to ensure we don't miss items above
                        if (planned.scrollStrategy == "top_to_bottom_scan") {
                            val topStep = step.copy(
                                actionType = ActionType.SWIPE_DOWN,
                                type = ActionType.SWIPE_DOWN,
                                startX = cx,
                                startY = (h * 0.30f).toInt(),
                                endX = cx,
                                endY = (h * 0.75f).toInt()
                            )
                            deviceDriver.executeStep(topStep)
                            delay(speedMode.transitionWaitMs)
                        }

                        val attempts = planned.maxScrollAttempts.coerceIn(1, 8)
                        for (attempt in 1..attempts) {
                            if (hasTargetVisible()) break
                            val sy = (h * 0.75f).toInt()
                            val ey = (sy - deltaY).coerceAtLeast((h * 0.15f).toInt())
                            val incStep = step.copy(
                                startX = cx,
                                startY = sy,
                                endX = cx,
                                endY = ey
                            )
                            deviceDriver.executeStep(incStep)
                            delay(speedMode.transitionWaitMs)
                        }
                    }
                } else {
                    repeat(taps) {
                        deviceDriver.executeStep(step)
                        if (taps > 1) delay(120L)
                    }
                }
                recordedSteps.add(step)
                history.add(
                    V2StepHistoryItem(
                        stepNumber = planned.stepNumber,
                        actionType = actionType.name,
                        label = step.label,
                        x = step.startX,
                        y = step.startY,
                        targetElement = step.targetElement
                    )
                )
                delay(maxOf(planned.waitAfterMs, speedMode.transitionWaitMs).coerceIn(200L, 3000L))
            }

            val wf = Workflow(
                id = existingWorkflowId ?: UUID.randomUUID().toString(),
                name = goal.trim().take(60),
                description = "API Plan (${apiPlan.engineUsed} / ${deviceCtx.uiSkin})",
                status = WorkflowStatus.CALIBRATED,
                deviceProfile = DeviceProfile(
                    manufacturer = deviceCtx.manufacturer,
                    model = deviceCtx.model,
                    androidVersion = deviceCtx.androidVersion,
                    apiLevel = deviceCtx.apiLevel,
                    screenWidth = deviceCtx.screenWidth,
                    screenHeight = deviceCtx.screenHeight,
                    density = deviceCtx.density,
                    orientation = deviceCtx.orientation
                ),
                steps = recordedSteps,
                schemaVersion = 2
            )
            persistenceRepository.saveWorkflow(wf)

            // Final screenshot verification against user goal
            val finalScreenshot = deviceDriver.captureScreenshotBase64()
            val finalNodes = deviceDriver.captureUiNodes()
            val verifyResult = serverClient.verifyAction(
                serverUrl = serverUrlProvider(),
                goal = goal,
                executedSteps = history,
                screenshotBase64 = finalScreenshot,
                uiNodes = finalNodes,
                deviceContext = deviceCtx,
                preferredMode = modelModeProvider(),
                apiToken = serverTokenProvider()
            ).getOrNull()

            val verifiedOk = verifyResult?.verified ?: true
            val verifyMsg = verifyResult?.reason?.ifBlank { null }
                ?: "Executed ${recordedSteps.size} API steps (${apiPlan.engineUsed})"
            return V2ExecutionResult(
                success = verifiedOk,
                usedCachedWorkflow = false,
                verifiedAtEnd = verifiedOk,
                revisedWorkflow = existingWorkflowId != null,
                stepsExecuted = recordedSteps.size,
                workflowId = wf.id,
                message = verifyMsg
            )
        }

        // Pre-flight intent validation & high-level plan preview (fallback if /v2/plan-workflow unavailable)
        val validation = serverClient.validateIntent(
            serverUrl = serverUrlProvider(),
            goal = goal,
            deviceContext = deviceCtx,
            apiToken = serverTokenProvider()
        ).getOrNull()

        if (validation != null) {
            if (!validation.valid || !validation.canHandle) {
                val reason = validation.clarificationNeeded ?: "Cannot handle this input."
                onStatusUpdate?.invoke(reason)
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = 0,
                    message = reason
                )
            }
            if (validation.suggestedStepsPreview.isNotEmpty()) {
                val planText = validation.suggestedStepsPreview
                    .mapIndexed { idx, s -> "${idx + 1}. $s" }
                    .joinToString("\n")
                onStatusUpdate?.invoke(planText)
            }
        }

        // Always start from Home screen before performing any discovered action
        deviceDriver.performHome()
        val homeStep = WorkflowStep(
            id = UUID.randomUUID().toString(),
            order = 1,
            type = ActionType.HOME,
            description = "Go to Home Screen",
            stepNumber = 1,
            label = "Go to Home Screen",
            actionType = ActionType.HOME,
            isVerified = true
        )
        recordedSteps.add(homeStep)
        history.add(V2StepHistoryItem(1, ActionType.HOME.name, homeStep.label, 0, 0, null))
        delay(350L)

        var repeatCount = 0
        var lastSignature = ""

        for (stepIdx in 2..(maxSteps + 1)) {
            onStatusUpdate?.invoke("Inspecting Accessibility UI tree (Step $stepIdx, ${speedMode.displayName})...")
            val nodes = deviceDriver.captureUiNodes()

            // Accessibility-first: do NOT send screenshot unless Accessibility cannot identify the element
            var plannedResult = serverClient.planNextStep(
                serverUrl = serverUrlProvider(),
                goal = goal,
                screenshotBase64 = null,
                uiNodes = nodes,
                deviceContext = deviceCtx,
                history = history,
                stepIndex = stepIdx,
                maxSteps = maxSteps,
                preferredMode = modelModeProvider(),
                apiToken = serverTokenProvider(),
                executionMode = speedMode.name.lowercase(),
                visionFallbackOnly = true
            )

            var planned = plannedResult.getOrElse { err ->
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = "Server unreachable: ${err.message}"
                )
            }

            // Screenshot fallback ONLY when Accessibility tree could not resolve target reliably
            val needsVisionFallback = !planned.isDone && (nodes.isEmpty() || planned.confidence < 0.65f || (planned.targetElement == null && planned.actionType == "WAIT"))
            if (needsVisionFallback) {
                onStatusUpdate?.invoke("Accessibility could not locate target; capturing screenshot for Vision fallback...")
                val screenshot = deviceDriver.captureScreenshotBase64()
                if (screenshot != null) {
                    val visionRes = serverClient.planNextStep(
                        serverUrl = serverUrlProvider(),
                        goal = goal,
                        screenshotBase64 = screenshot,
                        uiNodes = nodes,
                        deviceContext = deviceCtx,
                        history = history,
                        stepIndex = stepIdx,
                        maxSteps = maxSteps,
                        preferredMode = modelModeProvider(),
                        apiToken = serverTokenProvider(),
                        executionMode = speedMode.name.lowercase(),
                        visionFallbackOnly = false
                    ).getOrNull()
                    if (visionRes != null) {
                        planned = visionRes
                    }
                }
            }

            if (planned.actionType == "CHAT_REPLY") {
                val reply = planned.explanation.ifBlank { planned.label }.ifBlank { "Done." }
                return V2ExecutionResult(
                    success = true,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = true,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = reply
                )
            }

            if (planned.isDone || planned.actionType == "DONE") {
                break
            }

            if (!requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = planned.label.ifBlank { planned.actionType },
                    actionType = planned.actionType,
                    targetElement = planned.targetElement ?: planned.targetUiElement,
                    expectedScreen = planned.expectedScreen,
                    textInput = planned.textInput,
                    explicitFlag = planned.requiresConfirmation,
                    uiNodes = nodes,
                    activePackage = deviceDriver.getActivePackageName()
                )
            ) {
                return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size)
            }

            if (planned.actionType == "LAUNCH_APP") {
                val appToLaunch = (planned.targetElement ?: planned.textInput ?: planned.label).trim()
                if (appToLaunch.isNotBlank()) {
                    onStatusUpdate?.invoke("Launching $appToLaunch...")
                    val launched = deviceDriver.launchAppByCommand(appToLaunch)
                    if (launched) {
                        history.add(V2StepHistoryItem(stepIdx, "LAUNCH_APP", "Launch $appToLaunch", 0, 0, appToLaunch))
                        delay(maxOf(1200L, speedMode.transitionWaitMs))
                        continue
                    }
                }
            }

            val signature = "${planned.actionType}:${planned.x}:${planned.y}"
            if (signature == lastSignature) {
                repeatCount++
                if (repeatCount >= 2) {
                    onStatusUpdate?.invoke("Detected repeated step; stopping loop safely.")
                    break
                }
            } else {
                repeatCount = 0
                lastSignature = signature
            }

            val actionType = mapActionType(planned.actionType)
            val effectiveDurationMs = maxOf(
                planned.durationMs,
                when (actionType) {
                    ActionType.LONG_PRESS -> speedMode.longPressDurationMs
                    ActionType.PINCH_IN, ActionType.PINCH_OUT -> speedMode.pinchDurationMs
                    ActionType.SWIPE, ActionType.SWIPE_UP, ActionType.SWIPE_DOWN, ActionType.SWIPE_LEFT, ActionType.SWIPE_RIGHT, ActionType.SCROLL -> speedMode.swipeDurationMs
                    else -> planned.durationMs
                }
            )
            val step = WorkflowStep(
                id = UUID.randomUUID().toString(),
                order = stepIdx,
                type = actionType,
                startX = planned.x,
                startY = planned.y,
                endX = planned.endX,
                endY = planned.endY,
                duration = effectiveDurationMs,
                waitAfter = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                description = planned.label.ifBlank { planned.explanation },
                stepNumber = stepIdx,
                label = planned.label.ifBlank { "${actionType.label} Step $stepIdx" },
                actionType = actionType,
                coordinate = CoordinateAction(planned.x, planned.y, planned.endX, planned.endY),
                durationMs = effectiveDurationMs,
                explanation = planned.explanation,
                targetScreen = planned.expectedScreen.ifBlank { null },
                targetElement = planned.targetElement,
                textInput = planned.textInput,
                waitDurationMs = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                expectedScreenState = planned.verificationCondition.ifBlank { null },
                isVerified = true
            )

            val taps = planned.tapCount.coerceIn(1, 10)
            onStatusUpdate?.invoke("Executing (${speedMode.displayName}): ${step.label}" + if (taps > 1) " (${taps}x)" else "")
            repeat(taps) {
                deviceDriver.executeStep(step)
                if (taps > 1) delay(120L)
            }
            recordedSteps.add(step)
            history.add(
                V2StepHistoryItem(
                    stepNumber = stepIdx,
                    actionType = actionType.name,
                    label = step.label,
                    x = step.startX,
                    y = step.startY,
                    targetElement = step.targetElement
                )
            )
            delay(maxOf(planned.waitAfterMs, speedMode.transitionWaitMs).coerceIn(200L, 3000L))
        }

        var savedId: String? = null
        if (recordedSteps.isNotEmpty()) {
            val wf = Workflow(
                id = existingWorkflowId ?: UUID.randomUUID().toString(),
                name = goal.trim().take(60),
                description = "Auto-discovered by v2 AI (${deviceCtx.uiSkin})",
                status = WorkflowStatus.CALIBRATED,
                deviceProfile = DeviceProfile(
                    manufacturer = deviceCtx.manufacturer,
                    model = deviceCtx.model,
                    androidVersion = deviceCtx.androidVersion,
                    apiLevel = deviceCtx.apiLevel,
                    screenWidth = deviceCtx.screenWidth,
                    screenHeight = deviceCtx.screenHeight,
                    density = deviceCtx.density,
                    orientation = deviceCtx.orientation
                ),
                steps = recordedSteps,
                schemaVersion = 2
            )
            persistenceRepository.saveWorkflow(wf)
            savedId = wf.id
        }

        return V2ExecutionResult(
            success = recordedSteps.isNotEmpty(),
            usedCachedWorkflow = false,
            verifiedAtEnd = true,
            revisedWorkflow = existingWorkflowId != null,
            stepsExecuted = recordedSteps.size,
            workflowId = savedId,
            message = if (recordedSteps.isNotEmpty()) {
                "Discovered & saved ${recordedSteps.size} steps for '$goal'"
            } else {
                "No steps discovered for '$goal'"
            }
        )
    }

    private suspend fun runDirectGeminiDiscoveryLoop(
        goal: String,
        maxSteps: Int,
        existingWorkflowId: String?,
        deviceCtx: DeviceContextInfo,
        speedMode: ExecutionSpeedMode,
        onStatusUpdate: ((String) -> Unit)?
    ): V2ExecutionResult {
        val apiKey = geminiApiKeyProvider()
        if (apiKey.isBlank()) {
            return V2ExecutionResult(
                success = false,
                usedCachedWorkflow = false,
                verifiedAtEnd = false,
                revisedWorkflow = existingWorkflowId != null,
                stepsExecuted = 0,
                message = "Gemini API key is not configured."
            )
        }

        val recordedSteps = mutableListOf<WorkflowStep>()
        val history = mutableListOf<V2StepHistoryItem>()

        // Hardcoded Rule 1: Always go to Home Screen first before swiping/searching for the app
        onStatusUpdate?.invoke("Gemini API + Accessibility: returning to Home screen...")
        deviceDriver.performHome()
        val homeStep = WorkflowStep(
            id = UUID.randomUUID().toString(),
            order = 1,
            type = ActionType.HOME,
            description = "Go to Home Screen (Hardcoded Base Rule)",
            stepNumber = 1,
            label = "Go to Home Screen",
            actionType = ActionType.HOME,
            isVerified = true
        )
        recordedSteps.add(homeStep)
        history.add(V2StepHistoryItem(1, ActionType.HOME.name, homeStep.label, 0, 0, null))
        delay(800L)

        var repeatCount = 0
        var lastSignature = ""

        for (stepIdx in 2..(maxSteps + 1)) {
            onStatusUpdate?.invoke("Gemini API analyzing screenshot & UI tree (Step $stepIdx)...")
            val nodes = deviceDriver.captureUiNodes()
            val screenshot = deviceDriver.captureScreenshotBase64()
            val activePkg = deviceDriver.getActivePackageName()

            val plannedResult = directGeminiClient.planNextStep(
                goal = goal,
                screenshotBase64 = screenshot,
                uiNodes = nodes,
                deviceContext = deviceCtx,
                history = history,
                stepIndex = stepIdx,
                maxSteps = maxSteps,
                executionMode = speedMode.name.lowercase(),
                apiKey = apiKey,
                activePackage = activePkg
            )

            val planned = plannedResult.getOrElse { err ->
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = "Gemini API error: ${err.message}"
                )
            }

            if (planned.actionType == "CHAT_REPLY") {
                val reply = planned.explanation.ifBlank { planned.label }.ifBlank { "Done." }
                return V2ExecutionResult(
                    success = true,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = true,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = reply
                )
            }

            if (planned.isDone || planned.actionType == "DONE") {
                onStatusUpdate?.invoke("Gemini API confirmed goal complete.")
                break
            }

            if (!requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = planned.label.ifBlank { planned.actionType },
                    actionType = planned.actionType,
                    targetElement = planned.targetElement ?: planned.targetUiElement,
                    expectedScreen = planned.expectedScreen,
                    textInput = planned.textInput,
                    explicitFlag = planned.requiresConfirmation,
                    uiNodes = nodes,
                    activePackage = deviceDriver.getActivePackageName()
                )
            ) {
                return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size)
            }

            if (planned.actionType == "LAUNCH_APP") {
                val appToLaunch = (planned.targetElement ?: planned.textInput ?: planned.label).trim()
                if (appToLaunch.isNotBlank()) {
                    onStatusUpdate?.invoke("Launching $appToLaunch...")
                    val launched = deviceDriver.launchAppByCommand(appToLaunch)
                    if (launched) {
                        history.add(V2StepHistoryItem(stepIdx, "LAUNCH_APP", "Launch $appToLaunch", 0, 0, appToLaunch))
                        delay(maxOf(1200L, speedMode.transitionWaitMs))
                        continue
                    }
                }
            }

            val signature = "${planned.actionType}:${planned.x}:${planned.y}:${planned.targetElement}"
            if (signature == lastSignature) {
                repeatCount++
                if (repeatCount >= 2) {
                    onStatusUpdate?.invoke("Detected repeated step; stopping loop safely.")
                    break
                }
            } else {
                repeatCount = 0
                lastSignature = signature
            }

            val actionType = mapActionType(planned.actionType)
            val effectiveDurationMs = maxOf(
                planned.durationMs,
                when (actionType) {
                    ActionType.LONG_PRESS -> speedMode.longPressDurationMs
                    ActionType.PINCH_IN, ActionType.PINCH_OUT -> speedMode.pinchDurationMs
                    ActionType.SWIPE, ActionType.SWIPE_UP, ActionType.SWIPE_DOWN, ActionType.SWIPE_LEFT, ActionType.SWIPE_RIGHT, ActionType.SCROLL -> speedMode.swipeDurationMs
                    else -> planned.durationMs
                }
            )
            val step = WorkflowStep(
                id = UUID.randomUUID().toString(),
                order = stepIdx,
                type = actionType,
                startX = planned.x,
                startY = planned.y,
                endX = planned.endX,
                endY = planned.endY,
                duration = effectiveDurationMs,
                waitAfter = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                description = planned.label.ifBlank { planned.explanation },
                stepNumber = stepIdx,
                label = planned.label.ifBlank { "${actionType.label} Step $stepIdx" },
                actionType = actionType,
                coordinate = CoordinateAction(planned.x, planned.y, planned.endX, planned.endY),
                durationMs = effectiveDurationMs,
                explanation = planned.explanation,
                targetScreen = planned.expectedScreen.ifBlank { null },
                targetElement = planned.targetElement,
                textInput = planned.textInput,
                waitDurationMs = maxOf(planned.waitAfterMs, speedMode.stepDelayMs),
                expectedScreenState = planned.verificationCondition.ifBlank { null },
                isVerified = true
            )

            val taps = planned.tapCount.coerceIn(1, 5)
            onStatusUpdate?.invoke("Executing via Accessibility: ${step.label}")
            repeat(taps) {
                deviceDriver.executeStep(step)
                if (taps > 1) delay(120L)
            }
            recordedSteps.add(step)
            history.add(
                V2StepHistoryItem(
                    stepNumber = stepIdx,
                    actionType = actionType.name,
                    label = step.label,
                    x = step.startX,
                    y = step.startY,
                    targetElement = step.targetElement
                )
            )
            delay(maxOf(planned.waitAfterMs, speedMode.transitionWaitMs).coerceIn(300L, 3000L))
        }

        val finalScreenshot = deviceDriver.captureScreenshotBase64()
        val finalNodes = deviceDriver.captureUiNodes()
        val verifyResult = directGeminiClient.verifyAction(
            goal = goal,
            executedSteps = history,
            screenshotBase64 = finalScreenshot,
            uiNodes = finalNodes,
            deviceContext = deviceCtx,
            apiKey = apiKey
        ).getOrNull()

        var savedId: String? = null
        if (recordedSteps.isNotEmpty()) {
            val wf = Workflow(
                id = existingWorkflowId ?: UUID.randomUUID().toString(),
                name = goal.trim().take(60),
                description = "Direct Gemini API + Accessibility (${deviceCtx.uiSkin})",
                status = WorkflowStatus.CALIBRATED,
                deviceProfile = DeviceProfile(
                    manufacturer = deviceCtx.manufacturer,
                    model = deviceCtx.model,
                    androidVersion = deviceCtx.androidVersion,
                    apiLevel = deviceCtx.apiLevel,
                    screenWidth = deviceCtx.screenWidth,
                    screenHeight = deviceCtx.screenHeight,
                    density = deviceCtx.density,
                    orientation = deviceCtx.orientation
                ),
                steps = recordedSteps,
                schemaVersion = 2
            )
            persistenceRepository.saveWorkflow(wf)
            savedId = wf.id
        }

        val verifiedOk = verifyResult?.verified ?: recordedSteps.isNotEmpty()
        val verifyMsg = verifyResult?.reason?.ifBlank { null }
            ?: "Completed ${recordedSteps.size} steps directly via Gemini API"

        return V2ExecutionResult(
            success = verifiedOk,
            usedCachedWorkflow = false,
            verifiedAtEnd = verifiedOk,
            revisedWorkflow = existingWorkflowId != null,
            stepsExecuted = recordedSteps.size,
            workflowId = savedId,
            message = verifyMsg
        )
    }

    fun findMatchingCachedWorkflow(goal: String): Workflow? {
        val normGoal = normalize(goal)
        if (normGoal.isBlank()) return null
        val all = persistenceRepository.getAllWorkflows()
            .filter { it.status == WorkflowStatus.CALIBRATED && it.steps.isNotEmpty() }

        // Exact normalized name match first, then whole-word/phrase overlap (skip tiny <4-char names)
        return all.firstOrNull { normalize(it.name) == normGoal }
            ?: all.firstOrNull {
                val n = normalize(it.name)
                n.length >= 4 && (
                    Regex("\\b${Regex.escape(n)}\\b").containsMatchIn(normGoal) ||
                        (normGoal.length >= 4 && Regex("\\b${Regex.escape(normGoal)}\\b").containsMatchIn(n))
                )
            }
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun mapActionType(raw: String): ActionType = when (raw.uppercase()) {
        "TAP" -> ActionType.TAP
        "DOUBLE_TAP" -> ActionType.DOUBLE_TAP
        "LONG_PRESS" -> ActionType.LONG_PRESS
        "SWIPE" -> ActionType.SWIPE
        "SWIPE_UP" -> ActionType.SWIPE_UP
        "SWIPE_DOWN" -> ActionType.SWIPE_DOWN
        "SWIPE_LEFT" -> ActionType.SWIPE_LEFT
        "SWIPE_RIGHT" -> ActionType.SWIPE_RIGHT
        "SCROLL" -> ActionType.SCROLL
        "PINCH_IN" -> ActionType.PINCH_IN
        "PINCH_OUT" -> ActionType.PINCH_OUT
        "DRAG" -> ActionType.DRAG
        "HOME" -> ActionType.HOME
        "BACK" -> ActionType.BACK
        "TEXT_INPUT" -> ActionType.TEXT_INPUT
        "WAIT" -> ActionType.WAIT
        "VERIFY_SCREEN" -> ActionType.VERIFY_SCREEN
        else -> ActionType.TAP
    }
}
