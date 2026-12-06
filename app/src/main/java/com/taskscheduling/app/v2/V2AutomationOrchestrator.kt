package com.taskscheduling.app.v2

import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.CoordinateAction
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.domain.model.WorkflowStep
import kotlinx.coroutines.delay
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
}

class AccessibilityV2DeviceDriver(
    private val service: TaskSchedulingAccessibilityService
) : V2DeviceDriver {

    override suspend fun captureScreenshotBase64(): String? = service.takeScreenshotBase64()

    override fun captureUiNodes(): List<V2UiNode> = service.captureUiNodes()

    override fun collectDeviceContext(): DeviceContextInfo = DeviceContextProvider.collect(service)

    override suspend fun executeStep(step: WorkflowStep): Boolean {
        return when (step.actionType) {
            ActionType.HOME -> service.performHome()
            ActionType.BACK -> service.performBack()
            ActionType.WAIT -> {
                delay(step.waitDurationMs.coerceAtLeast(100L))
                true
            }
            ActionType.SWIPE, ActionType.DRAG -> {
                val ex = step.endX ?: step.startX
                val ey = step.endY ?: step.startY
                service.performSwipe(step.startX, step.startY, ex, ey, step.durationMs.coerceAtLeast(150L))
            }
            ActionType.LONG_PRESS -> service.performLongPress(step.startX, step.startY, step.durationMs.coerceAtLeast(700L))
            else -> service.performTap(step.startX, step.startY, step.durationMs.coerceAtLeast(80L))
        }
    }

    override suspend fun performHome(): Boolean = service.performHome()

    override suspend fun performBack(): Boolean = service.performBack()
}

data class V2ExecutionResult(
    val success: Boolean,
    val usedCachedWorkflow: Boolean,
    val verifiedAtEnd: Boolean,
    val revisedWorkflow: Boolean,
    val stepsExecuted: Int,
    val workflowId: String? = null,
    val message: String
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
    private val aiAgentEnabledProvider: () -> Boolean = { true }
) {

    suspend fun executeGoal(
        goal: String,
        maxSteps: Int = 10,
        onStatusUpdate: ((String) -> Unit)? = null
    ): V2ExecutionResult {
        val cached = findMatchingCachedWorkflow(goal)

        // Fast Path: Replay locally recorded steps immediately (works offline too!)
        if (cached != null && cached.steps.isNotEmpty()) {
            onStatusUpdate?.invoke("Running recorded '${cached.name}' (${cached.steps.size} steps)...")
            var executed = 0
            for (step in cached.steps) {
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

        // Pre-flight intent validation & high-level plan preview (shown in chat before execution)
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
                onStatusUpdate?.invoke("Planned Steps:\n$planText")
            }
        }

        // Always start from Home screen before performing any discovered action
        onStatusUpdate?.invoke("Going to Home screen...")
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
            onStatusUpdate?.invoke("Analyzing screen (Step $stepIdx)...")
            val screenshot = deviceDriver.captureScreenshotBase64()
            val nodes = deviceDriver.captureUiNodes()

            val plannedResult = serverClient.planNextStep(
                serverUrl = serverUrlProvider(),
                goal = goal,
                screenshotBase64 = screenshot,
                uiNodes = nodes,
                deviceContext = deviceCtx,
                history = history,
                stepIndex = stepIdx,
                maxSteps = maxSteps,
                preferredMode = modelModeProvider(),
                apiToken = serverTokenProvider()
            )

            val planned = plannedResult.getOrElse { err ->
                return V2ExecutionResult(
                    success = false,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = false,
                    revisedWorkflow = existingWorkflowId != null,
                    stepsExecuted = recordedSteps.size,
                    message = "Server unreachable: ${err.message}"
                )
            }

            if (planned.isDone || planned.actionType == "DONE") {
                break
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
            val step = WorkflowStep(
                id = UUID.randomUUID().toString(),
                order = stepIdx,
                type = actionType,
                startX = planned.x,
                startY = planned.y,
                endX = planned.endX,
                endY = planned.endY,
                duration = planned.durationMs,
                waitAfter = planned.waitAfterMs,
                description = planned.label.ifBlank { planned.explanation },
                stepNumber = stepIdx,
                label = planned.label.ifBlank { "${actionType.label} Step $stepIdx" },
                actionType = actionType,
                coordinate = CoordinateAction(planned.x, planned.y, planned.endX, planned.endY),
                durationMs = planned.durationMs,
                explanation = planned.explanation,
                targetElement = planned.targetElement,
                textInput = planned.textInput,
                waitDurationMs = planned.waitAfterMs,
                isVerified = true
            )

            onStatusUpdate?.invoke("Executing: ${step.label}")
            deviceDriver.executeStep(step)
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
            delay(planned.waitAfterMs.coerceIn(250L, 2000L))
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

    fun findMatchingCachedWorkflow(goal: String): Workflow? {
        val normGoal = normalize(goal)
        if (normGoal.isBlank()) return null
        val all = persistenceRepository.getAllWorkflows()
            .filter { it.status == WorkflowStatus.CALIBRATED && it.steps.isNotEmpty() }

        // Exact normalized name match first, then substring/keyword overlap
        return all.firstOrNull { normalize(it.name) == normGoal }
            ?: all.firstOrNull {
                val n = normalize(it.name)
                n.isNotBlank() && (normGoal.contains(n) || n.contains(normGoal))
            }
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun mapActionType(raw: String): ActionType = when (raw.uppercase()) {
        "TAP" -> ActionType.TAP
        "LONG_PRESS" -> ActionType.LONG_PRESS
        "SWIPE" -> ActionType.SWIPE
        "DRAG" -> ActionType.DRAG
        "HOME" -> ActionType.HOME
        "BACK" -> ActionType.BACK
        "TEXT_INPUT" -> ActionType.TEXT_INPUT
        "WAIT" -> ActionType.WAIT
        else -> ActionType.TAP
    }
}
