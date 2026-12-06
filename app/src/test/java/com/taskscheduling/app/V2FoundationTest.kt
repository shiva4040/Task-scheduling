package com.taskscheduling.app

import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.v2.DeviceContextProvider
import com.taskscheduling.app.v2.V2ServerDiscovery
import com.taskscheduling.app.v2.V2StepHistoryItem
import com.taskscheduling.app.v2.V2UiNode
import com.taskscheduling.app.voice.HybridSpeechRecognitionEngine
import com.taskscheduling.app.voice.SpeechEngineListener
import com.taskscheduling.app.voice.SpeechEngineType
import com.taskscheduling.app.voice.SpeechRecognitionEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V2FoundationTest {

    @Test
    fun `detectUiSkin identifies Samsung OneUI and Xiaomi MIUI`() {
        val samsung = DeviceContextProvider.fromProfile(
            profile = DeviceProfile(
                manufacturer = "samsung",
                model = "SM-S921B",
                androidVersion = "14",
                apiLevel = 34,
                screenWidth = 1080,
                screenHeight = 2340,
                density = 3.0f
            )
        )
        assertEquals("OneUI", samsung.uiSkin)

        val xiaomi = DeviceContextProvider.fromProfile(
            profile = DeviceProfile(
                manufacturer = "Xiaomi",
                model = "Redmi Note 13",
                androidVersion = "14",
                apiLevel = 34,
                screenWidth = 1080,
                screenHeight = 2400,
                density = 2.75f
            )
        )
        assertEquals("MIUI", xiaomi.uiSkin)
    }

    @Test
    fun `V2UiNode and V2StepHistoryItem serialize cleanly to JSON`() {
        val node = V2UiNode(
            text = "Settings",
            contentDesc = "Settings",
            clickable = true,
            bounds = listOf(100, 200, 300, 400),
            centerX = 200,
            centerY = 300
        )
        val nodeJson = node.toJson()
        assertEquals("Settings", nodeJson.getString("text"))
        assertEquals(200, nodeJson.getInt("center_x"))
        assertEquals(300, nodeJson.getInt("center_y"))

        val history = V2StepHistoryItem(
            stepNumber = 1,
            actionType = "TAP",
            label = "Tap Settings",
            x = 200,
            y = 300,
            targetElement = "Settings"
        )
        val historyJson = history.toJson()
        assertEquals("TAP", historyJson.getString("action_type"))
        assertEquals("Settings", historyJson.getString("target_element"))
    }

    @Test
    fun `HybridSpeechRecognitionEngine falls back to offline Whisper when network is off`() = runBlocking {
        val fakeOffline = object : SpeechRecognitionEngine {
            override val engineType = SpeechEngineType.WHISPER_OFFLINE
            override val isModelLoaded = true
            override val isRunning = false
            override val configuredSampleRate = 16000
            override val activeAudioSource = "MIC"
            override val configuredBufferSize = 2048
            override suspend fun initialize() = Result.success(Unit)
            override fun startListening(listener: SpeechEngineListener, continuous: Boolean) = true
            override fun pauseListening() {}
            override fun resumeListening() {}
            override fun stopListening() {}
            override fun cancelListening() {}
            override fun release() {}
        }

        val hybrid = HybridSpeechRecognitionEngine(
            context = null,
            offlineEngine = fakeOffline,
            hybridOnlineEnabledProvider = { true },
            isNetworkAvailableProvider = { false }
        )

        val (text, path) = hybrid.transcribeWithFallback(ByteArray(16)) {
            "change my wallpaper"
        }

        assertEquals("change my wallpaper", text)
        assertEquals(HybridSpeechRecognitionEngine.ActivePath.OFFLINE_WHISPER, path)
        assertTrue(!hybrid.shouldUseOnline())
    }

    @Test
    fun `V2ServerDiscovery computeFingerprint produces deterministic 12-char SHA256 prefix`() {
        val fp1 = V2ServerDiscovery.computeFingerprint("my-secret-token")
        val fp2 = V2ServerDiscovery.computeFingerprint("my-secret-token")
        val fpOther = V2ServerDiscovery.computeFingerprint("different-token")

        assertEquals(12, fp1.length)
        assertEquals(fp1, fp2)
        assertTrue(fp1 != fpOther)
    }
}
