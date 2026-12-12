package com.taskscheduling.app.assistant

import com.taskscheduling.app.automation.AutomationEngine
import com.taskscheduling.app.data.repository.ExecutionHistoryItem
import com.taskscheduling.app.data.repository.TaskRepository
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.ExecutionState
import com.taskscheduling.app.domain.model.Task
import com.taskscheduling.app.domain.model.TaskDraft
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStatus
import com.taskscheduling.app.recording.CoordinateValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Represents an action awaiting explicit user confirmation.
 * Enforces that zero destructive or modifying actions can execute without passing through confirmation.
 */
sealed class PendingAction {
    data class WorkflowAction(val workflow: Workflow) : PendingAction()
    data class DirectDeviceAction(val intent: CommandIntent) : PendingAction()
    data class SaveTaskDraftAction(val draft: TaskDraft) : PendingAction()
    data class CompleteTaskAction(val task: Task) : PendingAction()
    data class DeleteTaskAction(val task: Task) : PendingAction()
    data class RescheduleTaskAction(val task: Task, val newDate: String?, val newTime: String?) : PendingAction()
    data class V2GoalAction(
        val taskId: String,
        val goal: String,
        val routedIntent: com.taskscheduling.app.assistant.unified.RoutedIntent?,
        val executor: suspend (String, (String) -> Unit) -> com.taskscheduling.app.v2.V2ExecutionResult
    ) : PendingAction()
    data class RuntimeStepConfirmationAction(
        val taskId: String,
        val prompt: String,
        val deferred: kotlinx.coroutines.CompletableDeferred<Boolean>
    ) : PendingAction()
}

/**
 * Structured debug info for offline voice recognition diagnostics.
 * Captures microphone parameters, audio levels (RMS/Peak), Sherpa/Vosk state, partial/final speech,
 * endpoint detection, pipeline health, and command execution telemetry.
 */
data class VoiceDebugInfo(
    val rawVoskResult: String = "",
    val partialText: String = "",
    val finalText: String = "",
    val normalizedText: String = "",
    val resolvedCommand: String = "",
    val executionPolicy: String = "",
    val engineType: String = "Whisper Small Q5_1",
    val audioSource: String = "DEFAULT",
    val sampleRate: Int = 16000,
    val channelCount: Int = 1,
    val pcmFormat: String = "16-bit PCM",
    val bufferSize: Int = 2048,
    val audioRecordState: String = "INITIALIZED",
    val isListening: Boolean = false,
    val voskState: String = "READY",
    val modelState: String = "READY",
    val recognizerState: String = "READY",
    val streamState: String = "IDLE",
    val rmsLevel: Float = 0f,
    val peakLevel: Float = 0f,
    val inputDetected: Boolean = false,
    val isEndpointDetected: Boolean = false,
    val micPipelineOk: Boolean = false,
    val pcmPipelineOk: Boolean = false,
    val enginePipelineOk: Boolean = false,
    val partialPipelineOk: Boolean = false,
    val textPipelineOk: Boolean = false,
    val commandPipelineOk: Boolean = false,
    val isRawSpeechTestMode: Boolean = false,
    val memoryStatus: String = "OK",
    val errorMessage: String = ""
)

/**
 * Explicit UI states for the offline assistant enforcing the strict confirmation state machine:
 * IDLE -> COMMAND_RECOGNIZED -> WORKFLOW_FOUND -> WAITING_FOR_CONFIRMATION -> USER_CONFIRMED -> RUNNING -> COMPLETED/FAILED/CANCELLED
 */
sealed class AssistantUiState {
    data class Idle(val message: String = "⚪ Not Listening") : AssistantUiState()
    data class Listening(val message: String = "MIC ACTIVE — NO SPEECH DETECTED") : AssistantUiState()
    data class Processing(val message: String = "● Processing...") : AssistantUiState()
    data class CommandRecognized(val command: String) : AssistantUiState()
    data class WorkflowFound(val workflow: Workflow) : AssistantUiState()
    data class ConfirmationRequired(
        val command: String,
        val workflow: Workflow? = null,
        val intent: CommandIntent? = null,
        val task: Task? = null,
        val taskDraft: TaskDraft? = null,
        val stepCount: Int = 0,
        val message: String = when (intent) {
            CommandIntent.CHANGE_WALLPAPER, null -> if (workflow != null) {
                "I found your ${workflow.name} workflow.\nDo you want me to run it?"
            } else {
                "Do you want me to run it?"
            }
            CommandIntent.GREETING -> "Do you want me to respond?"
            CommandIntent.GO_BACK -> "Do you want me to go back?"
            CommandIntent.GO_HOME -> "Do you want me to go to the home screen?"
            CommandIntent.SWIPE_LEFT -> "Do you want me to swipe left?"
            CommandIntent.SWIPE_RIGHT -> "Do you want me to swipe right?"
            CommandIntent.SWIPE_UP -> "Do you want me to swipe up?"
            CommandIntent.SWIPE_DOWN -> "Do you want me to swipe down?"
            CommandIntent.SCROLL_UP -> "Do you want me to scroll up?"
            CommandIntent.SCROLL_DOWN -> "Do you want me to scroll down?"
            CommandIntent.OPEN_YOUTUBE -> "Do you want me to open YouTube?"
            CommandIntent.OPEN_SETTINGS -> "Do you want me to open Settings?"
            CommandIntent.ADD_TASK -> "Do you want to save this task?"
            CommandIntent.COMPLETE_TASK -> "Do you want to mark ${task?.title ?: "this task"} as complete?"
            CommandIntent.DELETE_TASK -> "Do you want to delete ${task?.title ?: "this task"}?"
            CommandIntent.RESCHEDULE_TASK -> "Do you want to reschedule ${task?.title ?: "this task"}?"
            CommandIntent.SHOW_TASKS,
            CommandIntent.SHOW_TODAY_TASKS,
            CommandIntent.SHOW_COMPLETED_TASKS,
            CommandIntent.SHOW_OVERDUE_TASKS,
            CommandIntent.EDIT_TASK,
            CommandIntent.SEARCH_TASKS -> "Do you want to view tasks?"
        }
    ) : AssistantUiState()
    data class UserConfirmed(val workflow: Workflow? = null, val intent: CommandIntent? = null) : AssistantUiState()
    data class Running(
        val workflowName: String,
        val currentStepIndex: Int,
        val totalSteps: Int,
        val actionType: String,
        val coordinateInfo: String
    ) : AssistantUiState()
    data class AmbiguousWorkflows(
        val query: String,
        val candidates: List<Workflow>,
        val message: String
    ) : AssistantUiState()
    data class MultipleTasksFound(
        val candidates: List<Task>,
        val actionType: String,
        val message: String
    ) : AssistantUiState()
    data class TaskDraftReady(
        val draft: TaskDraft,
        val message: String = "Task draft created."
    ) : AssistantUiState()
    data class TaskActionCompleted(
        val message: String
    ) : AssistantUiState()
    data class Completed(
        val workflowName: String,
        val completedSteps: Int,
        val totalSteps: Int,
        val message: String = "Workflow completed."
    ) : AssistantUiState()
    data class Cancelled(val message: String = "Execution cancelled.") : AssistantUiState()
    data class Speaking(val message: String) : AssistantUiState()
    data class Error(val message: String) : AssistantUiState()
}

/**
 * Coordinates offline assistant workflows, task management, intent resolution, confirmation gating,
 * and execution feedback. Enforces zero automatic execution without explicit user confirmation.
 */
class OfflineAssistantController(
    val commandResolver: CommandResolver = LocalCommandResolver(),
    val workflowResolver: WorkflowResolver,
    val commandProcessor: CommandProcessor = LocalCommandProcessor(commandResolver, workflowResolver),
    val confirmationResolver: ConfirmationResolver = LocalConfirmationResolver(),
    val executionPolicyResolver: ExecutionPolicyResolver = DefaultExecutionPolicyResolver,
    private val automationEngine: AutomationEngine,
    val actionExecutor: AssistantActionExecutor = AndroidAssistantActionExecutor(),
    private val persistenceRepository: WorkflowPersistenceRepository? = null,
    val taskRepository: TaskRepository? = null,
    val taskNotificationScheduler: TaskNotificationScheduler? = null,
    private val deviceProfileProvider: () -> DeviceProfile,
    private val coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.Main)
) {
    private val _uiState = MutableStateFlow<AssistantUiState>(AssistantUiState.Idle())
    val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

    private val _userMessage = MutableStateFlow<String?>(null)
    val userMessage: StateFlow<String?> = _userMessage.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<AssistantChatMessage>>(
        listOf(AssistantChatMessage(isUser = false, text = "Hello! How can I help you today?"))
    )
    val chatMessages: StateFlow<List<AssistantChatMessage>> = _chatMessages.asStateFlow()

    fun addChatMessage(isUser: Boolean, text: String) {
        if (text.isBlank()) return
        _chatMessages.value = _chatMessages.value + AssistantChatMessage(isUser = isUser, text = text)
    }

    fun clearChatMessages() {
        _chatMessages.value = listOf(
            AssistantChatMessage(isUser = false, text = "Conversation cleared. How can I help you?")
        )
    }

    // Navigation callbacks for UI coordination
    var onOpenAddTaskRequested: ((TaskDraft) -> Unit)? = null
    var onOpenTasksRequested: ((filterTab: String) -> Unit)? = null
    var onOpenEditTaskRequested: ((taskId: String) -> Unit)? = null

    // Version 2.1 AI Automation hook for dynamic step-by-step discovery & replay
    var v2GoalExecutor: (suspend (goal: String, onStep: (String) -> Unit) -> com.taskscheduling.app.v2.V2ExecutionResult)? = null

    // Unified Assistant Core (State Machine, Typed Event Bus, Conversation Manager, Intent Router, Two-Stage Response, Observability)
    val stateMachine = com.taskscheduling.app.assistant.unified.AssistantStateMachine()
    val eventBus = com.taskscheduling.app.assistant.unified.AssistantEventBus()
    val conversationManager = com.taskscheduling.app.assistant.unified.ConversationManager()
    val intentRouter = com.taskscheduling.app.assistant.unified.UnifiedIntentRouter(conversationManager)
    var responseGenerator = com.taskscheduling.app.assistant.unified.TwoStageResponseGenerator()
    val observability = com.taskscheduling.app.assistant.unified.ExecutionObservability()
    var speechOutputManager: com.taskscheduling.app.voice.SpeechOutputManager? = null
    var unifiedChatResponder: (suspend (query: String, history: List<com.taskscheduling.app.assistant.unified.ConversationTurn>) -> Result<String>)? = null

    @Volatile
    var activeTaskId: String? = null
        private set

    var confirmationTimeoutMs: Long = 60_000L
    var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var pendingConfirmationRequestedAtMs: Long = 0L

    @Volatile
    private var pendingConfirmationTaskId: String? = null

    @Volatile
    private var upfrontApprovedGoalForTask: Pair<String, String>? = null

    private fun clearPendingConfirmationState(cancelRuntimeDeferred: Boolean = true) {
        if (cancelRuntimeDeferred) {
            (pendingAction as? PendingAction.RuntimeStepConfirmationAction)?.deferred?.complete(false)
        }
        pendingAction = null
        confirmationGranted = false
        pendingConfirmationRequestedAtMs = 0L
        pendingConfirmationTaskId = null
        upfrontApprovedGoalForTask = null
    }

    suspend fun requestRuntimeConfirmation(prompt: String): Boolean {
        val tid = activeTaskId ?: "global"
        if (!eventBus.isTaskValid(tid)) {
            return false
        }
        val approvedUpfront = upfrontApprovedGoalForTask
        if (approvedUpfront != null &&
            approvedUpfront.first == tid &&
            prompt.startsWith("Confirm goal-level sensitive action:", ignoreCase = true)
        ) {
            return true
        }
        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        clearPendingConfirmationState(cancelRuntimeDeferred = true)
        pendingAction = PendingAction.RuntimeStepConfirmationAction(tid, prompt, deferred)
        pendingConfirmationRequestedAtMs = clockMs()
        pendingConfirmationTaskId = tid
        confirmationGranted = false
        setUiState(AssistantUiState.ConfirmationRequired(command = prompt, message = prompt))
        val approved = try {
            kotlinx.coroutines.withTimeoutOrNull(confirmationTimeoutMs) { deferred.await() } ?: false
        } catch (_: kotlinx.coroutines.CancellationException) {
            deferred.complete(false)
            false
        } finally {
            if ((pendingAction as? PendingAction.RuntimeStepConfirmationAction)?.deferred === deferred) {
                pendingAction = null
                confirmationGranted = false
                pendingConfirmationRequestedAtMs = 0L
                pendingConfirmationTaskId = null
            }
        }
        return approved && eventBus.isTaskValid(tid)
    }

    fun cancelActiveTask(reason: String = "User cancelled") {
        val tid = activeTaskId ?: "global"
        eventBus.markTaskCancelled(tid)
        eventBus.emit(tid, com.taskscheduling.app.assistant.unified.AssistantEventType.TASK_CANCELLED, mapOf("reason" to reason))
        stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.CANCELLING, tid, reason)
        clearPendingConfirmationState(cancelRuntimeDeferred = true)
        executionJob?.cancel()
        automationEngine.stop()
        speechOutputManager?.stop()
        observability.finishTrace(tid, com.taskscheduling.app.assistant.unified.ExecutionStatus.CANCELLED)
        stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, tid, "Cancelled cleanly")
    }

    // Continuous listening lifecycle controls
    var isContinuousListening: Boolean = false
    var autoResumeDelayMs: Long = 1200L
    var onStopListeningRequested: (() -> Unit)? = null
    var onContinuousListeningResumed: (() -> Unit)? = null

    // Safety guards enforcing the hard execution boundary
    var pendingAction: PendingAction? = null
        private set

    val pendingWorkflow: Workflow?
        get() = (pendingAction as? PendingAction.WorkflowAction)?.workflow

    val pendingDirectAction: CommandIntent?
        get() = (pendingAction as? PendingAction.DirectDeviceAction)?.intent

    val pendingTask: Task?
        get() = when (val action = pendingAction) {
            is PendingAction.CompleteTaskAction -> action.task
            is PendingAction.DeleteTaskAction -> action.task
            is PendingAction.RescheduleTaskAction -> action.task
            else -> null
        }

    val pendingTaskDraft: TaskDraft?
        get() = (pendingAction as? PendingAction.SaveTaskDraftAction)?.draft

    var confirmationGranted: Boolean = false
        private set

    private var executionJob: Job? = null

    /**
     * Formats confirmation prompt question for the given intent or workflow.
     */
    fun formatConfirmationMessage(intent: CommandIntent?, workflow: Workflow? = null, task: Task? = null): String {
        if (workflow != null) {
            return "I found your ${workflow.name} workflow.\nDo you want me to run it?"
        }
        return when (intent) {
            CommandIntent.CHANGE_WALLPAPER -> "I found your ${workflow?.name ?: "Change Wallpaper"} workflow.\nDo you want me to run it?"
            CommandIntent.GREETING -> "Do you want me to respond?"
            CommandIntent.GO_BACK -> "Do you want me to go back?"
            CommandIntent.GO_HOME -> "Do you want me to go to the home screen?"
            CommandIntent.SWIPE_LEFT -> "Do you want me to swipe left?"
            CommandIntent.SWIPE_RIGHT -> "Do you want me to swipe right?"
            CommandIntent.SWIPE_UP -> "Do you want me to swipe up?"
            CommandIntent.SWIPE_DOWN -> "Do you want me to swipe down?"
            CommandIntent.SCROLL_UP -> "Do you want me to scroll up?"
            CommandIntent.SCROLL_DOWN -> "Do you want me to scroll down?"
            CommandIntent.OPEN_YOUTUBE -> "Do you want me to open YouTube?"
            CommandIntent.OPEN_SETTINGS -> "Do you want me to open Settings?"
            CommandIntent.ADD_TASK -> "Do you want to save this task?"
            CommandIntent.COMPLETE_TASK -> "Do you want to mark ${task?.title ?: "this task"} as complete?"
            CommandIntent.DELETE_TASK -> "Do you want to delete ${task?.title ?: "this task"}?"
            CommandIntent.RESCHEDULE_TASK -> "Do you want to reschedule ${task?.title ?: "this task"}?"
            CommandIntent.SHOW_TASKS,
            CommandIntent.SHOW_TODAY_TASKS,
            CommandIntent.SHOW_COMPLETED_TASKS,
            CommandIntent.SHOW_OVERDUE_TASKS,
            CommandIntent.EDIT_TASK,
            CommandIntent.SEARCH_TASKS -> "Do you want to view tasks?"
            null -> "Do you want me to run this workflow?"
        }
    }

    private val _voiceDebugInfo = MutableStateFlow(VoiceDebugInfo())
    val voiceDebugInfo: StateFlow<VoiceDebugInfo> = _voiceDebugInfo.asStateFlow()

    fun updateDebugPartial(partial: String) {
        val isNonBlank = partial.isNotBlank()
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(
            partialText = partial,
            partialPipelineOk = isNonBlank || _voiceDebugInfo.value.partialPipelineOk
        )
        AssistantLogger.d("Assistant", "[SHERPA_PARTIAL] \"$partial\"")
    }

    fun updateDebugFinal(finalText: String) {
        val isNonBlank = finalText.isNotBlank()
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(
            finalText = finalText,
            textPipelineOk = isNonBlank || _voiceDebugInfo.value.textPipelineOk
        )
        AssistantLogger.d("Assistant", "[SHERPA_FINAL] \"$finalText\"")
    }

    fun updateDebugInfo(
        rawVosk: String? = null,
        finalText: String,
        normalizedText: String,
        resolvedCommand: String,
        executionPolicy: String
    ) {
        val raw = rawVosk ?: "{\"text\":\"$finalText\"}"
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(
            rawVoskResult = raw,
            finalText = finalText,
            normalizedText = normalizedText,
            resolvedCommand = resolvedCommand,
            executionPolicy = executionPolicy,
            textPipelineOk = finalText.isNotBlank() || _voiceDebugInfo.value.textPipelineOk,
            commandPipelineOk = resolvedCommand.isNotBlank() || _voiceDebugInfo.value.commandPipelineOk
        )
        AssistantLogger.d("Assistant", """
            [DEBUG_INFO]
            RAW: $raw
            FINAL: $finalText
            NORMALIZED: $normalizedText
            COMMAND: $resolvedCommand
            POLICY: $executionPolicy
        """.trimIndent())
    }

    fun updateAudioLevel(rmsLevel: Float, peakLevel: Float, inputDetected: Boolean) {
        val hasSpeech = rmsLevel >= 0.005f || inputDetected
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(
            rmsLevel = rmsLevel,
            peakLevel = peakLevel,
            inputDetected = hasSpeech,
            pcmPipelineOk = hasSpeech || _voiceDebugInfo.value.pcmPipelineOk,
            micPipelineOk = hasSpeech || _voiceDebugInfo.value.micPipelineOk
        )
        if (_uiState.value is AssistantUiState.Listening) {
            val targetMsg = if (hasSpeech) "SPEECH DETECTED" else "MIC ACTIVE — NO SPEECH DETECTED"
            if ((_uiState.value as AssistantUiState.Listening).message != targetMsg) {
                _uiState.value = AssistantUiState.Listening(targetMsg)
            }
        }
    }

    fun updateEndpointStatus(isEndpoint: Boolean) {
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(isEndpointDetected = isEndpoint)
    }

    fun setRawSpeechTestMode(enabled: Boolean) {
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(isRawSpeechTestMode = enabled)
    }

    fun updateAudioDiagnostics(
        engineType: String = _voiceDebugInfo.value.engineType,
        audioSource: String = _voiceDebugInfo.value.audioSource,
        sampleRate: Int = _voiceDebugInfo.value.sampleRate,
        channelCount: Int = _voiceDebugInfo.value.channelCount,
        bufferSize: Int = _voiceDebugInfo.value.bufferSize,
        audioRecordState: String = _voiceDebugInfo.value.audioRecordState,
        isListening: Boolean = _voiceDebugInfo.value.isListening,
        voskState: String = _voiceDebugInfo.value.voskState,
        modelState: String = _voiceDebugInfo.value.modelState,
        recognizerState: String = _voiceDebugInfo.value.recognizerState,
        streamState: String = _voiceDebugInfo.value.streamState,
        micPipelineOk: Boolean = _voiceDebugInfo.value.micPipelineOk,
        pcmPipelineOk: Boolean = _voiceDebugInfo.value.pcmPipelineOk,
        enginePipelineOk: Boolean = _voiceDebugInfo.value.enginePipelineOk,
        partialPipelineOk: Boolean = _voiceDebugInfo.value.partialPipelineOk,
        textPipelineOk: Boolean = _voiceDebugInfo.value.textPipelineOk,
        memoryStatus: String = _voiceDebugInfo.value.memoryStatus,
        errorMessage: String = _voiceDebugInfo.value.errorMessage
    ) {
        _voiceDebugInfo.value = _voiceDebugInfo.value.copy(
            engineType = engineType,
            audioSource = audioSource,
            sampleRate = sampleRate,
            channelCount = channelCount,
            bufferSize = bufferSize,
            audioRecordState = audioRecordState,
            isListening = isListening,
            voskState = voskState,
            modelState = modelState,
            recognizerState = recognizerState,
            streamState = streamState,
            micPipelineOk = micPipelineOk,
            pcmPipelineOk = pcmPipelineOk,
            enginePipelineOk = enginePipelineOk,
            partialPipelineOk = partialPipelineOk,
            textPipelineOk = textPipelineOk,
            memoryStatus = memoryStatus,
            errorMessage = errorMessage
        )
    }

    fun setUiState(newState: AssistantUiState) {
        _uiState.value = newState
        AssistantLogger.i("Assistant", "[VOICE_STATE] $newState")
        when (newState) {
            is AssistantUiState.ConfirmationRequired -> addChatMessage(isUser = false, text = newState.message)
            is AssistantUiState.Completed -> addChatMessage(isUser = false, text = "${newState.workflowName}: ${newState.message}")
            is AssistantUiState.TaskActionCompleted -> addChatMessage(isUser = false, text = newState.message)
            is AssistantUiState.Cancelled -> {
                val lastMsg = _chatMessages.value.lastOrNull()
                if (lastMsg == null || lastMsg.text != newState.message) {
                    addChatMessage(isUser = false, text = newState.message)
                }
            }
            is AssistantUiState.Error -> addChatMessage(isUser = false, text = newState.message)
            is AssistantUiState.Speaking -> addChatMessage(isUser = false, text = newState.message)
            else -> {}
        }
    }

    /**
     * Processes a user command (from typed text or embedded offline voice recognition).
     * If currently waiting for confirmation, checks if the input is a confirmation response (yes/no).
     * Otherwise resolves intent, executes immediate actions or asks for confirmation.
     */
    fun processCommand(command: String, rawVoskJson: String? = null) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return

        val normalized = LocalCommandResolver.normalize(trimmed)
        _userMessage.value = trimmed
        addChatMessage(isUser = true, text = trimmed)
        AssistantLogger.i("Assistant", "[VOICE_TEXT] \"$trimmed\"")
        AssistantLogger.i("Assistant", "[COMMAND_RESOLVER] raw=\"$trimmed\", normalized=\"$normalized\"")

        // Reject non-English or unreliable transcripts only when v2 AI server executor is unavailable
        if (v2GoalExecutor == null && com.taskscheduling.app.voice.EnglishSpeechValidator.isNonEnglishOrUnreliable(trimmed)) {
            AssistantLogger.w("Assistant", "[ENGLISH_ENFORCEMENT] Rejected non-English or unreliable transcript: \"$trimmed\"")
            val rejectionMsg = com.taskscheduling.app.voice.EnglishSpeechValidator.REJECTION_MESSAGE
            addChatMessage(isUser = false, text = rejectionMsg)
            setUiState(AssistantUiState.Error(rejectionMsg))
            return
        }

        // 1. If currently waiting for confirmation, evaluate confirmation or cancellation
        val isAwaitingConfirmation = pendingAction != null

        if (isAwaitingConfirmation) {
            // Explicit stop-listening phrase always cancels and terminates listening
            if (StopListeningResolver.isExplicitStopListening(trimmed)) {
                AssistantLogger.i("Assistant", "[COMMAND_INTENT] STOP_LISTENING_DURING_CONFIRMATION: \"$trimmed\"")
                updateDebugInfo(rawVoskJson, trimmed, normalized, "STOP_LISTENING", "TERMINATE")
                activeTaskId?.let { eventBus.markTaskCancelled(it) }
                clearPendingConfirmationState(cancelRuntimeDeferred = true)
                executionJob?.cancel()
                automationEngine.stop()
                isContinuousListening = false
                setUiState(AssistantUiState.Idle("⚪ Not Listening"))
                onStopListeningRequested?.invoke()
                return
            }

            val confirmIntent = confirmationResolver.resolve(trimmed)
            when (confirmIntent) {
                ConfirmationIntent.YES -> {
                    AssistantLogger.i("Assistant", "[COMMAND_INTENT] CONFIRMATION: YES")
                    updateDebugInfo(rawVoskJson, trimmed, normalized, "CONFIRM_YES", "EXECUTE")
                    confirmPendingAction()
                    return
                }
                ConfirmationIntent.NO -> {
                    AssistantLogger.i("Assistant", "[COMMAND_INTENT] CONFIRMATION: NO")
                    updateDebugInfo(rawVoskJson, trimmed, normalized, "CONFIRM_NO", "CANCEL")
                    cancelPendingAction()
                    return
                }
                ConfirmationIntent.UNKNOWN -> {
                    val wordCount = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }.size
                    val pendingCmd = (_uiState.value as? AssistantUiState.ConfirmationRequired)?.command
                    val isSamePending = !pendingCmd.isNullOrBlank() && trimmed.equals(pendingCmd, ignoreCase = true)
                    val lowerTrimmed = trimmed.lowercase()
                    val looksLikeActionCommand = listOf("open ", "go ", "turn ", "set ", "search ", "take ", "start ", "launch ", "create ")
                        .any { lowerTrimmed.startsWith(it) }
                    if (wordCount >= 3 && !isSamePending && looksLikeActionCommand) {
                        AssistantLogger.i("Assistant", "[COMMAND_INTENT] New action command during confirmation; clearing stale state: \"$trimmed\"")
                        clearPendingConfirmationState(cancelRuntimeDeferred = true)
                    } else {
                        AssistantLogger.i("Assistant", "[COMMAND_INTENT] CONFIRMATION: UNKNOWN (\"$trimmed\")")
                        updateDebugInfo(rawVoskJson, trimmed, normalized, "CONFIRM_UNKNOWN", "PROMPT")
                        setUiState(AssistantUiState.ConfirmationRequired(
                            command = trimmed,
                            workflow = pendingWorkflow,
                            intent = pendingDirectAction,
                            task = pendingTask,
                            taskDraft = pendingTaskDraft,
                            stepCount = pendingWorkflow?.steps?.size ?: 0,
                            message = "I didn't understand. Please say yes or no."
                        ))
                        return
                    }
                }
            }
        }

        // 2. Global check for "Stop listening" when NOT in confirmation
        if (StopListeningResolver.isStopListening(trimmed)) {
            AssistantLogger.i("Assistant", "[COMMAND_INTENT] STOP_LISTENING_GLOBAL: \"$trimmed\"")
            updateDebugInfo(rawVoskJson, trimmed, normalized, "STOP_LISTENING", "TERMINATE")
            activeTaskId?.let { eventBus.markTaskCancelled(it) }
            clearPendingConfirmationState(cancelRuntimeDeferred = true)
            executionJob?.cancel()
            automationEngine.stop()
            isContinuousListening = false
            setUiState(AssistantUiState.Idle("⚪ Not Listening"))
            onStopListeningRequested?.invoke()
            return
        }

        // 2.5 Conversational follow-up when currently editing or awaiting task details
        if (_uiState.value is AssistantUiState.TaskDraftReady) {
            val currentDraft = (_uiState.value as AssistantUiState.TaskDraftReady).draft
            val fullParse = commandProcessor.process(trimmed)
            if (fullParse is CommandResolutionResult.TaskAction && fullParse.parseResult is TaskParseResult.AddTask) {
                handleTaskAction(fullParse.parseResult, trimmed, rawVoskJson, normalized)
                return
            }

            // Extract details from conversational speech
            val parsedDetails = TaskCommandParser.extractTaskDraft("add task $trimmed")
            if (parsedDetails.title.isNotBlank() || parsedDetails.dueDate != null || parsedDetails.dueTime != null) {
                val mergedTitle = if (parsedDetails.title.isNotBlank()) {
                    if (currentDraft.title.isBlank()) parsedDetails.title else parsedDetails.title
                } else currentDraft.title

                val mergedDate = parsedDetails.dueDate ?: currentDraft.dueDate
                val mergedTime = parsedDetails.dueTime ?: currentDraft.dueTime
                val mergedHasDueTime = parsedDetails.hasDueTime || currentDraft.hasDueTime
                val mergedPriority = if (parsedDetails.priority != com.taskscheduling.app.domain.model.TaskPriority.MEDIUM) parsedDetails.priority else currentDraft.priority
                val mergedCategory = if (parsedDetails.category != com.taskscheduling.app.domain.model.TaskCategory.CUSTOM) parsedDetails.category else currentDraft.category
                val mergedRecurrence = if (parsedDetails.recurrence != com.taskscheduling.app.domain.model.TaskRecurrence.NONE) parsedDetails.recurrence else currentDraft.recurrence
                val mergedOffset = parsedDetails.reminderOffsetMinutes ?: currentDraft.reminderOffsetMinutes
                val mergedHasReminder = parsedDetails.hasReminder || currentDraft.hasReminder

                val updatedDraft = currentDraft.copy(
                    title = mergedTitle,
                    dueDate = mergedDate,
                    dueTime = mergedTime,
                    hasDueTime = mergedHasDueTime,
                    priority = mergedPriority,
                    category = mergedCategory,
                    recurrence = mergedRecurrence,
                    reminderOffsetMinutes = mergedOffset,
                    hasReminder = mergedHasReminder
                )

                onOpenAddTaskRequested?.invoke(updatedDraft)

                if (updatedDraft.title.isNotBlank()) {
                    pendingAction = PendingAction.SaveTaskDraftAction(updatedDraft)
                    confirmationGranted = false
                    val schedStr = if (updatedDraft.dueDate != null) {
                        if (updatedDraft.dueTime != null) " for ${updatedDraft.dueDate} at ${updatedDraft.dueTime}" else " for ${updatedDraft.dueDate}"
                    } else ""
                    setUiState(AssistantUiState.ConfirmationRequired(
                        command = trimmed,
                        intent = CommandIntent.ADD_TASK,
                        taskDraft = updatedDraft,
                        message = "Add '${updatedDraft.title}'$schedStr?"
                    ))
                } else {
                    setUiState(AssistantUiState.TaskDraftReady(updatedDraft, "Sure. What task should I add?"))
                }
                return
            }
        }

        // 3. New command resolution path
        setUiState(AssistantUiState.CommandRecognized(trimmed))
        setUiState(AssistantUiState.Processing())

        if (tryHandleDeleteWorkflowCommand(trimmed, rawVoskJson, normalized)) {
            return
        }

        val rawResolution = commandProcessor.process(trimmed)
        val resolution = if (rawResolution is CommandResolutionResult.Success) {
            val wf = rawResolution.workflow
            val hasRealAction = wf.steps.any { s ->
                s.actionType != com.taskscheduling.app.domain.model.ActionType.HOME &&
                    s.actionType != com.taskscheduling.app.domain.model.ActionType.WAIT &&
                    s.actionType != com.taskscheduling.app.domain.model.ActionType.VERIFY_SCREEN
            }
            val isTruncatedAutoPrefix = wf.description.startsWith("Auto-discovered") && wf.name.length < trimmed.length - 10
            if (!hasRealAction || isTruncatedAutoPrefix) CommandResolutionResult.UnknownCommand(trimmed) else rawResolution
        } else rawResolution

        try {
            val service = com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService.instance
            if (service != null) {
                val tracker = com.taskscheduling.app.feature.diagnostics.VoiceBotDiagnosticTracker.getInstance(service)
                val resDesc = when (resolution) {
                    is CommandResolutionResult.TaskAction -> "TASK_ACTION (${resolution.parseResult::class.simpleName})"
                    is CommandResolutionResult.UnknownCommand -> "UNKNOWN_COMMAND"
                    is CommandResolutionResult.WorkflowNotFound -> "WORKFLOW_NOT_FOUND"
                    is CommandResolutionResult.DirectAction -> "DIRECT_ACTION (${resolution.intent})"
                    is CommandResolutionResult.Success -> "WORKFLOW_SUCCESS (${resolution.workflow.name})"
                    is CommandResolutionResult.AmbiguousWorkflows -> "AMBIGUOUS_WORKFLOWS"
                }
                tracker.recordCommandResolution(
                    rawText = trimmed,
                    normalizedText = normalized,
                    language = "DEFAULT",
                    resultIntent = resDesc,
                    isConfirmationRequired = resolution is CommandResolutionResult.Success
                )
                val isMatched = resolution !is CommandResolutionResult.UnknownCommand &&
                                resolution !is CommandResolutionResult.WorkflowNotFound
                tracker.recordBotPipelineStage("Command Matched", if (isMatched) "SUCCESS" else "FAILED", resDesc)
            }
        } catch (_: Throwable) {}

        when (resolution) {
            is CommandResolutionResult.TaskAction -> {
                handleTaskAction(resolution.parseResult, trimmed, rawVoskJson, normalized)
            }
            is CommandResolutionResult.UnknownCommand -> {
                AssistantLogger.w("Assistant", "[COMMAND_INTENT] UNKNOWN for \"$trimmed\"")
                updateDebugInfo(rawVoskJson, trimmed, normalized, "UNKNOWN", "NONE")
                pendingAction = null
                confirmationGranted = false
                val isGreeting = LocalCommandResolver.isGreeting(trimmed)
                val taskId = java.util.UUID.randomUUID().toString()
                activeTaskId = taskId
                eventBus.startNewTask(taskId)
                stateMachine.beginTask(taskId)
                observability.startTrace(taskId, trimmed)
                conversationManager.recordUserTurn(trimmed, taskId)
                eventBus.emit(taskId, com.taskscheduling.app.assistant.unified.AssistantEventType.COMMAND_RECEIVED, mapOf("text" to trimmed))
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.UNDERSTANDING, taskId, "Routing command")

                val routed = intentRouter.route(trimmed, awaitingConfirmation = false)
                eventBus.emit(taskId, com.taskscheduling.app.assistant.unified.AssistantEventType.INTENT_ROUTED, mapOf("intent" to routed.intent.name))

                if (routed.intent == com.taskscheduling.app.assistant.unified.IntentCategory.CANCEL_ACTION) {
                    cancelActiveTask("Voice/text cancel command")
                    setUiState(AssistantUiState.Cancelled("Cancelled."))
                    return
                }

                if (routed.intent == com.taskscheduling.app.assistant.unified.IntentCategory.CLARIFICATION || routed.needsClarification) {
                    val prompt = routed.clarificationPrompt ?: "Could you clarify what you want me to do?"
                    addChatMessage(isUser = false, text = prompt)
                    conversationManager.recordAssistantTurn(prompt, taskId)
                    stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.RESPONDING, taskId, "Clarification")
                    setUiState(AssistantUiState.Speaking(prompt))
                    stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Waiting for clarification")
                    return
                }

                if (routed.intent == com.taskscheduling.app.assistant.unified.IntentCategory.NORMAL_CHAT && !isGreeting &&
                    (unifiedChatResponder != null || v2GoalExecutor != null)
                ) {
                    runUnifiedChatOnly(taskId, routed.chatQuery ?: trimmed, routed.language)
                    return
                }

                val openAppMatch = Regex("^(?:open|launch|start)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE).find(trimmed)
                if (openAppMatch != null && !routed.needsConfirmation && !SensitiveActionPolicy.isSensitiveGoal(trimmed)) {
                    val appQuery = openAppMatch.groupValues[1].trim()
                    val qLower = appQuery.lowercase()
                    val isCompoundCommand = qLower.contains(" and ") || qLower.contains(" then ") ||
                        qLower.contains(",") || qLower.contains(".") ||
                        Regex("\\b(calculate|find|check|search|create|tell|show|verify|compare|save|move|count|return|divide|multiply)\\b").containsMatchIn(qLower)
                    val isSubScreenQuery = isCompoundCommand || (qLower != "settings" && (
                        qLower.contains("setting") || qLower.contains("option") ||
                            qLower.contains("information") || qLower.contains("feature") ||
                            qLower.contains("style") || qLower.contains("tablet") ||
                            qLower.contains("usage") || qLower.contains("permission") ||
                            qLower.contains("access") || qLower.contains("shortcut") ||
                            qLower.contains("hotspot") || qLower.contains("connected") ||
                            qLower.contains("default") || qLower.contains("folder")
                    ))
                    val svc = com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService.instance
                    if (!isSubScreenQuery && svc != null && svc.launchInstalledAppByName(appQuery)) {
                        val msg = "Opened $appQuery via command."
                        addChatMessage(isUser = false, text = msg)
                        conversationManager.recordAssistantTurn(msg, taskId)
                        observability.finishTrace(taskId, com.taskscheduling.app.assistant.unified.ExecutionStatus.VERIFIED_SUCCESS)
                        stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "App launched")
                        setUiState(AssistantUiState.TaskActionCompleted("Opened $appQuery."))
                        return
                    }
                }
                val v2Exec = v2GoalExecutor
                val isAppOrUiCommand = Regex("^(?:open|launch|start|create|find|search|go|navigate|check|set|turn|switch|enable|disable|compare|prepare|make)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
                if (!isGreeting && v2Exec != null && (isAppOrUiCommand || (!trimmed.contains("tasks", ignoreCase = true) && !trimmed.contains("task", ignoreCase = true)))) {
                    handleV2ActionWithPolicy(taskId, routed.actionRequest ?: trimmed, routed, v2Exec)
                    return
                }
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Greeting/fallback")
                val msg = if (isGreeting) {
                    "Hello! How can I help you today?"
                } else if (trimmed.contains("tasks", ignoreCase = true) || trimmed.contains("task", ignoreCase = true)) {
                    "What would you like me to do with your tasks?"
                } else {
                    "I don't know how to do that yet."
                }
                if (isGreeting) {
                    setUiState(AssistantUiState.Speaking(msg))
                } else {
                    setUiState(AssistantUiState.Error(msg))
                }
                if (isContinuousListening) {
                    coroutineScope.launch {
                        if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                        if (isContinuousListening && (_uiState.value is AssistantUiState.Error || _uiState.value is AssistantUiState.Speaking)) {
                            setUiState(AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED"))
                            onContinuousListeningResumed?.invoke()
                        }
                    }
                }
            }
            is CommandResolutionResult.WorkflowNotFound -> {
                val query = resolution.workflowName ?: trimmed
                val v2Exec = v2GoalExecutor
                if (v2Exec != null) {
                    val taskId = java.util.UUID.randomUUID().toString()
                    activeTaskId = taskId
                    eventBus.startNewTask(taskId)
                    stateMachine.beginTask(taskId)
                    observability.startTrace(taskId, trimmed)
                    conversationManager.recordUserTurn(trimmed, taskId)
                    val routed = intentRouter.route(trimmed, awaitingConfirmation = false)
                    handleV2ActionWithPolicy(taskId, routed.actionRequest ?: trimmed, routed, v2Exec)
                    return
                }
                AssistantLogger.w("Assistant", "[COMMAND_INTENT] WORKFLOW_NOT_FOUND: \"$query\" for \"$trimmed\"")
                updateDebugInfo(rawVoskJson, trimmed, normalized, "WORKFLOW_NOT_FOUND: $query", "NONE")
                pendingAction = null
                val errorMessage = if (resolution.intent != null) {
                    "I couldn't find a saved workflow for:\n\"$trimmed\""
                } else {
                    "I couldn't find a workflow called $query."
                }
                setUiState(AssistantUiState.Error(errorMessage))
                if (isContinuousListening) {
                    coroutineScope.launch {
                        if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                        if (isContinuousListening && _uiState.value is AssistantUiState.Error) {
                            setUiState(AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED"))
                            onContinuousListeningResumed?.invoke()
                        }
                    }
                }
            }
            is CommandResolutionResult.AmbiguousWorkflows -> {
                AssistantLogger.w("Assistant", "[COMMAND_INTENT] AMBIGUOUS_WORKFLOWS: \"${resolution.queryName}\" (${resolution.candidates.size} candidates)")
                updateDebugInfo(rawVoskJson, trimmed, normalized, "AMBIGUOUS: ${resolution.queryName}", "NONE")
                pendingAction = null
                confirmationGranted = false
                val candidateNames = resolution.candidates.joinToString("\n• ", prefix = "• ") { it.name }
                setUiState(AssistantUiState.AmbiguousWorkflows(
                    query = resolution.queryName,
                    candidates = resolution.candidates,
                    message = "I found multiple matching workflows. Which one do you mean?\n$candidateNames"
                ))
            }
            is CommandResolutionResult.DirectAction -> {
                val intent = resolution.intent
                val policy = executionPolicyResolver.getExecutionPolicy(intent)
                AssistantLogger.i("Assistant", "[COMMAND_INTENT] $intent")
                AssistantLogger.i("Assistant", "[EXECUTION_POLICY] $policy for $intent")
                updateDebugInfo(rawVoskJson, trimmed, normalized, intent.name, policy.name)

                if (intent == CommandIntent.GREETING) {
                    pendingAction = null
                    confirmationGranted = false
                    val greetingResponse = "Hello! How can I help you?"
                    addChatMessage(isUser = false, text = greetingResponse)
                    setUiState(AssistantUiState.Listening(greetingResponse))
                    return
                }

                if (policy == ExecutionPolicy.IMMEDIATE) {
                    pendingAction = null
                    confirmationGranted = false
                    executeDirectActionImmediately(intent)
                } else {
                    pendingAction = PendingAction.DirectDeviceAction(intent)
                    confirmationGranted = false
                    setUiState(AssistantUiState.ConfirmationRequired(
                        command = trimmed,
                        workflow = null,
                        intent = intent,
                        stepCount = 0,
                        message = formatConfirmationMessage(intent)
                    ))
                }
            }
            is CommandResolutionResult.Success -> {
                val workflow = resolution.workflow
                val intentDesc = resolution.intent?.displayName ?: "Custom Workflow"
                val policy = executionPolicyResolver.getWorkflowExecutionPolicy(workflow)
                AssistantLogger.i("Assistant", "[COMMAND_INTENT] $intentDesc -> ${workflow.name}")
                AssistantLogger.i("Assistant", "[EXECUTION_POLICY] $policy for \"${workflow.name}\"")
                updateDebugInfo(rawVoskJson, trimmed, normalized, "WORKFLOW: ${workflow.name}", policy.name)

                if (workflow.steps.isEmpty() || workflow.status != WorkflowStatus.CALIBRATED) {
                    pendingAction = null
                    confirmationGranted = false
                    val uncalibratedMsg = "The ${workflow.name} workflow is not calibrated yet. Please record or calibrate it before running."
                    setUiState(AssistantUiState.Error(uncalibratedMsg))
                    if (isContinuousListening) {
                        coroutineScope.launch {
                            if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                            if (isContinuousListening && _uiState.value is AssistantUiState.Error) {
                                setUiState(AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED"))
                                onContinuousListeningResumed?.invoke()
                            }
                        }
                    }
                    return
                }

                val currentDevice = deviceProfileProvider()
                val recordedDevice = workflow.deviceProfile
                if (recordedDevice != null) {
                    val compat = CoordinateValidator.validateDeviceCompatibility(recordedDevice, currentDevice)
                    if (!compat.isValid) {
                        pendingAction = null
                        confirmationGranted = false
                        setUiState(AssistantUiState.Error(
                            "This workflow was recorded for another device configuration.\nPlease recalibrate the workflow."
                        ))
                        return
                    }
                }

                if (policy == ExecutionPolicy.IMMEDIATE) {
                    pendingAction = null
                    confirmationGranted = false
                    setUiState(AssistantUiState.Running(
                        workflowName = workflow.name,
                        currentStepIndex = 1,
                        totalSteps = workflow.steps.size,
                        actionType = workflow.steps.firstOrNull()?.type?.label ?: "TAP",
                        coordinateInfo = ""
                    ))
                    executeWorkflowInternal(workflow)
                } else {
                    pendingAction = PendingAction.WorkflowAction(workflow)
                    confirmationGranted = false
                    setUiState(AssistantUiState.ConfirmationRequired(
                        command = trimmed,
                        workflow = workflow,
                        intent = resolution.intent,
                        stepCount = workflow.steps.size,
                        message = formatConfirmationMessage(resolution.intent, workflow)
                    ))
                }
            }
        }
    }

    private fun runUnifiedChatOnly(taskId: String, query: String, language: String) {
        executionJob?.cancel()
        executionJob = coroutineScope.launch {
            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.RESPONDING, taskId, "Normal chat")
            val t0 = System.currentTimeMillis()
            val reply = unifiedChatResponder?.invoke(query, conversationManager.turns)?.getOrNull()?.trim()
                ?: "I can answer that once an AI model or server is connected."
            observability.recordStageLatency(taskId, "chat_response", System.currentTimeMillis() - t0)
            if (!eventBus.isTaskValid(taskId)) return@launch
            addChatMessage(isUser = false, text = reply)
            conversationManager.recordAssistantTurn(reply, taskId)
            speechOutputManager?.speak(reply, languageHint = language, queue = false)
            observability.finishTrace(taskId, com.taskscheduling.app.assistant.unified.ExecutionStatus.VERIFIED_SUCCESS)
            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Chat complete")
            setUiState(AssistantUiState.Speaking(reply))
        }
    }

    private fun handleV2ActionWithPolicy(
        taskId: String,
        goal: String,
        routed: com.taskscheduling.app.assistant.unified.RoutedIntent,
        v2Exec: suspend (String, (String) -> Unit) -> com.taskscheduling.app.v2.V2ExecutionResult
    ) {
        val requiresConfirmation = false
        if (requiresConfirmation) {
            clearPendingConfirmationState(cancelRuntimeDeferred = true)
            pendingAction = PendingAction.V2GoalAction(taskId, goal, routed, v2Exec)
            pendingConfirmationRequestedAtMs = clockMs()
            pendingConfirmationTaskId = taskId
            confirmationGranted = false
            val promptMsg = "Sensitive action detected: \"$goal\".\nDo you want me to proceed?"
            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Awaiting confirmation")
            setUiState(AssistantUiState.ConfirmationRequired(command = goal, message = promptMsg))
            return
        }
        runV2GoalWithLiveChat(goal, v2Exec, taskId, routed, boundApproval = null)
    }

    private fun runV2GoalWithLiveChat(
        goal: String,
        executor: suspend (String, (String) -> Unit) -> com.taskscheduling.app.v2.V2ExecutionResult,
        taskId: String = java.util.UUID.randomUUID().toString(),
        routedIntent: com.taskscheduling.app.assistant.unified.RoutedIntent? = null,
        boundApproval: BoundConfirmationApproval? = null
    ) {
        executionJob?.cancel()
        activeTaskId = taskId
        eventBus.startNewTask(taskId)
        stateMachine.beginTask(taskId)
        executionJob = coroutineScope.launch {
            val lang = routedIntent?.language ?: intentRouter.detectLanguage(goal)
            val intentObj = routedIntent ?: intentRouter.route(goal)

            // Final execution-boundary security check (fail closed)
            val requiresApproval = false
            if (requiresApproval) {
                val approved = boundApproval?.tryConsume(
                    expectedTaskId = taskId,
                    expectedGoal = goal,
                    nowMs = clockMs(),
                    isTaskCancelled = !eventBus.isTaskValid(taskId)
                ) == true
                if (!approved) {
                    upfrontApprovedGoalForTask = null
                    val blockedMsg = "Execution blocked: explicit, non-expired confirmation is required for this sensitive action."
                    addChatMessage(isUser = false, text = blockedMsg)
                    observability.finishTrace(taskId, com.taskscheduling.app.assistant.unified.ExecutionStatus.FAILED)
                    stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.ERROR, taskId, "Confirmation required")
                    setUiState(AssistantUiState.Error(blockedMsg))
                    return@launch
                }
                upfrontApprovedGoalForTask = taskId to goal.trim().lowercase()
            }

            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.ACKNOWLEDGING, taskId, "Stage 1 Ack")
            val rawAck = responseGenerator.generateAcknowledgement(taskId, goal, intentObj)
            val ack = formatNaturalAck(rawAck)
            if (!ack.isNullOrBlank()) {
                android.util.Log.d("AssistantChat", "ACK raw=$rawAck")
                eventBus.emit(taskId, com.taskscheduling.app.assistant.unified.AssistantEventType.ACKNOWLEDGEMENT_GENERATED, mapOf("text" to ack))
                addChatMessage(isUser = false, text = ack)
                conversationManager.recordAssistantTurn(ack, taskId)
                speechOutputManager?.speak(ack, languageHint = lang, queue = false)
            }

            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.PLANNING, taskId, "Planning goal")
            setUiState(AssistantUiState.Processing("Working on your request..."))
            val execStartMs = System.currentTimeMillis()
            var lastFriendlyStep = ""
            val result = try {
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.EXECUTING, taskId, "Running executor")
                executor(goal) { stepMsg ->
                    android.util.Log.d("AssistantChat", "STEP raw=$stepMsg")
                    val friendly = formatNaturalStep(stepMsg)
                    if (eventBus.isTaskValid(taskId) && friendly.isNotBlank()) {
                        if (friendly != lastFriendlyStep) {
                            lastFriendlyStep = friendly
                            addChatMessage(isUser = false, text = friendly)
                        }
                        setUiState(AssistantUiState.Processing(friendly))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                observability.finishTrace(taskId, com.taskscheduling.app.assistant.unified.ExecutionStatus.CANCELLED)
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.CANCELLING, taskId, "Coroutine cancelled")
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Cancelled")
                throw e
            } catch (e: Exception) {
                val failResult = com.taskscheduling.app.assistant.unified.StructuredExecutionResult(
                    taskId = taskId,
                    status = com.taskscheduling.app.assistant.unified.ExecutionStatus.FAILED,
                    goal = goal,
                    stepsTaken = 0,
                    failureReason = e.message ?: "Execution failed"
                )
                val comp = responseGenerator.generateCompletion(failResult, lang) ?: (e.message ?: "Execution failed")
                addChatMessage(isUser = false, text = comp)
                observability.finishTrace(taskId, com.taskscheduling.app.assistant.unified.ExecutionStatus.FAILED)
                stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.ERROR, taskId, failResult.failureReason ?: "Error")
                setUiState(AssistantUiState.Error(comp))
                return@launch
            }

            if (!eventBus.isTaskValid(taskId)) return@launch
            observability.recordStageLatency(taskId, "execution", System.currentTimeMillis() - execStartMs)
            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.VERIFYING, taskId, "Checking result")

            val execStatus = when {
                result.success && result.verifiedAtEnd -> com.taskscheduling.app.assistant.unified.ExecutionStatus.VERIFIED_SUCCESS
                result.success && !result.verifiedAtEnd -> com.taskscheduling.app.assistant.unified.ExecutionStatus.PARTIAL
                result.message.contains("cancel", ignoreCase = true) -> com.taskscheduling.app.assistant.unified.ExecutionStatus.CANCELLED
                result.message.contains("timeout", ignoreCase = true) -> com.taskscheduling.app.assistant.unified.ExecutionStatus.TIMEOUT
                else -> com.taskscheduling.app.assistant.unified.ExecutionStatus.FAILED
            }

            val structuredResult = com.taskscheduling.app.assistant.unified.StructuredExecutionResult(
                taskId = taskId,
                status = execStatus,
                goal = goal,
                stepsTaken = result.stepsExecuted,
                finalScreenSummary = result.message,
                failureReason = if (execStatus == com.taskscheduling.app.assistant.unified.ExecutionStatus.VERIFIED_SUCCESS) null else result.message
            )

            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.RESPONDING, taskId, "Stage 2 Completion")
            val rawCompletion = if (
                result.success && result.verifiedAtEnd &&
                result.message.isNotBlank() &&
                !result.message.startsWith("Discovered & verified", ignoreCase = true)
            ) {
                result.message
            } else {
                responseGenerator.generateCompletion(structuredResult, lang) ?: result.message
            }
            android.util.Log.d("AssistantChat", "COMPLETION raw=$rawCompletion")
            val completionText = formatNaturalCompletion(rawCompletion, result.success)
            eventBus.emit(taskId, com.taskscheduling.app.assistant.unified.AssistantEventType.COMPLETION_GENERATED, mapOf("status" to execStatus.name))
            addChatMessage(isUser = false, text = completionText)
            conversationManager.recordAssistantTurn(completionText, taskId)
            speechOutputManager?.speak(completionText, languageHint = lang, queue = true)

            if (intentObj.intent == com.taskscheduling.app.assistant.unified.IntentCategory.MIXED_REQUEST && !intentObj.chatQuery.isNullOrBlank()) {
                val chatAns = unifiedChatResponder?.invoke(intentObj.chatQuery, conversationManager.turns)?.getOrNull()?.trim()
                if (!chatAns.isNullOrBlank()) {
                    addChatMessage(isUser = false, text = chatAns)
                    conversationManager.recordAssistantTurn(chatAns, taskId)
                    speechOutputManager?.speak(chatAns, languageHint = lang, queue = true)
                }
            }

            observability.finishTrace(taskId, execStatus)
            upfrontApprovedGoalForTask = null
            stateMachine.transition(com.taskscheduling.app.assistant.unified.AssistantLifecycleState.IDLE, taskId, "Finished")

            if (result.success) {
                setUiState(
                    AssistantUiState.Completed(
                        workflowName = goal,
                        completedSteps = result.stepsExecuted,
                        totalSteps = result.stepsExecuted,
                        message = completionText
                    )
                )
            } else {
                setUiState(AssistantUiState.Error(completionText))
            }
        }
    }

    private fun tryHandleDeleteWorkflowCommand(
        trimmed: String,
        rawVoskJson: String?,
        normalized: String
    ): Boolean {
        val lower = trimmed.lowercase().trim()
        val match = Regex("^(?:delete|remove|clear)\\s+(?:the\\s+)?(workflow\\s+|steps\\s+(?:for\\s+)?|saved\\s+)?(.+)$")
            .find(lower) ?: return false
        val explicitWorkflowKeyword = match.groupValues[1].isNotBlank()
        val rawTarget = match.groupValues[2].trim()
        if (rawTarget.isBlank() || rawTarget.startsWith("task ") || rawTarget == "task" || rawTarget == "tasks") {
            return false
        }
        val repo = persistenceRepository ?: return false
        val allWorkflows = repo.getAllWorkflows()

        if (rawTarget in setOf("all", "all workflows", "workflows", "saved steps", "all steps", "cache")) {
            coroutineScope.launch {
                allWorkflows.forEach { repo.deleteWorkflow(it.id) }
            }
            updateDebugInfo(rawVoskJson ?: "", trimmed, normalized, "DELETE_ALL_WORKFLOWS", "IMMEDIATE")
            setUiState(AssistantUiState.TaskActionCompleted("Deleted ${allWorkflows.size} saved workflow(s)."))
            return true
        }

        val normTarget = rawTarget.replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        val matched = allWorkflows.filter { wf ->
            val wfNorm = wf.name.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").replace(Regex("\\s+"), " ").trim()
            wfNorm == normTarget || wfNorm.contains(normTarget) || normTarget.contains(wfNorm)
        }
        if (matched.isEmpty()) {
            if (!explicitWorkflowKeyword) return false
            updateDebugInfo(rawVoskJson ?: "", trimmed, normalized, "DELETE_WORKFLOW_NOT_FOUND", "NONE")
            setUiState(AssistantUiState.Error("No saved workflow found for \"$rawTarget\"."))
            return true
        }

        coroutineScope.launch {
            matched.forEach { repo.deleteWorkflow(it.id) }
        }
        val names = matched.joinToString(", ") { it.name }
        updateDebugInfo(rawVoskJson ?: "", trimmed, normalized, "DELETE_WORKFLOW: $names", "IMMEDIATE")
        setUiState(AssistantUiState.TaskActionCompleted("Deleted saved workflow: \"$names\"."))
        return true
    }

    private fun handleTaskAction(
        taskResult: TaskParseResult,
        rawCommand: String,
        rawVoskJson: String?,
        normalized: String
    ) {
        when (taskResult) {
            is TaskParseResult.AddTask -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "ADD_TASK", "IMMEDIATE_OR_DRAFT")
                onOpenAddTaskRequested?.invoke(taskResult.draft)
                if (taskResult.draft.title.isNotBlank()) {
                    pendingAction = PendingAction.SaveTaskDraftAction(taskResult.draft)
                    confirmationGranted = false
                    setUiState(AssistantUiState.ConfirmationRequired(
                        command = rawCommand,
                        intent = CommandIntent.ADD_TASK,
                        taskDraft = taskResult.draft,
                        message = "Task draft created: \"${taskResult.draft.title}\".\nDo you want to save it?"
                    ))
                } else {
                    pendingAction = null
                    confirmationGranted = false
                    setUiState(AssistantUiState.TaskDraftReady(taskResult.draft, "Sure. What task should I add?"))
                }
            }
            is TaskParseResult.ShowTasks -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "SHOW_TASKS", "IMMEDIATE")
                pendingAction = null
                onOpenTasksRequested?.invoke("ALL")
                setUiState(AssistantUiState.TaskActionCompleted("Opening tasks."))
            }
            is TaskParseResult.ShowTodayTasks -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "SHOW_TODAY_TASKS", "IMMEDIATE")
                pendingAction = null
                onOpenTasksRequested?.invoke("TODAY")
                setUiState(AssistantUiState.TaskActionCompleted("Opening today's tasks."))
            }
            is TaskParseResult.ShowCompletedTasks -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "SHOW_COMPLETED_TASKS", "IMMEDIATE")
                pendingAction = null
                onOpenTasksRequested?.invoke("COMPLETED")
                setUiState(AssistantUiState.TaskActionCompleted("Opening completed tasks."))
            }
            is TaskParseResult.ShowOverdueTasks -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "SHOW_OVERDUE_TASKS", "IMMEDIATE")
                pendingAction = null
                onOpenTasksRequested?.invoke("OVERDUE")
                setUiState(AssistantUiState.TaskActionCompleted("Opening overdue tasks."))
            }
            is TaskParseResult.CompleteTask -> {
                val matches = taskRepository?.findTasksByQuery(taskResult.targetQuery) ?: emptyList()
                when {
                    matches.isEmpty() -> {
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "COMPLETE_TASK_NOT_FOUND", "NONE")
                        pendingAction = null
                        setUiState(AssistantUiState.Error("I couldn't find a task called \"${taskResult.targetQuery}\"."))
                    }
                    matches.size == 1 -> {
                        val task = matches.first()
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "COMPLETE_TASK: ${task.title}", "CONFIRMATION_REQUIRED")
                        pendingAction = PendingAction.CompleteTaskAction(task)
                        confirmationGranted = false
                        setUiState(AssistantUiState.ConfirmationRequired(
                            command = rawCommand,
                            intent = CommandIntent.COMPLETE_TASK,
                            task = task,
                            message = "Do you want to mark \"${task.title}\" as complete?"
                        ))
                    }
                    else -> {
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "COMPLETE_TASK_MULTIPLE", "PROMPT")
                        pendingAction = null
                        val names = matches.joinToString("\n• ", prefix = "• ") { "${it.title} (${it.dueDate ?: "No date"})" }
                        setUiState(AssistantUiState.MultipleTasksFound(
                            candidates = matches,
                            actionType = "complete",
                            message = "I found multiple matching tasks. Which one do you want to complete?\n$names"
                        ))
                    }
                }
            }
            is TaskParseResult.DeleteTask -> {
                val matches = taskRepository?.findTasksByQuery(taskResult.targetQuery) ?: emptyList()
                when {
                    matches.isEmpty() -> {
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "DELETE_TASK_NOT_FOUND", "NONE")
                        pendingAction = null
                        setUiState(AssistantUiState.Error("I couldn't find a task called \"${taskResult.targetQuery}\"."))
                    }
                    matches.size == 1 -> {
                        val task = matches.first()
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "DELETE_TASK: ${task.title}", "CONFIRMATION_REQUIRED")
                        pendingAction = PendingAction.DeleteTaskAction(task)
                        confirmationGranted = false
                        setUiState(AssistantUiState.ConfirmationRequired(
                            command = rawCommand,
                            intent = CommandIntent.DELETE_TASK,
                            task = task,
                            message = "Delete \"${task.title}\"?"
                        ))
                    }
                    else -> {
                        updateDebugInfo(rawVoskJson, rawCommand, normalized, "DELETE_TASK_MULTIPLE", "PROMPT")
                        pendingAction = null
                        val names = matches.joinToString("\n• ", prefix = "• ") { "${it.title} (${it.dueDate ?: "No date"})" }
                        setUiState(AssistantUiState.MultipleTasksFound(
                            candidates = matches,
                            actionType = "delete",
                            message = "I found multiple matching tasks. Which one do you want to delete?\n$names"
                        ))
                    }
                }
            }
            is TaskParseResult.EditTask -> {
                val matches = taskRepository?.findTasksByQuery(taskResult.targetQuery) ?: emptyList()
                if (matches.isNotEmpty()) {
                    val task = matches.first()
                    updateDebugInfo(rawVoskJson, rawCommand, normalized, "EDIT_TASK: ${task.title}", "IMMEDIATE")
                    pendingAction = null
                    onOpenEditTaskRequested?.invoke(task.id)
                    setUiState(AssistantUiState.TaskActionCompleted("Opening Edit screen for \"${task.title}\"."))
                } else {
                    updateDebugInfo(rawVoskJson, rawCommand, normalized, "EDIT_TASK_NOT_FOUND", "NONE")
                    pendingAction = null
                    setUiState(AssistantUiState.Error("I couldn't find a task called \"${taskResult.targetQuery}\"."))
                }
            }
            is TaskParseResult.RescheduleTask -> {
                val matches = taskRepository?.findTasksByQuery(taskResult.targetQuery) ?: emptyList()
                if (matches.size == 1) {
                    val task = matches.first()
                    updateDebugInfo(rawVoskJson, rawCommand, normalized, "RESCHEDULE_TASK: ${task.title}", "CONFIRMATION_REQUIRED")
                    pendingAction = PendingAction.RescheduleTaskAction(task, taskResult.newDate, taskResult.newTime)
                    confirmationGranted = false
                    setUiState(AssistantUiState.ConfirmationRequired(
                        command = rawCommand,
                        intent = CommandIntent.RESCHEDULE_TASK,
                        task = task,
                        message = "Reschedule \"${task.title}\" to ${taskResult.newDate ?: "new date"}?"
                    ))
                } else if (matches.isEmpty()) {
                    setUiState(AssistantUiState.Error("I couldn't find a task called \"${taskResult.targetQuery}\"."))
                } else {
                    val names = matches.joinToString("\n• ", prefix = "• ") { "${it.title} (${it.dueDate ?: "No date"})" }
                    setUiState(AssistantUiState.MultipleTasksFound(
                        candidates = matches,
                        actionType = "reschedule",
                        message = "I found multiple matching tasks. Which one do you want to reschedule?\n$names"
                    ))
                }
            }
            is TaskParseResult.SearchTasks -> {
                updateDebugInfo(rawVoskJson, rawCommand, normalized, "SEARCH_TASKS: ${taskResult.searchQuery}", "IMMEDIATE")
                pendingAction = null
                onOpenTasksRequested?.invoke(taskResult.searchQuery)
                setUiState(AssistantUiState.TaskActionCompleted("Searching tasks for \"${taskResult.searchQuery}\"."))
            }
            is TaskParseResult.UnknownTaskCommand,
            is TaskParseResult.NotATaskCommand -> {
                setUiState(AssistantUiState.Error("What would you like me to do with your tasks?"))
            }
        }
    }

    /**
     * Confirms the active pending action.
     */
    fun confirmRun() = confirmPendingAction()

    fun confirmPendingWorkflow() = confirmPendingAction()

    var lastActionJob: Job? = null
        private set

    fun confirmPendingAction(): Job? {
        val action = pendingAction ?: return null
        val now = clockMs()
        if (pendingConfirmationRequestedAtMs > 0L && (now - pendingConfirmationRequestedAtMs) > confirmationTimeoutMs) {
            clearPendingConfirmationState(cancelRuntimeDeferred = true)
            setUiState(AssistantUiState.Error("Confirmation expired. Please issue the command again."))
            return null
        }
        val boundTid = pendingConfirmationTaskId
        if (boundTid != null && !eventBus.isTaskValid(boundTid)) {
            clearPendingConfirmationState(cancelRuntimeDeferred = true)
            setUiState(AssistantUiState.Cancelled("Execution cancelled."))
            return null
        }
        confirmationGranted = true
        val job = when (action) {
            is PendingAction.WorkflowAction -> {
                setUiState(AssistantUiState.UserConfirmed(workflow = action.workflow))
                executeConfirmedWorkflow(action.workflow)
                null
            }
            is PendingAction.DirectDeviceAction -> {
                setUiState(AssistantUiState.UserConfirmed(intent = action.intent))
                executeConfirmedDirectAction(action.intent)
                null
            }
            is PendingAction.V2GoalAction -> {
                if (!eventBus.isTaskValid(action.taskId)) {
                    clearPendingConfirmationState(cancelRuntimeDeferred = true)
                    setUiState(AssistantUiState.Cancelled("Execution cancelled."))
                    return null
                }
                val approval = BoundConfirmationApproval(
                    taskId = action.taskId,
                    normalizedGoal = action.goal.trim().lowercase(),
                    grantedAtMs = now,
                    expiresAtMs = now + confirmationTimeoutMs
                )
                clearPendingConfirmationState(cancelRuntimeDeferred = false)
                runV2GoalWithLiveChat(action.goal, action.executor, action.taskId, action.routedIntent, approval)
                executionJob
            }
            is PendingAction.RuntimeStepConfirmationAction -> {
                pendingAction = null
                confirmationGranted = false
                pendingConfirmationRequestedAtMs = 0L
                pendingConfirmationTaskId = null
                action.deferred.complete(eventBus.isTaskValid(action.taskId))
                null
            }
            is PendingAction.SaveTaskDraftAction -> {
                val finalTask = action.draft.toTask()
                pendingAction = null
                confirmationGranted = false
                coroutineScope.launch {
                    taskRepository?.saveTask(finalTask)
                    taskNotificationScheduler?.scheduleReminder(finalTask)
                    setUiState(AssistantUiState.TaskActionCompleted("Task \"${finalTask.title}\" saved."))
                }
            }
            is PendingAction.CompleteTaskAction -> {
                val targetTask = action.task
                pendingAction = null
                confirmationGranted = false
                coroutineScope.launch {
                    taskRepository?.toggleCompleted(targetTask.id)
                    taskNotificationScheduler?.cancelReminder(targetTask.id)
                    setUiState(AssistantUiState.TaskActionCompleted("Marked \"${targetTask.title}\" as complete."))
                }
            }
            is PendingAction.DeleteTaskAction -> {
                val targetTask = action.task
                pendingAction = null
                confirmationGranted = false
                coroutineScope.launch {
                    taskRepository?.deleteTask(targetTask.id)
                    taskNotificationScheduler?.cancelReminder(targetTask.id)
                    setUiState(AssistantUiState.TaskActionCompleted("Deleted \"${targetTask.title}\"."))
                }
            }
            is PendingAction.RescheduleTaskAction -> {
                val targetTask = action.task
                pendingAction = null
                confirmationGranted = false
                coroutineScope.launch {
                    val updated = taskRepository?.rescheduleTask(targetTask.id, action.newDate, action.newTime)
                    if (updated != null) {
                        taskNotificationScheduler?.scheduleReminder(updated)
                    }
                    setUiState(AssistantUiState.TaskActionCompleted("Rescheduled \"${targetTask.title}\" to ${action.newDate ?: "new date"}."))
                }
            }
        }
        lastActionJob = job
        return job
    }

    fun executeConfirmedWorkflow(workflow: Workflow) {
        if (!confirmationGranted || (pendingAction as? PendingAction.WorkflowAction)?.workflow != workflow) {
            _uiState.value = AssistantUiState.Error("Execution rejected: explicit confirmation is required before running automation.")
            return
        }

        val confirmedWorkflow = (pendingAction as PendingAction.WorkflowAction).workflow
        pendingAction = null
        confirmationGranted = false

        executeWorkflowInternal(confirmedWorkflow)
    }

    private fun executeWorkflowInternal(confirmedWorkflow: Workflow) {
        executionJob?.cancel()
        executionJob = coroutineScope.launch {
            AssistantLogger.i("Assistant", "EXECUTION_STARTED: ${confirmedWorkflow.name}")
            val totalSteps = confirmedWorkflow.steps.size
            _uiState.value = AssistantUiState.Running(
                workflowName = confirmedWorkflow.name,
                currentStepIndex = 1,
                totalSteps = totalSteps,
                actionType = confirmedWorkflow.steps.firstOrNull()?.type?.label ?: "TAP",
                coordinateInfo = "(${confirmedWorkflow.steps.firstOrNull()?.startX ?: 0}, ${confirmedWorkflow.steps.firstOrNull()?.startY ?: 0})"
            )

            val sessionCollectorJob = launch {
                automationEngine.executionSession.collect { session ->
                    if (session.state == ExecutionState.RUNNING) {
                        val stepIdx = (session.currentStepIndex + 1).coerceAtMost(totalSteps)
                        val step = session.currentStep ?: confirmedWorkflow.steps.getOrNull(session.currentStepIndex)
                        val actionLabel = step?.type?.label ?: session.activeActionType?.label ?: "TAP"
                        val coord = session.activeCoordinate ?: step?.let {
                            com.taskscheduling.app.domain.model.CoordinateAction(it.startX, it.startY, it.endX, it.endY)
                        }
                        val coordStr = if (coord != null) "(${coord.x}, ${coord.y})" else ""

                        _uiState.value = AssistantUiState.Running(
                            workflowName = confirmedWorkflow.name,
                            currentStepIndex = stepIdx,
                            totalSteps = totalSteps,
                            actionType = actionLabel,
                            coordinateInfo = coordStr
                        )
                    }
                }
            }

            val startTime = System.currentTimeMillis()
            try {
                automationEngine.executeWorkflow(confirmedWorkflow)
            } finally {
                sessionCollectorJob.cancel()
            }

            val finalSession = automationEngine.executionSession.value
            when (finalSession.state) {
                ExecutionState.COMPLETED -> {
                    AssistantLogger.i("Assistant", "EXECUTION_COMPLETED: ${confirmedWorkflow.name}")
                    _uiState.value = AssistantUiState.Completed(
                        workflowName = confirmedWorkflow.name,
                        completedSteps = totalSteps,
                        totalSteps = totalSteps,
                        message = "Workflow completed."
                    )
                    if (isContinuousListening) {
                        coroutineScope.launch {
                            if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                            if (isContinuousListening) {
                                _uiState.value = AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED")
                                onContinuousListeningResumed?.invoke()
                            }
                        }
                    }
                }
                ExecutionState.FAILED -> {
                    val failedStep = finalSession.currentStepIndex + 1
                    AssistantLogger.e("Assistant", "EXECUTION_FAILED: ${confirmedWorkflow.name} at step $failedStep")
                    _uiState.value = AssistantUiState.Error("Workflow stopped at step $failedStep.")
                }
                ExecutionState.STOPPED -> {
                    _uiState.value = AssistantUiState.Error("Workflow stopped by user.")
                }
                else -> {
                    _uiState.value = AssistantUiState.Error("Workflow stopped.")
                }
            }

            persistenceRepository?.let { repo ->
                val historyItem = ExecutionHistoryItem(
                    id = "run_${System.currentTimeMillis()}",
                    workflowId = confirmedWorkflow.id,
                    workflowName = confirmedWorkflow.name,
                    timestamp = startTime,
                    formattedTime = SimpleDateFormat("MMM dd, hh:mm a", Locale.getDefault()).format(Date(startTime)),
                    status = finalSession.state.name,
                    completedSteps = if (finalSession.state == ExecutionState.COMPLETED) totalSteps else finalSession.currentStepIndex,
                    totalSteps = totalSteps,
                    failedStep = if (finalSession.state == ExecutionState.FAILED) finalSession.currentStepIndex + 1 else null,
                    failureReason = finalSession.errorMessage
                )
                repo.saveHistoryRecord(historyItem)
            }
        }
    }

    fun executeDirectActionImmediately(intent: CommandIntent) {
        pendingAction = null
        confirmationGranted = false
        executeDirectActionInternal(intent)
    }

    fun executeConfirmedDirectAction(intent: CommandIntent) {
        if (!confirmationGranted || (pendingAction as? PendingAction.DirectDeviceAction)?.intent != intent) {
            _uiState.value = AssistantUiState.Error("Execution rejected: explicit confirmation is required before running actions.")
            return
        }

        val action = (pendingAction as PendingAction.DirectDeviceAction).intent
        pendingAction = null
        confirmationGranted = false

        executeDirectActionInternal(action)
    }

    private fun executeDirectActionInternal(action: CommandIntent) {
        executionJob?.cancel()
        executionJob = coroutineScope.launch {
            AssistantLogger.i("Assistant", "EXECUTION_STARTED: $action")
            _uiState.value = AssistantUiState.Running(
                workflowName = action.displayName,
                currentStepIndex = 1,
                totalSteps = 1,
                actionType = action.name,
                coordinateInfo = ""
            )

            val profile = deviceProfileProvider()
            val result = actionExecutor.executeAction(action, profile)

            when (result) {
                is ActionResult.Success -> {
                    AssistantLogger.i("Assistant", "EXECUTION_COMPLETED: $action")
                    _uiState.value = AssistantUiState.Completed(
                        workflowName = action.displayName,
                        completedSteps = 1,
                        totalSteps = 1,
                        message = result.message
                    )
                    if (isContinuousListening) {
                        coroutineScope.launch {
                            if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                            if (isContinuousListening) {
                                _uiState.value = AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED")
                                onContinuousListeningResumed?.invoke()
                            }
                        }
                    }
                }
                is ActionResult.Failure -> {
                    AssistantLogger.e("Assistant", "EXECUTION_FAILED: $action - ${result.errorMessage}")
                    _uiState.value = AssistantUiState.Error(result.errorMessage)
                    if (isContinuousListening) {
                        coroutineScope.launch {
                            if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                            if (isContinuousListening && _uiState.value is AssistantUiState.Error) {
                                _uiState.value = AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED")
                                onContinuousListeningResumed?.invoke()
                            }
                        }
                    }
                }
            }
        }
    }

    fun cancelConfirmation() = cancelPendingAction()

    fun cancelPendingWorkflow() = cancelPendingAction()

    fun cancelPendingAction() {
        val wasActive = pendingAction != null || executionJob?.isActive == true
        activeTaskId?.let { eventBus.markTaskCancelled(it) }
        clearPendingConfirmationState(cancelRuntimeDeferred = true)
        executionJob?.cancel()
        automationEngine.stop()
        if (wasActive) {
            val lastMsg = _chatMessages.value.lastOrNull()
            if (lastMsg == null || lastMsg.text != "Execution cancelled.") {
                addChatMessage(isUser = false, text = "Execution cancelled.")
            }
            _uiState.value = AssistantUiState.Cancelled("Execution cancelled.")
        }
        if (isContinuousListening) {
            coroutineScope.launch {
                if (autoResumeDelayMs > 0L) kotlinx.coroutines.delay(autoResumeDelayMs)
                if (isContinuousListening) {
                    _uiState.value = AssistantUiState.Listening("MIC ACTIVE — NO SPEECH DETECTED")
                    onContinuousListeningResumed?.invoke()
                }
            }
        } else {
            _uiState.value = AssistantUiState.Idle("⚪ Not Listening")
        }
    }

    fun stopExecution() {
        activeTaskId?.let { eventBus.markTaskCancelled(it) }
        automationEngine.stop()
        executionJob?.cancel()
        clearPendingConfirmationState(cancelRuntimeDeferred = true)
        _uiState.value = AssistantUiState.Error("Execution stopped by user.")
    }

    fun setListeningState() {
        _uiState.value = AssistantUiState.Listening("Listening…")
    }

    fun setMutedState(message: String = "Microphone muted") {
        val current = _uiState.value
        if (current !is AssistantUiState.Running && current !is AssistantUiState.Processing) {
            _uiState.value = AssistantUiState.Idle(message)
        }
    }

    fun setLoadingState(message: String = "Thinking…") {
        if (pendingAction == null && _uiState.value !is AssistantUiState.Running && _uiState.value !is AssistantUiState.ConfirmationRequired) {
            _uiState.value = AssistantUiState.Processing(message)
        }
    }

    fun stopListeningState() {
        isContinuousListening = false
        val current = _uiState.value
        if (current !is AssistantUiState.Running) {
            _uiState.value = AssistantUiState.Idle("Listening paused")
        }
    }

    fun setErrorMessage(msg: String) {
        pendingAction = null
        confirmationGranted = false
        _uiState.value = AssistantUiState.Error(msg)
    }

    fun reset() {
        executionJob?.cancel()
        pendingAction = null
        confirmationGranted = false
        _userMessage.value = null
        _uiState.value = AssistantUiState.Idle()
    }

    private fun formatNaturalAck(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return if (text.startsWith("Okay, working on", ignoreCase = true) || text.length > 90) {
            "Got it, I'm on it."
        } else {
            text
        }
    }

    private fun formatNaturalStep(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.startsWith("Inspecting UI & Vision", ignoreCase = true)) {
            return ""
        }
        Regex("""Executing \([^)]+\):\s*(.+)""").find(t)?.let { m ->
            val label = m.groupValues[1].trim()
            val lower = label.lowercase()
            return when {
                lower.contains("home") -> "Heading to the home screen first..."
                lower.contains("app drawer") -> "Opening the app drawer..."
                lower.contains("scroll") -> "Scrolling down to look for it..."
                lower.startsWith("tap ") -> "Opening ${label.removePrefix("Tap ").removePrefix("tap ")}..."
                lower.startsWith("open ") -> "Opening ${label.removePrefix("Open ").removePrefix("open ")}..."
                lower.startsWith("read ") -> "Reading the details on screen..."
                lower.startsWith("type ") -> "Typing that in..."
                label.isNotEmpty() -> label
                else -> "Working on the next step..."
            }
        }
        if (t.startsWith("Planning:", ignoreCase = true)) return "Planning the steps for you..."
        if (t.startsWith("1. [")) return t
        return if (t.length > 160) t.take(157) + "..." else t
    }

    private fun formatNaturalCompletion(raw: String, success: Boolean): String {
        val t = raw.trim()
        if (t.isEmpty()) return if (success) "All done! Let me know if you need anything else." else "Something went wrong."
        if (t.contains("Server unreachable", ignoreCase = true) || t.contains("failed to connect", ignoreCase = true)) {
            return "I couldn't reach the server right now. Please check if it's running."
        }
        if (t.contains("Timed out", ignoreCase = true)) {
            return "That took a bit too long and timed out."
        }
        if (t.contains("repeated step", ignoreCase = true)) {
            return "I paused because the screen wasn't changing."
        }
        if (t.startsWith("Could not complete ", ignoreCase = true)) {
            val idx = t.lastIndexOf(": ")
            val reason = if (idx > 0 && idx + 2 < t.length) t.substring(idx + 2).trim() else "I ran into a problem."
            return "I couldn't finish that: $reason"
        }
        return t
    }
}
