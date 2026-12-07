package com.taskscheduling.app.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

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
    fun stop()
    fun release()
}

class AndroidSpeechOutputManager(
    private val context: Context
) : SpeechOutputManager {

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var isInitialized = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                isInitialized = true
            }
        }
    }

    override fun speak(text: String, onSpeechStarted: () -> Unit, onSpeechFinished: () -> Unit) {
        speak(text, languageHint = "en", queue = false, onSpeechStarted = onSpeechStarted, onSpeechFinished = onSpeechFinished)
    }

    override fun isHindiVoiceSupported(): Boolean {
        val activeTts = tts ?: return false
        if (!isInitialized) return false
        return activeTts.isLanguageAvailable(Locale("hi", "IN")) >= TextToSpeech.LANG_AVAILABLE
    }

    override fun speak(
        text: String,
        languageHint: String,
        queue: Boolean,
        onSpeechStarted: () -> Unit,
        onSpeechFinished: () -> Unit
    ) {
        val activeTts = tts
        if (!isInitialized || activeTts == null) {
            onSpeechStarted()
            onSpeechFinished()
            return
        }

        val targetLocale = if (languageHint == "hi" || text.any { it in '\u0900'..'\u097F' }) {
            val hi = Locale("hi", "IN")
            if (activeTts.isLanguageAvailable(hi) >= TextToSpeech.LANG_AVAILABLE) hi else Locale.US
        } else {
            Locale.US
        }
        runCatching { activeTts.language = targetLocale }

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
        activeTts.speak(text, queueMode, null, utteranceId)
    }

    override fun stop() {
        _isSpeaking.value = false
        try {
            tts?.stop()
        } catch (_: Throwable) {}
    }

    override fun release() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Throwable) {}
        tts = null
        isInitialized = false
    }
}
