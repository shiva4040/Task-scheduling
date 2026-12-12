package com.taskscheduling.app

import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.ActionType
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.CheckpointState
import com.taskscheduling.app.v2.DeviceContextInfo
import com.taskscheduling.app.v2.V2AutomationOrchestrator
import com.taskscheduling.app.v2.V2DeviceDriver
import com.taskscheduling.app.v2.V2OutcomeStatus
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2UiNode
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread

class ArchitectureUpgradeRegressionTest {

    private fun createTempRepo(): WorkflowPersistenceRepository {
        val dir: File = Files.createTempDirectory("arch_upgrade_test").toFile()
        dir.deleteOnExit()
        return WorkflowPersistenceRepository(dir)
    }

    private fun startStubServer(handler: (String) -> String): Pair<ServerSocket, Int> {
        val serverSocket = ServerSocket(0)
        thread(isDaemon = true) {
            while (!serverSocket.isClosed) {
                try {
                    serverSocket.accept().use { s ->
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
                                if (r < 0) break
                                read += r
                            }
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val json = handler(path).toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(json)
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }
        return serverSocket to serverSocket.localPort
    }

    private fun defaultCtx() = DeviceContextInfo(
        manufacturer = "Samsung",
        model = "SM-X115",
        uiSkin = "OneUI",
        androidVersion = "16",
        apiLevel = 36,
        screenWidth = 800,
        screenHeight = 1340,
        density = 1.5f,
        orientation = "PORTRAIT"
    )

    @Test
    fun `non-idempotent TEXT_INPUT failure records UNCERTAIN checkpoint and never replays`() = runBlocking {
        val repo = createTempRepo()
        var executeCalls = 0
        val (server, port) = startStubServer { path ->
            when {
                path.contains("validate-intent") -> JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                }.toString()
                path.contains("plan-workflow") -> "{}"
                else -> JSONObject().apply {
                    put("step_number", 2)
                    put("action_type", "TEXT_INPUT")
                    put("target_ui_element", "Message box")
                    put("text_input", "Hello")
                    put("x", 300)
                    put("y", 700)
                    put("label", "Type Hello")
                    put("is_done", false)
                }.toString()
            }
        }
        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> =
                listOf(V2UiNode(text = "Message box", clickable = true, centerX = 300, centerY = 700))
            override fun collectDeviceContext(): DeviceContextInfo = defaultCtx()
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                if (step.actionType == ActionType.TEXT_INPUT) {
                    executeCalls++
                    return false
                }
                return true
            }
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:$port" },
                aiAgentEnabledProvider = { true },
                confirmationProvider = { true }
            )
            val result = orchestrator.executeGoal("Type Hello in notes")
            assertFalse(result.success)
            assertEquals(V2OutcomeStatus.UNCERTAIN, result.outcomeStatus)
            assertNotNull(result.uncertainActionId)
            assertEquals(1, executeCalls)
            assertTrue(orchestrator.checkpoints.any { it.state == CheckpointState.UNCERTAIN && it.nonIdempotent })
        } finally {
            server.close()
        }
    }

    @Test
    fun `unexpected permission prompt uses negative-choice first then blocks if repeated`() = runBlocking {
        val repo = createTempRepo()
        val tappedLabels = mutableListOf<String>()
        val (server, port) = startStubServer { path ->
            when {
                path.contains("validate-intent") -> JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                }.toString()
                else -> "{}"
            }
        }
        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> = listOf(
                V2UiNode(text = "Allow", clickable = true, centerX = 500, centerY = 900),
                V2UiNode(text = "Don't allow", clickable = true, centerX = 250, centerY = 900)
            )
            override fun collectDeviceContext(): DeviceContextInfo = defaultCtx()
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                tappedLabels.add(step.targetElement.orEmpty())
                return true
            }
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:$port" },
                aiAgentEnabledProvider = { true }
            )
            val result = orchestrator.executeGoal("Open Settings")
            assertFalse(result.success)
            assertEquals(V2OutcomeStatus.BLOCKED, result.outcomeStatus)
            assertEquals(listOf("Don't allow"), tappedLabels)
        } finally {
            server.close()
        }
    }

    @Test
    fun `password field blocks execution when confirmationProvider rejects`() = runBlocking {
        val repo = createTempRepo()
        var stepsDispatched = 0
        val (server, port) = startStubServer { path ->
            when {
                path.contains("validate-intent") -> JSONObject().apply {
                    put("valid", true)
                    put("can_handle", true)
                }.toString()
                else -> "{}"
            }
        }
        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> = listOf(
                V2UiNode(text = "Enter password", resourceId = "com.app:id/password", clickable = true, centerX = 400, centerY = 600)
            )
            override fun collectDeviceContext(): DeviceContextInfo = defaultCtx()
            override suspend fun executeStep(step: WorkflowStep): Boolean {
                stepsDispatched++
                return true
            }
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:$port" },
                aiAgentEnabledProvider = { true },
                confirmationProvider = { false }
            )
            val result = orchestrator.executeGoal("Open Instagram")
            assertFalse(result.success)
            assertEquals(V2OutcomeStatus.BLOCKED, result.outcomeStatus)
            assertEquals(0, stepsDispatched)
        } finally {
            server.close()
        }
    }

    @Test
    fun `unverified API plan is never persisted to WorkflowPersistenceRepository`() = runBlocking {
        val repo = createTempRepo()
        val (server, port) = startStubServer { path ->
            when {
                path.contains("plan-workflow") -> JSONObject().apply {
                    put("engine_used", "stub")
                    put("steps", JSONArray().put(JSONObject().apply {
                        put("step_number", 1)
                        put("action_type", "TAP")
                        put("gesture_type", "TAP")
                        put("target_ui_element", "Display")
                        put("expected_screen", "Settings")
                        put("x", 200)
                        put("y", 400)
                        put("label", "Tap Display")
                    }))
                }.toString()
                path.contains("verify-action") -> JSONObject().apply {
                    put("verified", false)
                    put("should_revise", false)
                    put("reason", "Display screen did not open")
                }.toString()
                else -> "{}"
            }
        }
        val driver = object : V2DeviceDriver {
            override suspend fun captureScreenshotBase64(): String? = null
            override fun captureUiNodes(): List<V2UiNode> = listOf(
                V2UiNode(text = "Display", clickable = true, centerX = 200, centerY = 400)
            )
            override fun collectDeviceContext(): DeviceContextInfo = defaultCtx()
            override suspend fun executeStep(step: WorkflowStep): Boolean = true
            override suspend fun performHome(): Boolean = true
            override suspend fun performBack(): Boolean = true
        }

        try {
            val orchestrator = V2AutomationOrchestrator(
                persistenceRepository = repo,
                serverClient = V2ServerClient(),
                deviceDriver = driver,
                serverUrlProvider = { "http://127.0.0.1:$port" },
                aiAgentEnabledProvider = { true }
            )
            val result = orchestrator.executeGoal("Open Display settings")
            assertFalse(result.success)
            assertEquals(V2OutcomeStatus.FAILED, result.outcomeStatus)
            assertTrue(repo.getAllWorkflows().isEmpty())
        } finally {
            server.close()
        }
    }
}
