package com.taskscheduling.app

import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.CoordinateAction
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.ExecutionSpeedMode
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.DeviceContextInfo
import com.taskscheduling.app.v2.V2AutomationOrchestrator
import com.taskscheduling.app.v2.V2DeviceDriver
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2UiNode
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

class V2OrchestratorTest {

    private class FakeDeviceDriver : V2DeviceDriver {
        val executedSteps = mutableListOf<WorkflowStep>()
        var homeCalled = 0

        override suspend fun captureScreenshotBase64(): String = "ZmFrZQ=="

        override fun captureUiNodes(): List<V2UiNode> = listOf(
            V2UiNode(
                text = "Settings",
                contentDesc = "Settings",
                clickable = true,
                bounds = listOf(100, 200, 300, 400),
                centerX = 200,
                centerY = 300
            )
        )

        override fun collectDeviceContext(): DeviceContextInfo = DeviceContextInfo(
            manufacturer = "Samsung",
            model = "Galaxy S24",
            uiSkin = "OneUI",
            androidVersion = "14",
            apiLevel = 34,
            screenWidth = 1080,
            screenHeight = 2340,
            density = 3.0f,
            orientation = "PORTRAIT"
        )

        override suspend fun executeStep(step: WorkflowStep): Boolean {
            executedSteps.add(step)
            return true
        }

        override suspend fun performHome(): Boolean {
            homeCalled++
            return true
        }

        override suspend fun performBack(): Boolean = true
    }

    private fun startStubHttpServer(handler: (String) -> String): Pair<ServerSocket, Thread> {
        val serverSocket = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            while (!serverSocket.isClosed) {
                try {
                    val socket = serverSocket.accept()
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: ""
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.lowercase().startsWith("content-length:")) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val r = reader.read(buf, read, contentLength - read)
                                if (r <= 0) break
                                read += r
                            }
                        }
                        val path = requestLine.split(" ").getOrNull(1) ?: "/"
                        val bodyBytes = handler(path).toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bodyBytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                        )
                        out.write(bodyBytes)
                        out.flush()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
        return serverSocket to worker
    }

    private fun createTempRepo(): WorkflowPersistenceRepository {
        val dir: File = Files.createTempDirectory("v2_orch_test").toFile()
        dir.deleteOnExit()
        return WorkflowPersistenceRepository(baseDir = dir)
    }

    @Test
    fun `cache-first replay runs recorded steps offline without hitting AI planner`() = runBlocking {
        val repo = createTempRepo()
        val cachedWf = Workflow(
            id = "wf-wallpaper",
            name = "Change my wallpaper",
            status = WorkflowStatus.CALIBRATED,
            deviceProfile = DeviceProfile("Samsung", "S24", "14", 34, 1080, 2340, 3f),
            steps = listOf(
                WorkflowStep("s1", 1, "Open Settings", ActionType.TAP, CoordinateAction(200, 300)),
                WorkflowStep("s2", 2, "Tap Wallpaper", ActionType.TAP, CoordinateAction(400, 600))
            ),
            schemaVersion = 2
        )
        repo.saveWorkflow(cachedWf)

        val driver = FakeDeviceDriver()
        val orchestrator = V2AutomationOrchestrator(
            persistenceRepository = repo,
            serverClient = V2ServerClient(),
            deviceDriver = driver,
            serverUrlProvider = { "http://127.0.0.1:9" },
            aiAgentEnabledProvider = { false }
        )

        val result = orchestrator.executeGoal("Change my wallpaper")
        assertTrue(result.success)
        assertTrue(result.usedCachedWorkflow)
        assertEquals(2, result.stepsExecuted)
        assertEquals(2, driver.executedSteps.size)
    }

    @Test
    fun `first-time AI discovery loop plans steps, executes them, returns Home, and saves workflow`() = runBlocking {
        val repo = createTempRepo()
        var planCalls = 0
        val (server, _) = startStubHttpServer { path ->
            if (path.contains("plan-workflow")) {
                "{}"
            } else if (path.contains("validate-intent")) {
                JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                    put("understood_intent", "Change my wallpaper")
                }.toString()
            } else {
                planCalls++
                if (planCalls == 1) {
                    JSONObject().apply {
                        put("action_type", "TAP")
                        put("x", 200)
                        put("y", 300)
                        put("label", "Tap Settings")
                        put("target_element", "Settings")
                        put("is_done", false)
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("action_type", "DONE")
                        put("x", 0)
                        put("y", 0)
                        put("label", "Done")
                        put("is_done", true)
                    }.toString()
                }
            }
        }

        try {
            val driver = FakeDeviceDriver()
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:${server.localPort}" },
                aiAgentEnabledProvider = { true },
                confirmationProvider = { true }
            )

            val result = orchestrator.executeGoal("Change my wallpaper")
            assertTrue(result.success)
            assertFalse(result.usedCachedWorkflow)
            assertEquals(2, result.stepsExecuted)
            assertEquals(1, driver.homeCalled)

            val saved = repo.getAllWorkflows()
            assertEquals(1, saved.size)
            assertEquals(WorkflowStatus.CALIBRATED, saved[0].status)
            assertEquals(2, saved[0].schemaVersion)
        } finally {
            server.close()
        }
    }

    @Test
    fun `end-of-action verification triggers auto-revision when screen is wrong`() = runBlocking {
        val repo = createTempRepo()
        repo.saveWorkflow(
            Workflow(
                id = "wf-1",
                name = "Change my wallpaper",
                status = WorkflowStatus.CALIBRATED,
                steps = listOf(WorkflowStep("s1", 1, "Old Tap", ActionType.TAP, CoordinateAction(10, 10))),
                schemaVersion = 2
            )
        )

        var verifyCalls = 0
        var planCalls = 0
        val (server, _) = startStubHttpServer { path ->
            if (path.contains("plan-workflow")) {
                "{}"
            } else if (path.contains("validate-intent")) {
                JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                    put("understood_intent", "Change my wallpaper")
                }.toString()
            } else if (path.contains("plan-workflow")) {
                "{}"
            } else if (path.contains("verify-action")) {
                verifyCalls++
                JSONObject().apply {
                    put("verified", verifyCalls > 1)
                    put("should_revise", verifyCalls == 1)
                    put("reason", if (verifyCalls == 1) "Wrong screen opened" else "Revision verified")
                }.toString()
            } else {
                planCalls++
                if (planCalls == 1) {
                    JSONObject().apply {
                        put("action_type", "TAP")
                        put("x", 250)
                        put("y", 350)
                        put("label", "Updated Settings Tap")
                        put("is_done", false)
                    }.toString()
                } else {
                    JSONObject().apply {
                        put("action_type", "DONE")
                        put("is_done", true)
                    }.toString()
                }
            }
        }

        try {
            val driver = FakeDeviceDriver()
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:${server.localPort}" },
                aiAgentEnabledProvider = { true },
                confirmationProvider = { true }
            )

            val result = orchestrator.executeGoal("Change my wallpaper")
            assertTrue(result.success)
            assertTrue(result.revisedWorkflow)
            assertTrue(verifyCalls >= 2)
            val updated = repo.getWorkflow("wf-1")!!
            assertEquals("HOME", updated.steps[0].actionType.name)
            assertEquals(250, updated.steps[1].startX)
            assertEquals(350, updated.steps[1].startY)
        } finally {
            server.close()
        }
    }

    @Test
    fun `accessibility-first avoids unnecessary screenshots and uses vision fallback only when needed`() = runBlocking {
        val repo = createTempRepo()
        var screenshotCaptures = 0
        var planCalls = 0

        val driver = object : V2DeviceDriver {
            val executedSteps = mutableListOf<WorkflowStep>()
            override suspend fun captureScreenshotBase64(): String {
                screenshotCaptures++
                return "ZmFrZQ=="
            }
            override fun captureUiNodes(): List<V2UiNode> =
                if (planCalls == 0) listOf(V2UiNode(text = "About tablet", clickable = true, centerX = 240, centerY = 800))
                else emptyList()
            override fun collectDeviceContext(): DeviceContextInfo = DeviceContextInfo("Samsung", "Galaxy Tab A9", "OneUI", "14", 34, 800, 1340, 1.5f, "PORTRAIT")
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                executedSteps.add(step)
                return true
            }
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        val (server, _) = startStubHttpServer { path ->
            when {
                path.endsWith("/validate-intent") -> JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                    put("understood_intent", "Enable Developer Options")
                }.toString()
                path.endsWith("/plan-step") -> {
                    planCalls++
                    when (planCalls) {
                        1 -> JSONObject().apply {
                            put("action_type", "TAP")
                            put("x", 240)
                            put("y", 800)
                            put("target_element", "About tablet")
                            put("confidence", 0.92)
                            put("is_done", false)
                        }.toString()
                        2 -> JSONObject().apply {
                            put("action_type", "WAIT")
                            put("confidence", 0.40)
                            put("is_done", false)
                        }.toString()
                        3 -> JSONObject().apply {
                            put("action_type", "TAP")
                            put("x", 300)
                            put("y", 500)
                            put("target_element", "Build number")
                            put("gesture_parameters", JSONObject().apply { put("tap_count", 7) })
                            put("confidence", 0.88)
                            put("is_done", false)
                        }.toString()
                        else -> JSONObject().apply {
                            put("action_type", "DONE")
                            put("is_done", true)
                        }.toString()
                    }
                }
                else -> "{}"
            }
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:${server.localPort}" },
                executionSpeedModeProvider = { ExecutionSpeedMode.FAST }
            )
            val result = orchestrator.executeGoal("Enable Developer Options")
            assertTrue(result.success)
            // Only step 3 (low-confidence / empty nodes) should trigger screenshot capture!
            assertEquals(1, screenshotCaptures)
            // Build number should have been tapped 7 times + 1 initial TAP = 8 executions
            assertEquals(8, driver.executedSteps.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun `default execution speed mode is SLOW with smooth gesture timing`() {
        assertEquals(ExecutionSpeedMode.SLOW, com.taskscheduling.app.domain.model.BotPreferences().executionSpeedMode)
        assertTrue(ExecutionSpeedMode.SLOW.stepDelayMs >= 1500L)
        assertTrue(ExecutionSpeedMode.SLOW.swipeDurationMs >= 700L)
        assertTrue(ExecutionSpeedMode.FAST.stepDelayMs < ExecutionSpeedMode.NORMAL.stepDelayMs)
        assertTrue(ExecutionSpeedMode.NORMAL.stepDelayMs < ExecutionSpeedMode.SLOW.stepDelayMs)
    }

    @Test
    fun `delete prefix command removes specific stored workflow`() = runBlocking {
        val repo = createTempRepo()
        repo.saveWorkflow(
            Workflow(
                id = "wf-del-1",
                name = "Change My Wallpaper",
                status = WorkflowStatus.CALIBRATED,
                steps = listOf(WorkflowStep(id = "s1", order = 1, type = ActionType.HOME, label = "Home"))
            )
        )
        repo.saveWorkflow(
            Workflow(
                id = "wf-keep-2",
                name = "Turn on Multi Window setting",
                status = WorkflowStatus.CALIBRATED,
                steps = listOf(WorkflowStep(id = "s2", order = 1, type = ActionType.HOME, label = "Home"))
            )
        )

        val controller = com.taskscheduling.app.assistant.OfflineAssistantController(
            commandResolver = com.taskscheduling.app.assistant.LocalCommandResolver(),
            workflowResolver = com.taskscheduling.app.assistant.LocalWorkflowResolver(repo),
            automationEngine = com.taskscheduling.app.automation.mock.MockAutomationEngine(),
            actionExecutor = object : com.taskscheduling.app.assistant.AssistantActionExecutor {
                override suspend fun executeAction(
                    intent: com.taskscheduling.app.assistant.CommandIntent,
                    currentProfile: DeviceProfile
                ) = com.taskscheduling.app.assistant.ActionResult.Success()
            },
            persistenceRepository = repo,
            deviceProfileProvider = { DeviceProfile("Samsung", "Galaxy Tab A9", "14", 34, 800, 1340) },
            coroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        )

        controller.processCommand("delete Change My Wallpaper")
        kotlinx.coroutines.delay(200L)

        assertEquals(null, repo.getWorkflow("wf-del-1"))
        assertTrue(repo.getWorkflow("wf-keep-2") != null)
    }

    @Test
    fun `hardcoded home first, command app launch, skip already open app, and open setting command`() = runBlocking {
        assertEquals(
            com.taskscheduling.app.assistant.CommandIntent.OPEN_SETTINGS,
            com.taskscheduling.app.assistant.LocalCommandResolver().resolve("open setting")
        )

        val repo = createTempRepo()
        val statusUpdates = mutableListOf<String>()
        var homeCount = 0
        val launchedApps = mutableListOf<String>()
        val executedSteps = mutableListOf<WorkflowStep>()

        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> = listOf(
                V2UiNode(text = "About tablet", clickable = true, centerX = 240, centerY = 800)
            )
            override fun collectDeviceContext(): DeviceContextInfo = DeviceContextInfo("Samsung", "Galaxy Tab A9", "OneUI", "14", 34, 800, 1340, 1.5f, "PORTRAIT")
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                executedSteps.add(step)
                return true
            }
            override suspend fun performHome(): Boolean {
                homeCount++
                return true
            }
            override suspend fun performBack(): Boolean = true
            override fun launchAppByCommand(appName: String): Boolean {
                launchedApps.add(appName)
                return true
            }
            override fun getActivePackageName(): String? =
                if (launchedApps.isNotEmpty()) "com.android.settings" else "com.sec.android.app.launcher"
        }

        val (server, _) = startStubHttpServer { path ->
            if (path.contains("plan-workflow")) {
                JSONObject().apply {
                    put("goal", "Enable Developer Options")
                    put("device", "Samsung Galaxy Tab A9")
                    put("execution_mode", "fast")
                    put("engine_used", "online_gemini:gemini-3.5-flash-lite")
                    put("steps", org.json.JSONArray().apply {
                        put(JSONObject().apply {
                            put("step_number", 1)
                            put("expected_screen", "Home Screen")
                            put("target_ui_element", "Settings")
                            put("action_type", "TAP")
                            put("gesture_type", "TAP")
                            put("expected_result", "Open Settings")
                        })
                        put(JSONObject().apply {
                            put("step_number", 2)
                            put("expected_screen", "Settings")
                            put("target_ui_element", "Settings")
                            put("action_type", "TAP")
                            put("gesture_type", "TAP")
                            put("expected_result", "Duplicate open Settings should skip")
                        })
                        put(JSONObject().apply {
                            put("step_number", 3)
                            put("expected_screen", "Settings")
                            put("target_ui_element", "About tablet")
                            put("action_type", "TAP")
                            put("gesture_type", "TAP")
                            put("expected_result", "Open About tablet")
                        })
                    })
                }.toString()
            } else {
                "{}"
            }
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:${server.localPort}" },
                executionSpeedModeProvider = { ExecutionSpeedMode.FAST }
            )
            val result = orchestrator.executeGoal("Enable Developer Options") { msg ->
                statusUpdates.add(msg)
            }
            assertTrue(result.success)
            assertEquals(1, homeCount)
            assertEquals(listOf("Settings"), launchedApps) // opened once via command, skipped duplicate!
            assertEquals(1, executedSteps.size) // only "About tablet" executed via UI
            assertTrue(statusUpdates.first().contains("1. [TAP] Settings"))
        } finally {
            server.close()
        }
    }
}
