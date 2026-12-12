package com.taskscheduling.app.feature.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.data.repository.BotSettingsRepository
import com.taskscheduling.app.domain.model.AssistantIconStyle
import com.taskscheduling.app.domain.model.BotPreferences
import com.taskscheduling.app.domain.model.BotSize
import com.taskscheduling.app.domain.model.BubbleColorPreset
import com.taskscheduling.app.domain.model.ExpandedWindowSize
import com.taskscheduling.app.domain.model.WindowTheme
import com.taskscheduling.app.feature.diagnostics.VoiceBotDiagnosticTracker
import com.taskscheduling.app.v2.DeviceContextProvider
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2ServerDiscovery
import com.taskscheduling.app.voice.LanguageMode
import com.taskscheduling.app.voice.WhisperCppSpeechRecognitionEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class BotSettingsViewModel(
    private val context: Context,
    private val repository: BotSettingsRepository = BotSettingsRepository(context)
) : ViewModel() {

    val preferences: StateFlow<BotPreferences> = repository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), repository.getPreferences())

    private val tracker = VoiceBotDiagnosticTracker.getInstance(context)
    val systemOverview = tracker.systemOverview
    val speechModel = tracker.speechModel

    private val _v2ServerStatus = MutableStateFlow("Not checked")
    val v2ServerStatus: StateFlow<String> = _v2ServerStatus.asStateFlow()
    private val v2Client = V2ServerClient()

    fun updatePreferences(newPrefs: BotPreferences) {
        viewModelScope.launch {
            repository.updatePreferences(newPrefs)
            applyToActiveOverlay(newPrefs)
        }
    }

    fun setBotSize(size: BotSize) {
        val updated = preferences.value.copy(botSize = size)
        updatePreferences(updated)
    }

    fun setIconStyle(style: AssistantIconStyle) {
        val updated = preferences.value.copy(iconStyle = style)
        updatePreferences(updated)
    }

    fun setBubbleColor(color: BubbleColorPreset) {
        val updated = preferences.value.copy(bubbleColor = color)
        updatePreferences(updated)
    }

    fun setWindowTheme(theme: WindowTheme) {
        val updated = preferences.value.copy(windowTheme = theme)
        updatePreferences(updated)
    }

    fun setExpandedWindowSize(size: ExpandedWindowSize) {
        val updated = preferences.value.copy(expandedWindowSize = size)
        updatePreferences(updated)
    }

    fun setEdgeSnapping(enabled: Boolean) {
        val updated = preferences.value.copy(edgeSnapping = enabled)
        updatePreferences(updated)
    }

    fun setWindowOpacity(opacity: Float) {
        val updated = preferences.value.copy(windowOpacity = opacity.coerceIn(0.3f, 1.0f))
        updatePreferences(updated)
    }

    fun setCompactMode(enabled: Boolean) {
        val updated = preferences.value.copy(isCompactMode = enabled)
        updatePreferences(updated)
    }

    fun setShowIcon(enabled: Boolean) {
        val updated = preferences.value.copy(showIcon = enabled)
        updatePreferences(updated)
    }

    fun setShowLabel(enabled: Boolean) {
        val updated = preferences.value.copy(showLabel = enabled)
        updatePreferences(updated)
    }

    fun setEnableAnimations(enabled: Boolean) {
        val updated = preferences.value.copy(enableAnimations = enabled)
        updatePreferences(updated)
    }

    fun setTapToListen(enabled: Boolean) {
        val updated = preferences.value.copy(tapToListen = enabled)
        updatePreferences(updated)
    }

    fun setContinuousListening(enabled: Boolean) {
        val updated = preferences.value.copy(continuousListening = enabled)
        updatePreferences(updated)
    }

    fun setLanguageMode(mode: LanguageMode) {
        val updated = preferences.value.copy(languageMode = mode)
        updatePreferences(updated)
        // Also apply to Whisper speech engine
        WhisperCppSpeechRecognitionEngine.getInstance(context).languageMode = mode
    }

    fun setPersistentFloatingMode(enabled: Boolean) {
        val updated = preferences.value.copy(persistentFloatingMode = enabled)
        updatePreferences(updated)
        val a11y = TaskSchedulingAccessibilityService.instance
        if (enabled) {
            a11y?.overlayManager?.showFloatingAssistantShortcut()
        }
    }

    fun setV2ServerUrl(url: String) {
        updatePreferences(preferences.value.copy(v2ServerUrl = url.trim()))
    }

    fun setV2ServerToken(token: String) {
        updatePreferences(preferences.value.copy(v2ServerToken = token.trim()))
    }

    fun setV2HybridSttEnabled(enabled: Boolean) {
        updatePreferences(preferences.value.copy(v2HybridSttEnabled = enabled))
    }

    fun setV2AiAgentEnabled(enabled: Boolean) {
        updatePreferences(preferences.value.copy(v2AiAgentEnabled = enabled))
    }

    fun setV2ModelMode(mode: String) {
        updatePreferences(preferences.value.copy(v2ModelMode = mode))
    }

    fun setGeminiApiKey(key: String) {
        updatePreferences(preferences.value.copy(geminiApiKey = key.trim()))
    }

    fun autoDiscoverV2Server() {
        viewModelScope.launch {
            _v2ServerStatus.value = "Searching local Wi-Fi..."
            val result = V2ServerDiscovery.discoverServer()
            result.fold(
                onSuccess = { found ->
                    val newToken = found.token.ifBlank { preferences.value.v2ServerToken }
                    updatePreferences(preferences.value.copy(v2ServerUrl = found.url, v2ServerToken = newToken))
                    val ctx = DeviceContextProvider.collect(context)
                    v2Client.registerDevice(found.url, ctx, newToken)
                    _v2ServerStatus.value = "Connected (${found.url})"
                },
                onFailure = { err ->
                    _v2ServerStatus.value = "Offline: ${err.message ?: "No server found"}"
                }
            )
        }
    }

    fun testV2ServerConnection() {
        viewModelScope.launch {
            _v2ServerStatus.value = "Checking server..."
            val discovered = V2ServerDiscovery.discoverServer().getOrNull()
            val url = discovered?.url ?: preferences.value.v2ServerUrl
            val token = discovered?.token?.ifBlank { null } ?: preferences.value.v2ServerToken
            if (discovered != null && (url != preferences.value.v2ServerUrl || token != preferences.value.v2ServerToken)) {
                updatePreferences(preferences.value.copy(v2ServerUrl = url, v2ServerToken = token))
            }
            val result = v2Client.checkHealth(url)
            if (result.isSuccess) {
                val info = result.getOrThrow()
                val ctx = DeviceContextProvider.collect(context)
                v2Client.registerDevice(url, ctx, token)
                _v2ServerStatus.value = "Connected (v${info.version} • ${info.modelMode} • ${ctx.model})"
            } else {
                _v2ServerStatus.value = "Offline / Unreachable"
            }
        }
    }

    fun resetPosition() {
        viewModelScope.launch {
            repository.resetPosition()
            val a11y = TaskSchedulingAccessibilityService.instance
            a11y?.overlayManager?.let { mgr ->
                mgr.hideFloatingAssistantShortcut()
                mgr.showFloatingAssistantShortcut()
            }
        }
    }

    fun resetToDefaults() {
        viewModelScope.launch {
            repository.resetToDefaults()
            val defPrefs = repository.getPreferences()
            applyToActiveOverlay(defPrefs)
        }
    }

    private fun applyToActiveOverlay(prefs: BotPreferences) {
        val a11y = TaskSchedulingAccessibilityService.instance ?: return
        a11y.overlayManager.let { mgr ->
            if (mgr.isFloatingShortcutVisible) {
                // Refresh shortcut with new preferences
                mgr.hideFloatingAssistantShortcut()
                mgr.showFloatingAssistantShortcut()
            }
        }
    }
}
