package com.taskscheduling.app.assistant.unified

import java.util.concurrent.ConcurrentHashMap

data class TaskTrace(
    val taskId: String,
    val goal: String,
    val startedAtMs: Long = System.currentTimeMillis(),
    val stageLatenciesMs: MutableMap<String, Long> = ConcurrentHashMap(),
    val notes: MutableList<String> = mutableListOf(),
    var finalStatus: ExecutionStatus? = null,
    var totalDurationMs: Long = 0L
)

/**
 * Collects per-taskId stage latencies (STT, routing, planning, perception, execution, verification, TTS)
 * and structured execution notes without logging secrets or tokens.
 */
class ExecutionObservability {
    private val traces = ConcurrentHashMap<String, TaskTrace>()

    fun startTrace(taskId: String, goal: String): TaskTrace {
        val trace = TaskTrace(taskId = taskId, goal = goal)
        traces[taskId] = trace
        return trace
    }

    fun recordStageLatency(taskId: String, stage: String, durationMs: Long) {
        traces[taskId]?.stageLatenciesMs?.put(stage, durationMs)
    }

    fun recordNote(taskId: String, note: String) {
        traces[taskId]?.notes?.add(note)
    }

    fun finishTrace(taskId: String, status: ExecutionStatus) {
        traces[taskId]?.let { t ->
            t.finalStatus = status
            t.totalDurationMs = System.currentTimeMillis() - t.startedAtMs
        }
    }

    fun getTrace(taskId: String): TaskTrace? = traces[taskId]
}
