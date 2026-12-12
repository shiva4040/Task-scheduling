package com.taskscheduling.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.taskscheduling.app.data.repository.BotSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates spoken text-to-speech output with microphone listening.
 * Ensures the assistant never captures or interprets its own voice as user speech.
 */
interface SpeechOutputManager {
    val isSpeaking: StateFlow<Boolean>
    fun speak(text: String, onSpeechStarted: () -> Unit = {}, onSpeechFinished: () -> Unit = {})
    fun speak(
        text: String,
        languageHint: String = "en",
        queue: Boolean = false,
        onSpeechStarted: () -> Unit = {},
        onSpeechFinished: () -> Unit = {}
    ) {
        speak(text, onSpeechStarted, onSpeechFinished)
    }
    fun isHindiVoiceSupported(): Boolean = false
    fun getSelectedVoiceSummary(): String = "uninitialized"
    fun stop()
    fun release()
}

class AndroidSpeechOutputManager(
    private val context: Context
) : SpeechOutputManager {

    companion object {
        private const val NATURAL_SPEECH_RATE = 0.88f
        private const val NATURAL_PITCH = 1.0f
        private const val DEFAULT_NEURAL_VOICE = "en-US-AvaMultilingualNeural"
        private const val DEFAULT_NEURAL_RATE = "-12%"
    }

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val generation = AtomicInteger(0)

    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var isInitialized = false
    private var lastSelectedVoiceDesc: String = "Ava Neural (Warm Female)"

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.let { engine ->
                    engine.setSpeechRate(NATURAL_SPEECH_RATE)
                    engine.setPitch(NATURAL_PITCH)
                    applyBestVoice(engine, Locale.US)
                }
                isInitialized = true
            }
        }
    }

    override fun getSelectedVoiceSummary(): String = lastSelectedVoiceDesc

    override fun speak(text: String, onSpeechStarted: () -> Unit, onSpeechFinished: () -> Unit) {
        speak(text, languageHint = "en", queue = false, onSpeechStarted = onSpeechStarted, onSpeechFinished = onSpeechFinished)
    }

    override fun isHindiVoiceSupported(): Boolean {
        val activeTts = tts ?: return false
        if (!isInitialized) return false
        return activeTts.isLanguageAvailable(Locale("hi", "IN")) >= TextToSpeech.LANG_AVAILABLE
    }

    private fun resolveTargetLocale(engine: TextToSpeech, text: String, languageHint: String): Locale {
        val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
        return when {
            languageHint == "hi" || hasDevanagari -> {
                val hi = Locale("hi", "IN")
                if (engine.isLanguageAvailable(hi) >= TextToSpeech.LANG_AVAILABLE) hi else Locale.US
            }
            languageHint == "hinglish" -> {
                val enIn = Locale("en", "IN")
                if (engine.isLanguageAvailable(enIn) >= TextToSpeech.LANG_AVAILABLE) enIn else Locale.US
            }
            else -> Locale.US
        }
    }

    private fun applyBestVoice(engine: TextToSpeech, targetLocale: Locale) {
        engine.language = targetLocale
        val voices = runCatching { engine.voices }.getOrNull().orEmpty()
        if (voices.isEmpty()) return

        val matchingLocaleVoices = voices.filter {
            it.locale.language.equals(targetLocale.language, ignoreCase = true)
        }
        val exactLocaleVoices = matchingLocaleVoices.filter {
            it.locale.country.equals(targetLocale.country, ignoreCase = true)
        }
        val pool = exactLocaleVoices.ifEmpty { matchingLocaleVoices }
        if (pool.isEmpty()) return

        val bestVoice = pool
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.isNetworkConnectionRequired }
                    .thenBy { it.latency }
            )
            .firstOrNull()

        if (bestVoice != null) {
            engine.voice = bestVoice
            lastSelectedVoiceDesc = "${bestVoice.name} (q=${bestVoice.quality})"
        }
    }

    override fun speak(
        text: String,
        languageHint: String,
        queue: Boolean,
        onSpeechStarted: () -> Unit,
        onSpeechFinished: () -> Unit
    ) {
        val cleanText = sanitizeForSpeech(text)
        if (cleanText.isBlank()) {
            onSpeechStarted()
            onSpeechFinished()
            return
        }

        val myGen = if (queue) generation.get() else generation.incrementAndGet()
        if (!queue) {
            stopMediaPlayerOnly()
            try {
                tts?.stop()
            } catch (_: Throwable) {}
        }

        val prefs = runCatching {
            BotSettingsRepository.getInstance(context.applicationContext).getPreferences()
        }.getOrNull()
        val serverUrl = prefs?.v2ServerUrl?.trim()?.trimEnd('/').orEmpty()
        val apiToken = prefs?.v2ServerToken?.trim().orEmpty()

        if (serverUrl.isNotBlank()) {
            ioScope.launch {
                val audioFile = fetchNeuralTtsFile(serverUrl, apiToken, cleanText)
                if (generation.get() != myGen && !queue) {
                    audioFile?.delete()
                    return@launch
                }
                if (audioFile != null) {
                    mainHandler.post {
                        if (generation.get() != myGen && !queue) {
                            audioFile.delete()
                            return@post
                        }
                        playNeuralAudioFile(audioFile, onSpeechStarted, onSpeechFinished)
                    }
                } else {
                    mainHandler.post {
                        if (generation.get() == myGen || queue) {
                            speakWithSystemTts(cleanText, languageHint, queue, onSpeechStarted, onSpeechFinished)
                        }
                    }
                }
            }
            return
        }

        speakWithSystemTts(cleanText, languageHint, queue, onSpeechStarted, onSpeechFinished)
    }

    private fun fetchNeuralTtsFile(serverUrl: String, apiToken: String, text: String): File? {
        return runCatching {
            val conn = (URL("$serverUrl/v2/tts").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2500
                readTimeout = 9000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (apiToken.isNotBlank()) setRequestProperty("X-TS-Token", apiToken)
            }
            val payload = JSONObject().apply {
                put("text", text)
                put("voice", DEFAULT_NEURAL_VOICE)
                put("rate", DEFAULT_NEURAL_RATE)
            }.toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            if (bytes.isEmpty()) return null
            val outFile = File(context.cacheDir, "tts_${System.currentTimeMillis()}.mp3")
            outFile.writeBytes(bytes)
            outFile
        }.getOrNull()
    }

    private fun playNeuralAudioFile(
        file: File,
        onSpeechStarted: () -> Unit,
        onSpeechFinished: () -> Unit
    ) {
        stopMediaPlayerOnly()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnPreparedListener { player ->
                    lastSelectedVoiceDesc = "Andrew Neural (Warm Conversational)"
                    _isSpeaking.value = true
                    onSpeechStarted()
                    player.start()
                }
                setOnCompletionListener { player ->
                    runCatching { player.release() }
                    if (mediaPlayer === player) mediaPlayer = null
                    file.delete()
                    _isSpeaking.value = false
                    onSpeechFinished()
                }
                setOnErrorListener { player, _, _ ->
                    runCatching { player.release() }
                    if (mediaPlayer === player) mediaPlayer = null
                    file.delete()
                    _isSpeaking.value = false
                    onSpeechFinished()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (_: Throwable) {
            file.delete()
            _isSpeaking.value = false
            onSpeechFinished()
        }
    }

    private fun speakWithSystemTts(
        cleanText: String,
        languageHint: String,
        queue: Boolean,
        onSpeechStarted: () -> Unit,
        onSpeechFinished: () -> Unit
    ) {
        val activeTts = tts
        if (!isInitialized || activeTts == null || cleanText.isBlank()) {
            onSpeechStarted()
            onSpeechFinished()
            return
        }

        val targetLocale = resolveTargetLocale(activeTts, cleanText, languageHint)
        activeTts.setSpeechRate(NATURAL_SPEECH_RATE)
        activeTts.setPitch(NATURAL_PITCH)
        applyBestVoice(activeTts, targetLocale)

        val utteranceId = "utterance_${System.currentTimeMillis()}"
        _isSpeaking.value = true
        onSpeechStarted()

        activeTts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    _isSpeaking.value = false
                    onSpeechFinished()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    _isSpeaking.value = false
                    onSpeechFinished()
                }
            }
        })

        val queueMode = if (queue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        activeTts.speak(cleanText, queueMode, null, utteranceId)
    }

    internal fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[*`#>_~\\[\\]{}|]"), " ")
            .replace(Regex("\\s*[•·]\\s*"), ". ")
            .replace(Regex("(\\r?\\n)+"), ". ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    private fun stopMediaPlayerOnly() {
        try {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        } catch (_: Throwable) {}
        mediaPlayer = null
    }

    override fun stop() {
        generation.incrementAndGet()
        _isSpeaking.value = false
        stopMediaPlayerOnly()
        try {
            tts?.stop()
        } catch (_: Throwable) {}
    }

    override fun release() {
        stop()
        ioScope.cancel()
        try {
            tts?.shutdown()
        } catch (_: Throwable) {}
        tts = null
        isInitialized = false
    }
}
