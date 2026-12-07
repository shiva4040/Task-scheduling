package com.taskscheduling.app

import com.taskscheduling.app.assistant.AssistantUiState
import com.taskscheduling.app.assistant.LocalCommandResolver
import com.taskscheduling.app.assistant.LocalWorkflowResolver
import com.taskscheduling.app.assistant.OfflineAssistantController
import com.taskscheduling.app.assistant.unified.AssistantEventBus
import com.taskscheduling.app.assistant.unified.AssistantEventType
import com.taskscheduling.app.assistant.unified.AssistantLifecycleState
import com.taskscheduling.app.assistant.unified.AssistantStateMachine
import com.taskscheduling.app.assistant.unified.ConversationManager
import com.taskscheduling.app.assistant.unified.ExecutionObservability
import com.taskscheduling.app.assistant.unified.ExecutionStatus
import com.taskscheduling.app.assistant.unified.IntentCategory
import com.taskscheduling.app.assistant.unified.StructuredExecutionResult
import com.taskscheduling.app.assistant.unified.TwoStageResponseGenerator
import com.taskscheduling.app.assistant.unified.UnifiedIntentRouter
import com.taskscheduling.app.assistant.unified.WorkflowMemoryCompatibility
import com.taskscheduling.app.automation.mock.MockAutomationEngine
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.V2ExecutionResult
import com.taskscheduling.app.v2.V2UiNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UnifiedAssistantPhaseTest {

    @Test
    fun `state machine validates legal transitions and rejects illegal ones`() {
        val sm = AssistantStateMachine()
        sm.beginTask("t1")
        assertTrue(sm.transition(AssistantLifecycleState.UNDERSTANDING, "t1", "start").isSuccess)
        // Illegal: UNDERSTANDING -> SPEAKING directly without RESPONDING/ACKNOWLEDGING
        assertTrue(sm.transition(AssistantLifecycleState.SPEAKING, "t1", "illegal").isFailure)
        // Legal: UNDERSTANDING -> ACKNOWLEDGING -> PLANNING -> EXECUTING -> VERIFYING -> RESPONDING -> IDLE
        assertTrue(sm.transition(AssistantLifecycleState.ACKNOWLEDGING, "t1", "ack").isSuccess)
        assertTrue(sm.transition(AssistantLifecycleState.PLANNING, "t1", "plan").isSuccess)
        assertTrue(sm.transition(AssistantLifecycleState.EXECUTING, "t1", "exec").isSuccess)
        assertTrue(sm.transition(AssistantLifecycleState.VERIFYING, "t1", "verify").isSuccess)
        assertTrue(sm.transition(AssistantLifecycleState.RESPONDING, "t1", "respond").isSuccess)
        assertTrue(sm.transition(AssistantLifecycleState.IDLE, "t1", "done").isSuccess)
        assertTrue(sm.history.size == 7)

        // Stale task rejected when t2 starts
        sm.beginTask("t2")
        assertTrue(sm.transition(AssistantLifecycleState.UNDERSTANDING, "t1", "stale").isFailure)
    }

    @Test
    fun `event bus enforces monotonic sequence numbers and rejects stale tasks`() {
        val bus = AssistantEventBus()
        bus.startNewTask("task-1")
        assertTrue(bus.emit("task-1", AssistantEventType.COMMAND_RECEIVED, sequence = 1L))
        // Duplicate / out-of-order sequence rejected
        assertFalse(bus.emit("task-1", AssistantEventType.INTENT_ROUTED, sequence = 1L))
        assertTrue(bus.emit("task-1", AssistantEventType.INTENT_ROUTED, sequence = 2L))

        // New task invalidates old task events
        bus.startNewTask("task-2")
        assertFalse(bus.emit("task-1", AssistantEventType.COMPLETION_GENERATED, sequence = 3L))
        assertTrue(bus.emit("task-2", AssistantEventType.COMMAND_RECEIVED, sequence = 1L))
    }

    @Test
    fun `intent router handles normal chat, follow-ups, mixed requests, Hinglish, and sensitive actions`() {
        val cm = ConversationManager()
        val router = UnifiedIntentRouter(cm)

        // Normal chat & follow-up
        val chat1 = router.route("What is Python?")
        assertEquals(IntentCategory.NORMAL_CHAT, chat1.intent)
        val chat2 = router.route("Explain it with an example.")
        assertEquals(IntentCategory.NORMAL_CHAT, chat2.intent)
        assertTrue(chat2.chatQuery!!.contains("Python"))

        // Hinglish phone actions
        val h1 = router.route("Settings khol do.")
        assertEquals(IntentCategory.PHONE_ACTION, h1.intent)
        assertEquals("hinglish", h1.language)

        cm.recordUserTurn("Bluetooth on karo.", "t-bt")
        val h2 = router.route("Bluetooth on karo.")
        assertEquals(IntentCategory.PHONE_ACTION, h2.intent)

        // Follow-up resolution ("Ab isko band kar do.")
        val h3 = router.route("Ab isko band kar do.")
        assertEquals(IntentCategory.PHONE_ACTION, h3.intent)
        assertTrue(h3.actionRequest!!.contains("bluetooth", ignoreCase = true))

        // Mixed request
        val mixed = router.route("Open Wi-Fi settings and explain what Wi-Fi does.")
        assertEquals(IntentCategory.MIXED_REQUEST, mixed.intent)
        assertNotNull(mixed.actionRequest)
        assertNotNull(mixed.chatQuery)

        // Sensitive actions always require confirmation
        assertTrue(router.route("Send message to Mom").needsConfirmation)
        assertTrue(router.route("Delete all files").needsConfirmation)
        assertTrue(router.route("Pay 500 via UPI").needsConfirmation)
        assertTrue(router.route("Enable Developer Options").needsConfirmation)

        // Ambiguous pronoun without context triggers clarification
        val freshRouter = UnifiedIntentRouter(ConversationManager())
        val clarify = freshRouter.route("turn it off")
        assertEquals(IntentCategory.CLARIFICATION, clarify.intent)
        assertTrue(clarify.needsClarification)
    }

    @Test
    fun `two-stage response generator enforces single ack, single completion, and truthful failure fallback`() = runBlocking {
        val gen = TwoStageResponseGenerator()
        val intent = UnifiedIntentRouter(ConversationManager()).route("Open Settings")

        val ack1 = gen.generateAcknowledgement("t-100", "Open Settings", intent)
        val ack2 = gen.generateAcknowledgement("t-100", "Open Settings", intent)
        assertNotNull(ack1)
        assertNull(ack2) // duplicate prevented

        val failRes = StructuredExecutionResult(
            taskId = "t-100",
            status = ExecutionStatus.FAILED,
            goal = "Open Settings",
            stepsTaken = 1,
            failureReason = "Element not found"
        )
        val comp1 = gen.generateCompletion(failRes, "en")
        val comp2 = gen.generateCompletion(failRes, "en")
        assertNotNull(comp1)
        assertNull(comp2) // duplicate prevented
        assertTrue(comp1!!.contains("Could not complete") && comp1.contains("Element not found"))
    }

    @Test
    fun `unified controller separates normal chat from automation and runs two-stage pipeline`() = runBlocking {
        val dir = Files.createTempDirectory("unified_ctrl_test").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        var automationCalls = 0

        val controller = OfflineAssistantController(
            commandResolver = LocalCommandResolver(),
            workflowResolver = LocalWorkflowResolver(repo),
            automationEngine = MockAutomationEngine(),
            actionExecutor = object : com.taskscheduling.app.assistant.AssistantActionExecutor {
                override suspend fun executeAction(
                    intent: com.taskscheduling.app.assistant.CommandIntent,
                    currentProfile: DeviceProfile
                ) = com.taskscheduling.app.assistant.ActionResult.Success()
            },
            persistenceRepository = repo,
            deviceProfileProvider = { DeviceProfile("Samsung", "SM-A156E", "15", 35, 1080, 2340) },
            coroutineScope = CoroutineScope(Dispatchers.Unconfined)
        ).apply {
            unifiedChatResponder = { q, _ -> Result.success("Python is a programming language. ($q)") }
            v2GoalExecutor = { goal, onStep ->
                automationCalls++
                onStep("Step 1: Executed $goal")
                V2ExecutionResult(
                    success = true,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = true,
                    revisedWorkflow = false,
                    stepsExecuted = 1,
                    message = "Verified $goal"
                )
            }
        }

        // 1. Normal chat must NOT invoke automation
        controller.processCommand("What is Python?")
        delay(50L)
        assertEquals(0, automationCalls)
        assertTrue(controller.chatMessages.value.any { it.text.contains("Python is a programming language") })

        // 2. Hinglish phone action invokes two-stage pipeline
        controller.processCommand("Bluetooth on karo")
        delay(50L)
        assertEquals(1, automationCalls)
        assertEquals(AssistantLifecycleState.IDLE, controller.stateMachine.state.value)
        assertNotNull(controller.observability.getTrace(controller.activeTaskId!!))
    }

    @Test
    fun `workflow memory checks compatibility and detects stale selectors`() {
        val deviceA15 = DeviceProfile("Samsung", "SM-A156E", "15", 35, 1080, 2340)
        val deviceOther = DeviceProfile("Google", "Pixel 8", "14", 34, 1080, 2400)
        val wf = Workflow(
            id = "wf-compat",
            name = "Open Bluetooth",
            deviceProfile = deviceA15,
            steps = listOf(
                WorkflowStep(id = "s1", order = 1, type = ActionType.TAP, targetElement = "Bluetooth", startX = 100, startY = 200)
            )
        )

        assertTrue(WorkflowMemoryCompatibility.checkCompatibility(wf, deviceA15).compatible)
        assertFalse(WorkflowMemoryCompatibility.checkCompatibility(wf, deviceOther).compatible)

        // Semantic resolution updates coordinates from live tree; missing selector returns null (stale)
        val resolved = WorkflowMemoryCompatibility.resolveStepSemantically(
            wf.steps[0],
            listOf(V2UiNode(text = "Bluetooth", centerX = 450, centerY = 720))
        )
        assertNotNull(resolved)
        assertEquals(450, resolved!!.startX)
        assertEquals(720, resolved.startY)

        val stale = WorkflowMemoryCompatibility.resolveStepSemantically(
            wf.steps[0],
            listOf(V2UiNode(text = "Wi-Fi", centerX = 450, centerY = 600))
        )
        assertNull(stale)
    }
}
