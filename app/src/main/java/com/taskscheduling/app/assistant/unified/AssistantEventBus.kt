package com.taskscheduling.app.assistant.unified

import com.taskscheduling.app.assistant.AssistantLogger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class AssistantEventType {
    COMMAND_RECEIVED,
    INTENT_ROUTED,
    ACKNOWLEDGEMENT_GENERATED,
    PLAN_CREATED,
    ACTION_EXECUTED,
    OUTCOME_VERIFIED,
    RECOVERY_TRIGGERED,
    COMPLETION_GENERATED,
    TASK_CANCELLED,
    ERROR_OCCURRED
}

data class AssistantEvent(
    val taskId: String,
    val sequence: Long,
    val type: AssistantEventType,
    val timestampMs: Long = System.currentTimeMillis(),
    val payload: Map<String, String> = emptyMap()
)

/**
 * Typed event bus with per-taskId monotonic sequence guards and stale-task rejection.
 */
class AssistantEventBus {
    private val _events = MutableSharedFlow<AssistantEvent>(replay = 0, extraBufferCapacity = 64)
    val events: SharedFlow<AssistantEvent> = _events.asSharedFlow()

    private val sequenceCounters = ConcurrentHashMap<String, AtomicLong>()
    private val lastProcessedSequence = ConcurrentHashMap<String, Long>()
    private val cancelledTasks = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var currentActiveTaskId: String? = null
        private set

    fun startNewTask(taskId: String) {
        currentActiveTaskId = taskId
        sequenceCounters.putIfAbsent(taskId, AtomicLong(0L))
    }

    fun markTaskCancelled(taskId: String) {
        cancelledTasks.add(taskId)
    }

    fun isTaskValid(taskId: String): Boolean {
        return !cancelledTasks.contains(taskId) && (currentActiveTaskId == null || currentActiveTaskId == taskId)
    }

    fun nextSequence(taskId: String): Long {
        return sequenceCounters.computeIfAbsent(taskId) { AtomicLong(0L) }.incrementAndGet()
    }

    fun emit(
        taskId: String,
        type: AssistantEventType,
        payload: Map<String, String> = emptyMap(),
        sequence: Long = nextSequence(taskId)
    ): Boolean {
        if (type != AssistantEventType.TASK_CANCELLED && !isTaskValid(taskId)) {
            AssistantLogger.w("EventBus", "Rejected stale/cancelled event $type for task=$taskId")
            return false
        }
        val prev = lastProcessedSequence[taskId] ?: 0L
        if (sequence <= prev) {
            AssistantLogger.w("EventBus", "Rejected duplicate/out-of-order seq=$sequence (last=$prev) for task=$taskId")
            return false
        }
        lastProcessedSequence[taskId] = sequence
        return _events.tryEmit(
            AssistantEvent(
                taskId = taskId,
                sequence = sequence,
                type = type,
                payload = payload
            )
        )
    }
}
