package com.taskscheduling.app.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.taskscheduling.app.v2.V2ServerClient

/**
 * Hybrid Speech-to-Text Engine for Task Scheduling v2.
 *
 * - When internet/server is available and [hybridOnlineEnabled] is true,
 *   routes audio through the fast Online STT API for lower latency and higher accuracy.
 * - When offline or if the online request fails, automatically falls back
 *   to the on-device offline [SpeechRecognitionEngine] (Whisper).
 */
class HybridSpeechRecognitionEngine(
    private val context: Context?,
    private val offlineEngine: SpeechRecognitionEngine,
    private val serverClient: V2ServerClient = V2ServerClient(),
    private val serverUrlProvider: () -> String = { "http://192.168.1.100:8000" },
    private val hybridOnlineEnabledProvider: () -> Boolean = { true },
    private val isNetworkAvailableProvider: () -> Boolean = { checkNetworkAvailable(context) }
) : SpeechRecognitionEngine {

    enum class ActivePath {
        ONLINE_API,
        OFFLINE_WHISPER
    }

    @Volatile
    var lastUsedPath: ActivePath = ActivePath.OFFLINE_WHISPER
        private set

    override val engineType: SpeechEngineType
        get() = offlineEngine.engineType

    override val isModelLoaded: Boolean
        get() = offlineEngine.isModelLoaded

    override val isRunning: Boolean
        get() = offlineEngine.isRunning

    override val configuredSampleRate: Int
        get() = offlineEngine.configuredSampleRate

    override val activeAudioSource: String
        get() = offlineEngine.activeAudioSource

    override val configuredBufferSize: Int
        get() = offlineEngine.configuredBufferSize

    override var isMuted: Boolean
        get() = offlineEngine.isMuted
        set(value) {
            offlineEngine.isMuted = value
        }

    override suspend fun initialize(): Result<Unit> = offlineEngine.initialize()

    override fun startListening(listener: SpeechEngineListener, continuous: Boolean): Boolean {
        lastUsedPath = if (shouldUseOnline()) ActivePath.ONLINE_API else ActivePath.OFFLINE_WHISPER
        return offlineEngine.startListening(listener, continuous)
    }

    override fun pauseListening() = offlineEngine.pauseListening()

    override fun resumeListening() = offlineEngine.resumeListening()

    override fun stopListening() = offlineEngine.stopListening()

    override fun cancelListening() = offlineEngine.cancelListening()

    override fun release() = offlineEngine.release()

    fun shouldUseOnline(): Boolean {
        return hybridOnlineEnabledProvider() && isNetworkAvailableProvider()
    }

    /**
     * Transcribes a captured WAV utterance using Online STT when connected,
     * automatically falling back to [offlineFallback] if offline or if the API errors.
     */
    suspend fun transcribeWithFallback(
        wavBytes: ByteArray,
        language: String = "en",
        offlineFallback: suspend (ByteArray) -> String
    ): Pair<String, ActivePath> {
        if (shouldUseOnline()) {
            val onlineResult = serverClient.transcribeAudioOnline(
                serverUrl = serverUrlProvider(),
                wavBytes = wavBytes,
                language = language
            )
            val text = onlineResult.getOrNull()?.trim()
            if (!text.isNullOrEmpty()) {
                lastUsedPath = ActivePath.ONLINE_API
                return text to ActivePath.ONLINE_API
            }
        }
        lastUsedPath = ActivePath.OFFLINE_WHISPER
        return offlineFallback(wavBytes).trim() to ActivePath.OFFLINE_WHISPER
    }

    companion object {
        fun checkNetworkAvailable(context: Context?): Boolean {
            if (context == null) return false
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return false
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } catch (_: Exception) {
                false
            }
        }
    }
}
