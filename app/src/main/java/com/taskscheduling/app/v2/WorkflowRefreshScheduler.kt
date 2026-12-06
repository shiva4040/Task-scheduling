package com.taskscheduling.app.v2

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.data.repository.BotSettingsRepository
import com.taskscheduling.app.data.repository.WorkflowPersistenceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Schedules a silent 24-hour background refresh of recorded v2 workflows.
 * Only executes when the device screen is OFF (non-interactive) so the user is never disturbed.
 */
object WorkflowRefreshScheduler {

    const val ACTION_SILENT_REFRESH = "com.taskscheduling.app.ACTION_V2_SILENT_REFRESH"
    private const val REQUEST_CODE = 20262

    fun schedule24HourRefresh(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, WorkflowRefreshReceiver::class.java).apply {
            action = ACTION_SILENT_REFRESH
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerAt = System.currentTimeMillis() + AlarmManager.INTERVAL_DAY
        alarmManager.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            triggerAt,
            AlarmManager.INTERVAL_DAY,
            pendingIntent
        )
    }

    fun isScreenOff(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return !pm.isInteractive
    }
}

class WorkflowRefreshReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            WorkflowRefreshScheduler.schedule24HourRefresh(context)
            return
        }
        if (intent?.action != WorkflowRefreshScheduler.ACTION_SILENT_REFRESH) return

        // Never disturb the user while the screen is on
        if (!WorkflowRefreshScheduler.isScreenOff(context)) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val settings = BotSettingsRepository.getInstance(context).getPreferences()
                if (!settings.v2AiAgentEnabled) return@launch

                val repo = WorkflowPersistenceRepository.getInstance(context)
                val v2Workflows = repo.getAllWorkflows().filter { it.schemaVersion >= 2 && it.steps.isNotEmpty() }
                if (v2Workflows.isEmpty()) return@launch

                val service = TaskSchedulingAccessibilityService.instance
                val uiNodes = service?.captureUiNodes() ?: emptyList()
                val deviceCtx = DeviceContextProvider.collect(context)

                for (wf in v2Workflows) {
                    val payload = JSONObject().apply {
                        put("workflow_id", wf.id)
                        put("goal", wf.name)
                        put("steps", JSONArray().apply {
                            wf.steps.forEachIndexed { idx, s ->
                                put(
                                    V2StepHistoryItem(
                                        idx + 1,
                                        s.actionType.name,
                                        s.label,
                                        s.startX,
                                        s.startY,
                                        s.targetElement
                                    ).toJson()
                                )
                            }
                        })
                        put("device_context", deviceCtx.toJson())
                        put("ui_nodes", JSONArray().apply { uiNodes.forEach { put(it.toJson()) } })
                    }

                    val endpoint = "${settings.v2ServerUrl.trimEnd('/')}/v2/refresh-workflow"
                    val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 4000
                        readTimeout = 10000
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        if (settings.v2ServerToken.isNotBlank()) {
                            setRequestProperty("X-TS-Token", settings.v2ServerToken.trim())
                        }
                    }
                    conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else null)
                        ?.bufferedReader()?.readText().orEmpty()
                    conn.disconnect()

                    if (code in 200..299 && body.isNotBlank()) {
                        val json = JSONObject(body)
                        if (json.optBoolean("needs_update", false)) {
                            val updatedArr = json.optJSONArray("updated_steps")
                            if (updatedArr != null && updatedArr.length() == wf.steps.size) {
                                val updatedSteps = wf.steps.mapIndexed { i, oldStep ->
                                    val obj = updatedArr.getJSONObject(i)
                                    val nx = obj.optInt("x", oldStep.startX)
                                    val ny = obj.optInt("y", oldStep.startY)
                                    oldStep.copyWithSync(
                                        coordinate = oldStep.coordinate?.copy(x = nx, y = ny)
                                    )
                                }
                                repo.saveWorkflow(wf.copy(steps = updatedSteps, updatedAt = System.currentTimeMillis()))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Silent failure; will retry in next 24h window
            } finally {
                pendingResult.finish()
            }
        }
    }
}
