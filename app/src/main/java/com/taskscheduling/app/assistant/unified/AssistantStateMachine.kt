package com.taskscheduling.app.assistant.unified

import com.taskscheduling.app.assistant.AssistantLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single authoritative state machine for the unified AI Phone Assistant.
 */
enum class AssistantLifecycleState {
    IDLE,
    LISTENING,
    TRANSCRIBING,
    UNDERSTANDING,
    ACKNOWLEDGING,
    PLANNING,
    EXECUTING,
    VERIFYING,
    RECOVERING,
    RESPONDING,
    SPEAKING,
    CANCELLING,
    ERROR
}

data class StateTransitionRecord(
    val taskId: String,
    val from: AssistantLifecycleState,
    val to: AssistantLifecycleState,
    val reason: String,
    val timestampMs: Long = System.currentTimeMillis()
)

class AssistantStateMachine(
    initialState: AssistantLifecycleState = AssistantLifecycleState.IDLE
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<AssistantLifecycleState> = _state.asStateFlow()

    private val _history = mutableListOf<StateTransitionRecord>()
    val history: List<StateTransitionRecord> get() = synchronized(this) { _history.toList() }

    private var activeTaskId: String? = null

    private val allowedTransitions: Map<AssistantLifecycleState, Set<AssistantLifecycleState>> = mapOf(
        AssistantLifecycleState.IDLE to setOf(
            AssistantLifecycleState.LISTENING,
            AssistantLifecycleState.UNDERSTANDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.LISTENING to setOf(
            AssistantLifecycleState.TRANSCRIBING,
            AssistantLifecycleState.UNDERSTANDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.TRANSCRIBING to setOf(
            AssistantLifecycleState.UNDERSTANDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.UNDERSTANDING to setOf(
            AssistantLifecycleState.ACKNOWLEDGING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.PLANNING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.ACKNOWLEDGING to setOf(
            AssistantLifecycleState.PLANNING,
            AssistantLifecycleState.EXECUTING,
            AssistantLifecycleState.SPEAKING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.PLANNING to setOf(
            AssistantLifecycleState.EXECUTING,
            AssistantLifecycleState.VERIFYING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.RECOVERING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.EXECUTING to setOf(
            AssistantLifecycleState.VERIFYING,
            AssistantLifecycleState.RECOVERING,
            AssistantLifecycleState.PLANNING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.VERIFYING to setOf(
            AssistantLifecycleState.EXECUTING,
            AssistantLifecycleState.PLANNING,
            AssistantLifecycleState.RECOVERING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.RECOVERING to setOf(
            AssistantLifecycleState.PLANNING,
            AssistantLifecycleState.EXECUTING,
            AssistantLifecycleState.VERIFYING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.RESPONDING to setOf(
            AssistantLifecycleState.SPEAKING,
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.LISTENING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.SPEAKING to setOf(
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.LISTENING,
            AssistantLifecycleState.UNDERSTANDING,
            AssistantLifecycleState.CANCELLING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.CANCELLING to setOf(
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.LISTENING,
            AssistantLifecycleState.RESPONDING,
            AssistantLifecycleState.ERROR
        ),
        AssistantLifecycleState.ERROR to setOf(
            AssistantLifecycleState.IDLE,
            AssistantLifecycleState.LISTENING,
            AssistantLifecycleState.UNDERSTANDING
        )
    )

    @Synchronized
    fun beginTask(taskId: String) {
        activeTaskId = taskId
    }

    @Synchronized
    fun transition(
        to: AssistantLifecycleState,
        taskId: String,
        reason: String = ""
    ): Result<AssistantLifecycleState> {
        val current = _state.value
        if (current == to) return Result.success(to)

        // Reject stale task transitions when a newer task owns the state machine
        if (activeTaskId != null && activeTaskId != taskId && to != AssistantLifecycleState.CANCELLING) {
            val msg = "Rejected stale transition $current -> $to for task=$taskId (active=$activeTaskId)"
            AssistantLogger.w("StateMachine", msg)
            return Result.failure(IllegalStateException(msg))
        }

        val allowed = allowedTransitions[current].orEmpty()
        if (to !in allowed) {
            val msg = "Illegal transition $current -> $to for task=$taskId ($reason)"
            AssistantLogger.w("StateMachine", msg)
            return Result.failure(IllegalStateException(msg))
        }

        _state.value = to
        _history.add(StateTransitionRecord(taskId = taskId, from = current, to = to, reason = reason))
        if (_history.size > 200) _history.removeAt(0)
        AssistantLogger.i("StateMachine", "[$taskId] $current -> $to ($reason)")
        return Result.success(to)
    }
}
