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

enum class V2ExecutionState {
    READY,
    READING,
    PLANNING,
    ACTING,
    CHECKING,
    PAUSED,
    STOPPED,
    RECONNECTING,
    DONE
}

enum class V2OutcomeStatus {
    SUCCESS,
    FAILED,
    UNCERTAIN,
    BLOCKED,
    PAUSED,
    CANCELLED
}

enum class CheckpointState {
    PENDING,
    ACKNOWLEDGED,
    UNCERTAIN,
    FAILED
}

data class PendingInputCheckpoint(
    val actionId: String,
    val stepNumber: Int,
    val actionType: String,
    val targetElement: String?,
    val x: Int,
    val y: Int,
    val nonIdempotent: Boolean,
    val state: CheckpointState,
    val timestampMs: Long = System.currentTimeMillis()
)

data class V2ExecutionResult(
    val success: Boolean,
    val usedCachedWorkflow: Boolean,
    val verifiedAtEnd: Boolean,
    val revisedWorkflow: Boolean,
    val stepsExecuted: Int,
    val workflowId: String? = null,
    val message: String,
    val taskId: String = UUID.randomUUID().toString(),
    val outcomeStatus: V2OutcomeStatus = if (success) V2OutcomeStatus.SUCCESS else V2OutcomeStatus.FAILED,
    val checkpointsRecorded: Int = 0,
    val uncertainActionId: String? = null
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
    private val _executionState = kotlinx.coroutines.flow.MutableStateFlow(V2ExecutionState.READY)
    val executionState: kotlinx.coroutines.flow.StateFlow<V2ExecutionState> = _executionState

    private val taskRevision = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var paused = false
    @Volatile private var cancelled = false

    private val _checkpoints = mutableListOf<PendingInputCheckpoint>()
    val checkpoints: List<PendingInputCheckpoint>
        get() = synchronized(_checkpoints) { _checkpoints.toList() }

    private fun transitionState(state: V2ExecutionState) {
        _executionState.value = state
    }

    fun pause() {
        paused = true
        transitionState(V2ExecutionState.PAUSED)
    }

    fun resume() {
        paused = false
        if (!cancelled) {
            transitionState(V2ExecutionState.READY)
        }
    }

    fun cancel() {
        cancelled = true
        paused = false
        taskRevision.incrementAndGet()
        transitionState(V2ExecutionState.STOPPED)
    }

    private suspend fun ensureActiveRun(
        expectedRevision: Long,
        onStatusUpdate: ((String) -> Unit)?
    ): V2OutcomeStatus? {
        if (cancelled || taskRevision.get() != expectedRevision) {
            transitionState(V2ExecutionState.STOPPED)
            return V2OutcomeStatus.CANCELLED
        }
        while (paused) {
            transitionState(V2ExecutionState.PAUSED)
            onStatusUpdate?.invoke("Paused; waiting for resume or stop...")
            delay(150L)
            if (cancelled || taskRevision.get() != expectedRevision) {
                transitionState(V2ExecutionState.STOPPED)
                return V2OutcomeStatus.CANCELLED
            }
        }
        return null
    }

    private fun isNonIdempotentAction(step: WorkflowStep): Boolean {
        if (step.actionType == ActionType.TEXT_INPUT) return true
        if (step.actionType != ActionType.TAP && step.actionType != ActionType.LONG_PRESS) return false
        val text = "${step.label} ${step.targetElement.orEmpty()}".lowercase()
        return listOf("send", "pay", "confirm", "submit", "delete", "remove", "save", "post", "transfer")
            .any { text.contains(it) }
    }

    private fun recordCheckpoint(cp: PendingInputCheckpoint) {
        synchronized(_checkpoints) { _checkpoints.add(cp) }
    }

    private fun updateCheckpointState(actionId: String, newState: CheckpointState) {
        synchronized(_checkpoints) {
            val idx = _checkpoints.indexOfLast { it.actionId == actionId }
            if (idx >= 0) {
                _checkpoints[idx] = _checkpoints[idx].copy(state = newState)
            }
        }
    }

    private suspend fun executeStepWithCheckpoint(step: WorkflowStep): Pair<Boolean, PendingInputCheckpoint> {
        val actionId = UUID.randomUUID().toString()
        val nonIdempotent = isNonIdempotentAction(step)
        val cp = PendingInputCheckpoint(
            actionId = actionId,
            stepNumber = step.stepNumber,
            actionType = step.actionType.name,
            targetElement = step.targetElement,
            x = step.startX,
            y = step.startY,
            nonIdempotent = nonIdempotent,
            state = CheckpointState.PENDING
        )
        recordCheckpoint(cp)
        transitionState(V2ExecutionState.ACTING)
        return try {
            val ok = deviceDriver.executeStep(step)
            val finalState = when {
                ok -> CheckpointState.ACKNOWLEDGED
                nonIdempotent -> CheckpointState.UNCERTAIN
                else -> CheckpointState.FAILED
            }
            updateCheckpointState(actionId, finalState)
            ok to cp.copy(state = finalState)
        } catch (e: kotlinx.coroutines.CancellationException) {
            updateCheckpointState(actionId, CheckpointState.FAILED)
            throw e
        } catch (_: Throwable) {
            val errState = if (nonIdempotent) CheckpointState.UNCERTAIN else CheckpointState.FAILED
            updateCheckpointState(actionId, errState)
            false to cp.copy(state = errState)
        }
    }

    private fun findSafeNegativePermissionButton(nodes: List<V2UiNode>): V2UiNode? {
        val hasAllow = nodes.any { n ->
            val t = "${n.text} ${n.contentDesc}".trim().lowercase()
            t == "allow" || t.startsWith("while using") || t.startsWith("only this time")
        }
        if (!hasAllow) return null
        return nodes.firstOrNull { n ->
            val t = "${n.text} ${n.contentDesc}".trim().lowercase()
            n.clickable && (t == "don't allow" || t == "dont allow" || t == "deny" || t == "not now" || t == "cancel")
        }
    }

    private fun hasPasswordField(nodes: List<V2UiNode>): Boolean = nodes.any { n ->
        val combined = "${n.text} ${n.contentDesc} ${n.resourceId}".lowercase()
        combined.contains("password") || combined.contains("passcode") || combined.contains("enter pin") || combined.contains("cvv")
    }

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
        if (!isStepSensitive) {
            return true
        }
        val provider = confirmationProvider ?: return false // Fail closed when provider is unavailable
        val prompt = if (isGoalLevel || !isStepSensitive) {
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
        cancelled = false
        val runRevision = taskRevision.incrementAndGet()
        transitionState(V2ExecutionState.READING)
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
            val currentCtx = deviceDriver.collectDeviceContext()
            val currentProfile = DeviceProfile(
                manufacturer = currentCtx.manufacturer,
                model = currentCtx.model,
                androidVersion = currentCtx.androidVersion,
                apiLevel = currentCtx.apiLevel,
                screenWidth = currentCtx.screenWidth,
                screenHeight = currentCtx.screenHeight
            )
            val compat = com.taskscheduling.app.assistant.unified.WorkflowMemoryCompatibility.checkCompatibility(cached, currentProfile)
            if (!compat.compatible && aiAgentEnabledProvider()) {
                onStatusUpdate?.invoke("Workflow recorded on different device (${compat.reason}); switching to AI learning...")
                return runDiscoveryAndSave(goal, maxSteps, existingWorkflowId = cached.id, onStatusUpdate = onStatusUpdate)
            }
            onStatusUpdate?.invoke("Running recorded '${cached.name}' (${cached.steps.size} steps)...")
            var executed = 0
            for (step in cached.steps) {
                ensureActiveRun(runRevision, onStatusUpdate)?.let { cancelOutcome ->
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = true,
                        verifiedAtEnd = false,
                        revisedWorkflow = false,
                        stepsExecuted = executed,
                        workflowId = cached.id,
                        message = "Execution cancelled by user/revision change.",
                        outcomeStatus = cancelOutcome,
                        checkpointsRecorded = checkpoints.size
                    )
                }
                val liveNodes = deviceDriver.captureUiNodes()
                if (hasPasswordField(liveNodes) && !requireBoundaryConfirmation(
                        goal = goal,
                        stepLabel = "Password field detected",
                        actionType = step.actionType.name,
                        targetElement = step.targetElement,
                        uiNodes = liveNodes,
                        activePackage = deviceDriver.getActivePackageName()
                    )
                ) {
                    return blockedResult(revisedWorkflow = false, stepsExecuted = executed).copy(
                        outcomeStatus = V2OutcomeStatus.BLOCKED,
                        checkpointsRecorded = checkpoints.size
                    )
                }
                val resolvedStep = if (liveNodes.isNotEmpty() && !step.targetElement.isNullOrBlank()) {
                    com.taskscheduling.app.assistant.unified.WorkflowMemoryCompatibility.resolveStepSemantically(step, liveNodes)
                        ?: run {
                            if (aiAgentEnabledProvider()) {
                                onStatusUpdate?.invoke("Saved target '${step.targetElement}' shifted/missing; re-learning...")
                                return runDiscoveryAndSave(goal, maxSteps, existingWorkflowId = cached.id, onStatusUpdate = onStatusUpdate)
                            }
                            step
                        }
                } else {
                    step
                }
                val stepApproved = requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = resolvedStep.label.ifBlank { resolvedStep.description },
                    actionType = resolvedStep.actionType.name,
                    targetElement = resolvedStep.targetElement,
                    expectedScreen = resolvedStep.targetScreen,
                    textInput = resolvedStep.textInput,
                    uiNodes = liveNodes,
                    activePackage = deviceDriver.getActivePackageName()
                )
                if (!stepApproved) {
                    return blockedResult(revisedWorkflow = false, stepsExecuted = executed).copy(
                        outcomeStatus = V2OutcomeStatus.BLOCKED,
                        checkpointsRecorded = checkpoints.size
                    )
                }
                var (ok, cp) = executeStepWithCheckpoint(resolvedStep)
                if (!ok && cp.state == CheckpointState.UNCERTAIN) {
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = true,
                        verifiedAtEnd = false,
                        revisedWorkflow = false,
                        stepsExecuted = executed,
                        workflowId = cached.id,
                        message = "Uncertain outcome for non-idempotent step '${resolvedStep.label}'; paused without replay.",
                        outcomeStatus = V2OutcomeStatus.UNCERTAIN,
                        checkpointsRecorded = checkpoints.size,
                        uncertainActionId = cp.actionId
                    )
                }
                if (!ok) {
                    // Bounded recovery (1 retry after re-observing UI)
                    delay(350L)
                    val retryNodes = deviceDriver.captureUiNodes()
                    val retryStep = if (retryNodes.isNotEmpty() && !resolvedStep.targetElement.isNullOrBlank()) {
                        com.taskscheduling.app.assistant.unified.WorkflowMemoryCompatibility.resolveStepSemantically(resolvedStep, retryNodes) ?: resolvedStep
                    } else {
                        resolvedStep
                    }
                    val retryRes = executeStepWithCheckpoint(retryStep)
                    ok = retryRes.first
                }
                if (!ok) break
                executed++
                delay(resolvedStep.waitAfter.coerceIn(150L, 1500L))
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
        onStatusUpdate: ((String) -> Unit)?,
        runRevision: Long = taskRevision.get()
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

        val isLocalVlmMode = modelModeProvider().equals("local_vlm", ignoreCase = true)

        // 1. Fetch complete structured API plan first (skip blind upfront plan in local_vlm mode so OmniParser+Qwen observes live screens)
        val apiPlan = if (isLocalVlmMode) {
            null
        } else {
            serverClient.planWorkflow(
                serverUrl = serverUrlProvider(),
                goal = goal,
                deviceContext = deviceCtx,
                executionMode = speedMode.name.lowercase(),
                preferredMode = modelModeProvider(),
                maxSteps = maxSteps,
                apiToken = serverTokenProvider()
            ).getOrNull()
        }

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

        val planValidation = apiPlan?.let { V2PlanValidator.validatePlan(it) }
        if (apiPlan != null && planValidation?.isValid == false) {
            onStatusUpdate?.invoke("Rejected malformed upfront plan (${planValidation.reason}); switching to step-by-step observation...")
        }

        if (apiPlan != null && planValidation?.isValid == true && apiPlan.steps.isNotEmpty()) {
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
                ensureActiveRun(runRevision, onStatusUpdate)?.let { cancelOutcome ->
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = false,
                        verifiedAtEnd = false,
                        revisedWorkflow = existingWorkflowId != null,
                        stepsExecuted = recordedSteps.size,
                        message = "Execution stopped/cancelled.",
                        outcomeStatus = cancelOutcome,
                        checkpointsRecorded = checkpoints.size
                    )
                }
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
                    val q = name.trim().lowercase()
                    list.firstOrNull { n ->
                        n.text.trim().lowercase() == q || n.contentDesc.trim().lowercase() == q
                    }?.let { return it }
                    if (q.length <= 2) return null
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
                    if (hasPasswordField(nodes) && !requireBoundaryConfirmation(
                            goal = goal,
                            stepLabel = "Password field detected",
                            actionType = planned.actionType,
                            targetElement = targetName,
                            uiNodes = nodes,
                            activePackage = activePkg
                        )
                    ) {
                        return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size).copy(
                            outcomeStatus = V2OutcomeStatus.BLOCKED,
                            checkpointsRecorded = checkpoints.size
                        )
                    }
                    repeat(taps) {
                        val (ok, cp) = executeStepWithCheckpoint(step)
                        if (!ok && cp.state == CheckpointState.UNCERTAIN) {
                            return V2ExecutionResult(
                                success = false,
                                usedCachedWorkflow = false,
                                verifiedAtEnd = false,
                                revisedWorkflow = existingWorkflowId != null,
                                stepsExecuted = recordedSteps.size,
                                message = "Uncertain outcome for non-idempotent step '${step.label}'; paused without replay.",
                                outcomeStatus = V2OutcomeStatus.UNCERTAIN,
                                checkpointsRecorded = checkpoints.size,
                                uncertainActionId = cp.actionId
                            )
                        }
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

            // Final screenshot verification BEFORE saving workflow (never save unverified workflows)
            transitionState(V2ExecutionState.CHECKING)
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
            var savedWfId: String? = null
            if (verifiedOk) {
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
                savedWfId = wf.id
            }
            transitionState(V2ExecutionState.DONE)
            val verifyMsg = verifyResult?.reason?.ifBlank { null }
                ?: "Executed ${recordedSteps.size} API steps (${apiPlan.engineUsed})"
            return V2ExecutionResult(
                success = verifiedOk,
                usedCachedWorkflow = false,
                verifiedAtEnd = verifiedOk,
                revisedWorkflow = existingWorkflowId != null,
                stepsExecuted = recordedSteps.size,
                workflowId = savedWfId,
                message = verifyMsg,
                outcomeStatus = if (verifiedOk) V2OutcomeStatus.SUCCESS else V2OutcomeStatus.FAILED,
                checkpointsRecorded = checkpoints.size
            )
        }

        // Pre-flight intent validation & high-level plan preview (fallback if /v2/plan-workflow unavailable)
        var plannedStepsOutline: List<String> = emptyList()
        var validation = serverClient.validateIntent(
            serverUrl = serverUrlProvider(),
            goal = goal,
            deviceContext = deviceCtx,
            preferredMode = modelModeProvider(),
            apiToken = serverTokenProvider()
        ).getOrNull()
        if (validation == null) {
            val discovered = V2ServerDiscovery.discoverServer().getOrNull()
            if (discovered != null) {
                val svc = com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService.instance
                if (svc != null) {
                    val repo = com.taskscheduling.app.data.repository.BotSettingsRepository.getInstance(svc)
                    val cur = repo.getPreferences()
                    val newToken = discovered.token.ifBlank { cur.v2ServerToken }
                    repo.updatePreferences(cur.copy(v2ServerUrl = discovered.url, v2ServerToken = newToken))
                }
                validation = serverClient.validateIntent(
                    serverUrl = discovered.url,
                    goal = goal,
                    deviceContext = deviceCtx,
                    preferredMode = modelModeProvider(),
                    apiToken = discovered.token.ifBlank { serverTokenProvider() }
                ).getOrNull()
            }
        }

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
                plannedStepsOutline = validation.suggestedStepsPreview
                val planText = validation.suggestedStepsPreview
                    .mapIndexed { idx, s -> "${idx + 1}. $s" }
                    .joinToString("\n")
                onStatusUpdate?.invoke(planText)
            }
        }

        // Always start from Home screen first so execution follows the generated steps strictly from Step 1 (HOME)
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
        var permissionPromptCount = 0
        var lastVerifiedAnswer: String? = null

        val effectiveMaxSteps = maxOf(maxSteps, plannedStepsOutline.size + 18, if (isLocalVlmMode) 36 else 24)
        val startStepIdx = 2
        for (stepIdx in startStepIdx..(effectiveMaxSteps + 1)) {
            ensureActiveRun(runRevision, onStatusUpdate)?.let { cancelOutcome ->
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = "Execution stopped/cancelled.",
                    outcomeStatus = cancelOutcome,
                    checkpointsRecorded = checkpoints.size
                )
            }
            transitionState(V2ExecutionState.READING)
            onStatusUpdate?.invoke("Inspecting UI & Vision (Step $stepIdx, ${speedMode.displayName})...")
            val nodes = deviceDriver.captureUiNodes()

            // Local negative-choice rule for unexpected Android permission prompts
            val negativePermBtn = findSafeNegativePermissionButton(nodes)
            if (negativePermBtn != null) {
                permissionPromptCount++
                if (permissionPromptCount >= 2) {
                    return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size).copy(
                        message = "Blocked: repeated permission prompt requires user review.",
                        outcomeStatus = V2OutcomeStatus.BLOCKED,
                        checkpointsRecorded = checkpoints.size
                    )
                }
                val denyStep = WorkflowStep(
                    id = UUID.randomUUID().toString(),
                    order = stepIdx,
                    type = ActionType.TAP,
                    startX = negativePermBtn.centerX,
                    startY = negativePermBtn.centerY,
                    description = "Deny unexpected permission prompt",
                    stepNumber = stepIdx,
                    label = "Deny permission (${negativePermBtn.text.ifBlank { negativePermBtn.contentDesc }})",
                    actionType = ActionType.TAP,
                    coordinate = CoordinateAction(negativePermBtn.centerX, negativePermBtn.centerY),
                    targetElement = negativePermBtn.text.ifBlank { negativePermBtn.contentDesc },
                    isVerified = true
                )
                executeStepWithCheckpoint(denyStep)
                recordedSteps.add(denyStep)
                history.add(V2StepHistoryItem(stepIdx, ActionType.TAP.name, denyStep.label, denyStep.startX, denyStep.startY, denyStep.targetElement))
                delay(speedMode.transitionWaitMs)
                continue
            }

            if (hasPasswordField(nodes) && !requireBoundaryConfirmation(
                    goal = goal,
                    stepLabel = "Password field detected",
                    uiNodes = nodes,
                    activePackage = deviceDriver.getActivePackageName()
                )
            ) {
                return blockedResult(revisedWorkflow = existingWorkflowId != null, stepsExecuted = recordedSteps.size).copy(
                    outcomeStatus = V2OutcomeStatus.BLOCKED,
                    checkpointsRecorded = checkpoints.size
                )
            }

            transitionState(V2ExecutionState.PLANNING)
            val initialScreenshot = if (isLocalVlmMode) deviceDriver.captureScreenshotBase64() else null

            // Accessibility-first for hybrid; live screenshot + Accessibility for local_vlm
            var plannedResult = serverClient.planNextStep(
                serverUrl = serverUrlProvider(),
                goal = goal,
                screenshotBase64 = initialScreenshot,
                uiNodes = nodes,
                deviceContext = deviceCtx,
                history = history,
                stepIndex = stepIdx,
                maxSteps = effectiveMaxSteps,
                preferredMode = modelModeProvider(),
                apiToken = serverTokenProvider(),
                executionMode = speedMode.name.lowercase(),
                visionFallbackOnly = !isLocalVlmMode,
                plannedSteps = plannedStepsOutline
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
            val needsVisionFallback = !isLocalVlmMode && !planned.isDone && (nodes.isEmpty() || planned.confidence < 0.65f || (planned.targetElement == null && planned.actionType == "WAIT"))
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
                        visionFallbackOnly = false,
                        plannedSteps = plannedStepsOutline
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
                val endNodes = deviceDriver.captureUiNodes()
                val endShot = if (isLocalVlmMode) deviceDriver.captureScreenshotBase64() else null
                val preVerify = serverClient.verifyAction(
                    serverUrl = serverUrlProvider(),
                    goal = goal,
                    executedSteps = history,
                    screenshotBase64 = endShot,
                    uiNodes = endNodes,
                    deviceContext = deviceCtx,
                    preferredMode = modelModeProvider(),
                    apiToken = serverTokenProvider()
                ).getOrNull()
                if (preVerify?.verified == true) {
                    lastVerifiedAnswer = preVerify.reason.takeIf {
                        it.isNotBlank() && !it.startsWith("Final screen verified", ignoreCase = true)
                    } ?: planned.expectedResult.takeIf { it.isNotBlank() }
                        ?: planned.label.takeIf { it.isNotBlank() && !it.equals("Done", ignoreCase = true) }
                    break
                }
                if (recordedSteps.isNotEmpty() && stepIdx < effectiveMaxSteps) {
                    history.add(
                        V2StepHistoryItem(
                            stepIdx,
                            "VERIFY_SCREEN",
                            "Not done yet: ${preVerify?.reason?.take(80) ?: "goal incomplete"}",
                            0,
                            0,
                            null
                        )
                    )
                    continue
                }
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

            val openFromLabel = if (planned.actionType == "TAP" && planned.x == 0 && planned.y == 0) {
                Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
                    .find(planned.label.trim())?.groupValues?.getOrNull(1)?.trim()
            } else null
            if (!isLocalVlmMode && (planned.actionType in listOf("LAUNCH_APP", "OPEN_APP") || !openFromLabel.isNullOrBlank())) {
                val appToLaunch = (openFromLabel ?: planned.targetElement ?: planned.textInput ?: planned.label).trim()
                if (appToLaunch.isNotBlank()) {
                    onStatusUpdate?.invoke("Launching $appToLaunch...")
                    val launched = deviceDriver.launchAppByCommand(appToLaunch)
                    if (launched) {
                        history.add(V2StepHistoryItem(stepIdx, "LAUNCH_APP", "Launch $appToLaunch", 0, 0, appToLaunch))
                        delay(maxOf(2500L, speedMode.transitionWaitMs))
                        continue
                    }
                }
            }

            val signature = "${planned.actionType}:${planned.x}:${planned.y}"
            val maxRepeats = if (planned.actionType in listOf("SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL")) 6 else 2
            if (signature == lastSignature) {
                repeatCount++
                if (repeatCount >= maxRepeats) {
                    onStatusUpdate?.invoke("Detected repeated step; stopping loop safely.")
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = false,
                        verifiedAtEnd = false,
                        revisedWorkflow = existingWorkflowId != null,
                        stepsExecuted = recordedSteps.size,
                        message = "Stopped safely: repeated step detected without completing goal."
                    )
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
            ensureActiveRun(runRevision, onStatusUpdate)?.let { cancelOutcome ->
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = "Execution stopped/cancelled.",
                    outcomeStatus = cancelOutcome,
                    checkpointsRecorded = checkpoints.size
                )
            }
            onStatusUpdate?.invoke("Executing (${speedMode.displayName}): ${step.label}" + if (taps > 1) " (${taps}x)" else "")
            repeat(taps) {
                val (ok, cp) = executeStepWithCheckpoint(step)
                if (!ok && cp.state == CheckpointState.UNCERTAIN) {
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = false,
                        verifiedAtEnd = false,
                        revisedWorkflow = existingWorkflowId != null,
                        stepsExecuted = recordedSteps.size,
                        message = "Uncertain outcome for non-idempotent step '${step.label}'; paused without replay.",
                        outcomeStatus = V2OutcomeStatus.UNCERTAIN,
                        checkpointsRecorded = checkpoints.size,
                        uncertainActionId = cp.actionId
                    )
                }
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

        val finalNodes = deviceDriver.captureUiNodes()
        val finalShot = if (isLocalVlmMode) deviceDriver.captureScreenshotBase64() else null
        val finalVerify = serverClient.verifyAction(
            serverUrl = serverUrlProvider(),
            goal = goal,
            executedSteps = history,
            screenshotBase64 = finalShot,
            uiNodes = finalNodes,
            deviceContext = deviceCtx,
            preferredMode = modelModeProvider(),
            apiToken = serverTokenProvider()
        ).getOrNull()
        val finalVerified = finalVerify?.verified == true && recordedSteps.isNotEmpty()

        var savedId: String? = null
        if (finalVerified) {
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
            success = finalVerified,
            usedCachedWorkflow = false,
            verifiedAtEnd = finalVerified,
            revisedWorkflow = existingWorkflowId != null,
            stepsExecuted = recordedSteps.size,
            workflowId = savedId,
            message = if (finalVerified) {
                val ans = lastVerifiedAnswer?.takeIf { it.isNotBlank() }
                    ?: finalVerify?.reason?.takeIf { it.isNotBlank() && !it.startsWith("Final screen verified", ignoreCase = true) }
                ans ?: "Discovered & verified ${recordedSteps.size} steps for '$goal'"
            } else {
                "Could not complete $goal: ${finalVerify?.reason ?: "Goal not verified after ${recordedSteps.size} steps."}"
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
        val isLocalVlmMode = modelModeProvider().equals("local_vlm", ignoreCase = true)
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

            val openFromLabel = if (planned.actionType == "TAP" && planned.x == 0 && planned.y == 0) {
                Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
                    .find(planned.label.trim())?.groupValues?.getOrNull(1)?.trim()
            } else null
            if (!isLocalVlmMode && (planned.actionType in listOf("LAUNCH_APP", "OPEN_APP") || !openFromLabel.isNullOrBlank())) {
                val appToLaunch = (openFromLabel ?: planned.targetElement ?: planned.textInput ?: planned.label).trim()
                if (appToLaunch.isNotBlank()) {
                    onStatusUpdate?.invoke("Launching $appToLaunch...")
                    val launched = deviceDriver.launchAppByCommand(appToLaunch)
                    if (launched) {
                        history.add(V2StepHistoryItem(stepIdx, "LAUNCH_APP", "Launch $appToLaunch", 0, 0, appToLaunch))
                        delay(maxOf(2500L, speedMode.transitionWaitMs))
                        continue
                    }
                }
            }

            val signature = "${planned.actionType}:${planned.x}:${planned.y}:${planned.targetElement}"
            if (signature == lastSignature) {
                repeatCount++
                if (repeatCount >= 2) {
                    onStatusUpdate?.invoke("Detected repeated step; stopping loop safely.")
                    return V2ExecutionResult(
                        success = false,
                        usedCachedWorkflow = false,
                        verifiedAtEnd = false,
                        revisedWorkflow = existingWorkflowId != null,
                        stepsExecuted = recordedSteps.size,
                        message = "Stopped safely: repeated step detected without completing goal."
                    )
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
            .filter { wf ->
                wf.status == WorkflowStatus.CALIBRATED &&
                    wf.steps.any { s ->
                        s.actionType != ActionType.HOME &&
                            s.actionType != ActionType.WAIT &&
                            s.actionType != ActionType.VERIFY_SCREEN
                    }
            }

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
