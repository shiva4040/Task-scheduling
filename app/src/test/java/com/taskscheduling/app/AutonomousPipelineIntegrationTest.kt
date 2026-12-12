package com.taskscheduling.app

import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.DeviceContextInfo
import com.taskscheduling.app.v2.V2AutomationOrchestrator
import com.taskscheduling.app.v2.V2DeviceDriver
import com.taskscheduling.app.v2.V2PlanValidator
import com.taskscheduling.app.v2.V2PlanWorkflowResult
import com.taskscheduling.app.v2.V2PlannedStep
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2UiNode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class AutonomousPipelineIntegrationTest {

    @Test
    fun `V2PlanValidator rejects malformed, contradictory, and out-of-bounds plans`() {
        val emptyPlan = V2PlanWorkflowResult("Open Wi-Fi", "Pixel", "slow", false, emptyList(), "local")
        assertFalse(V2PlanValidator.validatePlan(emptyPlan).isValid)

        val badAction = V2PlannedStep(actionType = "FLY_AWAY", x = 0, y = 0)
        assertFalse(V2PlanValidator.validateStep(badAction).isValid)

        val contradictory = V2PlannedStep(actionType = "TAP", x = 0, y = 0, isDone = true)
        assertFalse(V2PlanValidator.validateStep(contradictory).isValid)

        val missingText = V2PlannedStep(actionType = "TEXT_INPUT", x = 0, y = 0, textInput = "  ")
        assertFalse(V2PlanValidator.validateStep(missingText).isValid)

        val outOfBounds = V2PlannedStep(actionType = "TAP", x = 2500, y = 100)
        assertFalse(V2PlanValidator.validateStep(outOfBounds, screenWidth = 1080, screenHeight = 2400).isValid)

        val validStep = V2PlannedStep(actionType = "TAP", x = 500, y = 600, targetElement = "Wi-Fi")
        assertTrue(V2PlanValidator.validateStep(validStep, screenWidth = 1080, screenHeight = 2400).isValid)
    }

    @Test
    fun `V2AutomationOrchestrator resolves semantic coordinates and recovers on transient step failure`() = runBlocking {
        val dir = Files.createTempDirectory("auto_pipeline_test").toFile().apply { deleteOnExit() }
        val repo = WorkflowPersistenceRepository(baseDir = dir)
        val cached = Workflow(
            id = "wf-wifi",
            name = "Open Wi-Fi",
            status = WorkflowStatus.CALIBRATED,
            deviceProfile = DeviceProfile("Samsung", "SM_X115", "14", 34, 800, 1340),
            steps = listOf(
                WorkflowStep(
                    id = "s1",
                    order = 0,
                    type = ActionType.TAP,
                    startX = 100,
                    startY = 100,
                    actionType = ActionType.TAP,
                    label = "Tap Wi-Fi",
                    targetElement = "Wi-Fi"
                )
            )
        )
        repo.saveWorkflow(cached)

        var attempts = 0
        val executedCoords = mutableListOf<Pair<Int, Int>>()
        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> = listOf(
                V2UiNode(text = "Wi-Fi", clickable = true, centerX = 420, centerY = 680)
            )
            override fun collectDeviceContext(): DeviceContextInfo =
                DeviceContextInfo("Samsung", "SM_X115", "OneUI", "14", 34, 800, 1340, 1.5f, "PORTRAIT")
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                attempts++
                executedCoords.add(step.startX to step.startY)
                return attempts >= 2 // fail once, succeed on bounded retry
            }
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        val orchestrator = V2AutomationOrchestrator(
            persistenceRepository = repo,
            serverClient = V2ServerClient(),
            deviceDriver = driver,
            serverUrlProvider = { "http://127.0.0.1:1" },
            aiAgentEnabledProvider = { false },
            confirmationProvider = { true }
        )

        val result = orchestrator.executeGoal("Open Wi-Fi")
        assertTrue(result.success)
        assertEquals(2, attempts)
        // Semantic resolver updated (100,100) -> live node center (420,680)
        assertEquals(420 to 680, executedCoords.first())
    }
}
