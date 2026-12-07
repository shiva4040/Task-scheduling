package com.taskscheduling.app

import com.taskscheduling.app.assistant.AssistantActionExecutor
import com.taskscheduling.app.assistant.AssistantUiState
import com.taskscheduling.app.assistant.BoundConfirmationApproval
import com.taskscheduling.app.assistant.CommandIntent
import com.taskscheduling.app.assistant.LocalCommandResolver
import com.taskscheduling.app.assistant.LocalWorkflowResolver
import com.taskscheduling.app.assistant.OfflineAssistantController
import com.taskscheduling.app.assistant.PendingAction
import com.taskscheduling.app.assistant.SensitiveActionPolicy
import com.taskscheduling.app.automation.mock.MockAutomationEngine
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.DeviceContextInfo
import com.taskscheduling.app.v2.V2AutomationOrchestrator
import com.taskscheduling.app.v2.V2DeviceDriver
import com.taskscheduling.app.v2.V2ExecutionResult
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2UiNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SecurityConfirmationGateTest {

    private class FakeV2DeviceDriver(
        var activePackage: String = "com.android.launcher3",
        var uiNodes: List<V2UiNode> = emptyList()
    ) : V2DeviceDriver {
        val executedSteps = mutableListOf<WorkflowStep>()
        val launchedApps = mutableListOf<String>()
        var homeCount = 0

        override suspend fun captureScreenshotBase64(): String? = null
        override fun captureUiNodes(): List<V2UiNode> = uiNodes
        override fun collectDeviceContext(): DeviceContextInfo =
            DeviceContextInfo("Google", "Pixel 8", "AOSP", "14", 34, 1080, 2400, 2.75f, "PORTRAIT")
        override suspend fun executeStep(step: WorkflowStep): Boolean {
            executedSteps.add(step)
            return true
        }
        override suspend fun performBack(): Boolean = true
        override suspend fun performHome(): Boolean {
            homeCount++
            return true
        }
        override fun launchAppByCommand(appName: String): Boolean {
            launchedApps.add(appName)
            return true
        }
        override fun getActivePackageName(): String? = activePackage
    }

    private fun newController(
        repo: WorkflowPersistenceRepository,
        onV2Execute: (String) -> Unit
    ): OfflineAssistantController {
        return OfflineAssistantController(
            commandResolver = LocalCommandResolver(),
            workflowResolver = LocalWorkflowResolver(repo),
            automationEngine = MockAutomationEngine(),
            actionExecutor = object : AssistantActionExecutor {
                override suspend fun executeAction(
                    intent: CommandIntent,
                    currentProfile: DeviceProfile
                ) = com.taskscheduling.app.assistant.ActionResult.Success()
            },
            persistenceRepository = repo,
            deviceProfileProvider = { DeviceProfile("Samsung", "SM-A156E", "15", 35, 1080, 2340) },
            coroutineScope = CoroutineScope(Dispatchers.Unconfined)
        ).apply {
            v2GoalExecutor = { goal, _ ->
                onV2Execute(goal)
                V2ExecutionResult(
                    success = true,
                    usedCachedWorkflow = false,
                    verifiedAtEnd = true,
                    revisedWorkflow = false,
                    stepsExecuted = 1,
                    message = "Executed $goal"
                )
            }
        }
    }

    @Test
    fun `V2AutomationOrchestrator fails closed when confirmationProvider is null for sensitive goal`() = runBlocking {
        val dir = Files.createTempDirectory("sec_null_provider").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val driver = FakeV2DeviceDriver()
        val cached = Workflow(
            id = "wf-pay",
            name = "Pay 500 via UPI",
            status = WorkflowStatus.CALIBRATED,
            steps = listOf(WorkflowStep(id = "s1", order = 0, type = ActionType.TAP, startX = 100, startY = 200, actionType = ActionType.TAP, label = "Tap Pay"))
        )
        repo.saveWorkflow(cached)

        val orchestrator = V2AutomationOrchestrator(
            persistenceRepository = repo,
            serverClient = V2ServerClient(),
            deviceDriver = driver,
            serverUrlProvider = { "http://127.0.0.1:1" },
            aiAgentEnabledProvider = { false },
            confirmationProvider = null
        )

        val result = orchestrator.executeGoal("Pay 500 via UPI")
        assertFalse(result.success)
        assertEquals(0, driver.executedSteps.size)
        assertTrue(result.message.contains("Blocked", ignoreCase = true))
    }

    @Test
    fun `V2AutomationOrchestrator fails closed when confirmationProvider rejects sensitive action`() = runBlocking {
        val dir = Files.createTempDirectory("sec_reject_provider").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val driver = FakeV2DeviceDriver()
        val cached = Workflow(
            id = "wf-uninstall",
            name = "Uninstall Chrome",
            status = WorkflowStatus.CALIBRATED,
            steps = listOf(WorkflowStep(id = "s1", order = 0, type = ActionType.TAP, startX = 100, startY = 200, actionType = ActionType.TAP, label = "Tap Uninstall"))
        )
        repo.saveWorkflow(cached)

        var prompted = 0
        val orchestrator = V2AutomationOrchestrator(
            persistenceRepository = repo,
            serverClient = V2ServerClient(),
            deviceDriver = driver,
            serverUrlProvider = { "http://127.0.0.1:1" },
            aiAgentEnabledProvider = { false },
            confirmationProvider = {
                prompted++
                false
            }
        )

        val result = orchestrator.executeGoal("Uninstall Chrome")
        assertFalse(result.success)
        assertEquals(1, prompted)
        assertEquals(0, driver.executedSteps.size)
    }

    @Test
    fun `V2AutomationOrchestrator executes non-sensitive cached workflow without prompting`() = runBlocking {
        val dir = Files.createTempDirectory("sec_nonsensitive").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val driver = FakeV2DeviceDriver()
        val cached = Workflow(
            id = "wf-weather",
            name = "Open Weather App",
            status = WorkflowStatus.CALIBRATED,
            steps = listOf(WorkflowStep(id = "s1", order = 0, type = ActionType.TAP, startX = 100, startY = 200, actionType = ActionType.TAP, label = "Open Weather"))
        )
        repo.saveWorkflow(cached)

        var prompted = 0
        val orchestrator = V2AutomationOrchestrator(
            persistenceRepository = repo,
            serverClient = V2ServerClient(),
            deviceDriver = driver,
            serverUrlProvider = { "http://127.0.0.1:1" },
            aiAgentEnabledProvider = { false },
            confirmationProvider = {
                prompted++
                false
            }
        )

        val result = orchestrator.executeGoal("Open Weather App")
        assertTrue(result.success)
        assertEquals(0, prompted)
        assertEquals(1, driver.executedSteps.size)
    }

    @Test
    fun `UnknownCommand enforces confirmation before running sensitive V2 goal and executes only after explicit approval`() = runBlocking {
        val dir = Files.createTempDirectory("sec_unknown_route").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val executed = mutableListOf<String>()
        val controller = newController(repo) { executed.add(it) }

        controller.processCommand("Send WhatsApp message to Mom saying hi")
        delay(30L)
        assertEquals(0, executed.size)
        assertTrue(controller.uiState.value is AssistantUiState.ConfirmationRequired)
        assertTrue(controller.pendingAction is PendingAction.V2GoalAction)

        controller.confirmPendingAction()
        delay(50L)
        assertEquals(1, executed.size)
    }

    @Test
    fun `WorkflowNotFound route enforces confirmation for sensitive goal and blocks on rejection or cancel`() = runBlocking {
        val dir = Files.createTempDirectory("sec_wfnotfound_route").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val executed = mutableListOf<String>()
        val controller = newController(repo) { executed.add(it) }

        // Matches LocalCommandResolver WorkflowNotFound ("run ..." / "start workflow ...")
        controller.processCommand("run pay 500 via upi")
        delay(30L)
        assertEquals(0, executed.size)
        assertTrue(controller.uiState.value is AssistantUiState.ConfirmationRequired)

        controller.cancelPendingAction()
        delay(30L)
        assertEquals(0, executed.size)
        assertEquals(null, controller.pendingAction)

        // Stale YES after cancellation must not execute anything
        controller.processCommand("yes")
        delay(30L)
        assertEquals(0, executed.size)
    }

    @Test
    fun `Non-sensitive UnknownCommand executes without confirmation prompt`() = runBlocking {
        val dir = Files.createTempDirectory("sec_nonsensitive_ctrl").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val executed = mutableListOf<String>()
        val controller = newController(repo) { executed.add(it) }

        controller.processCommand("Open Calculator")
        delay(50L)
        assertEquals(1, executed.size)
    }

    @Test
    fun `Expired confirmation fails closed and cannot execute sensitive action`() = runBlocking {
        val dir = Files.createTempDirectory("sec_expired").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val executed = mutableListOf<String>()
        var fakeNow = 1_000L
        val controller = newController(repo) { executed.add(it) }.apply {
            confirmationTimeoutMs = 5_000L
            clockMs = { fakeNow }
        }

        controller.processCommand("Enable developer options and usb debugging")
        delay(30L)
        assertTrue(controller.uiState.value is AssistantUiState.ConfirmationRequired)

        // Advance clock past timeout
        fakeNow = 10_000L
        controller.confirmPendingAction()
        delay(30L)
        assertEquals(0, executed.size)
        assertTrue(controller.uiState.value is AssistantUiState.Error)
    }

    @Test
    fun `BoundConfirmationApproval is single-use, task-bound, and rejects cancelled or mismatched goals`() {
        val approval = BoundConfirmationApproval(
            taskId = "task-1",
            normalizedGoal = "pay 500 via upi",
            grantedAtMs = 1_000L,
            expiresAtMs = 61_000L
        )
        assertFalse(approval.tryConsume("task-2", "pay 500 via upi", nowMs = 2_000L))
        assertFalse(approval.tryConsume("task-1", "delete all photos", nowMs = 2_000L))
        assertFalse(approval.tryConsume("task-1", "pay 500 via upi", nowMs = 2_000L, isTaskCancelled = true))
        assertFalse(approval.tryConsume("task-1", "pay 500 via upi", nowMs = 70_000L))

        assertTrue(approval.tryConsume("task-1", "pay 500 via upi", nowMs = 2_000L))
        // Single-use: second consume must fail
        assertFalse(approval.tryConsume("task-1", "pay 500 via upi", nowMs = 2_500L))
    }

    @Test
    fun `SensitiveActionPolicy detects secure screen and concrete sensitive step even when goal is benign`() {
        assertTrue(
            SensitiveActionPolicy.isSecureScreenContext(
                packageName = "com.android.packageinstaller",
                screenSummary = "Install unknown app",
                uiTextTokens = listOf("Install", "Cancel")
            )
        )
        assertTrue(
            SensitiveActionPolicy.isSensitiveStep(
                actionType = "TAP",
                label = "Tap Confirm Payment",
                targetElement = "Confirm UPI PIN",
                expectedScreen = "Enter PIN",
                requiresConfirmationFlag = false,
                isSecureScreen = true
            )
        )
    }
}
