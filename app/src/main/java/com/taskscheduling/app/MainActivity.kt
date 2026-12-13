package com.taskscheduling.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.taskscheduling.app.accessibility.AccessibilityUtils
import com.taskscheduling.app.data.repository.BotSettingsRepository
import com.taskscheduling.app.domain.model.TaskCategory
import com.taskscheduling.app.domain.model.TaskDraft
import com.taskscheduling.app.domain.model.TaskPriority
import com.taskscheduling.app.domain.model.TaskRecurrence
import com.taskscheduling.app.ui.navigation.NavigationTarget
import com.taskscheduling.app.update.AutoUpdatePromptDialog

class MainActivity : ComponentActivity() {
    private val navigationTargetState = mutableStateOf<NavigationTarget?>(null)
    private val hasOverlayPermissionState = mutableStateOf(false)
    private val hasAccessibilityState = mutableStateOf(false)

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshSpecialPermissionStates()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        requestMissingRuntimePermissions()
        refreshSpecialPermissionStates()

        setContent {
            TaskSchedulingApp(
                navigationTargetState = navigationTargetState
            )
            AutoUpdatePromptDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSpecialPermissionStates()
    }

    private fun requestMissingRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            runtimePermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun refreshSpecialPermissionStates() {
        hasOverlayPermissionState.value = Settings.canDrawOverlays(this)
        hasAccessibilityState.value = AccessibilityUtils.isAccessibilityServiceEnabled(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val destination = intent.getStringExtra("navigate_to") ?: return
        when (destination) {
            "add_edit_task" -> {
                val title = intent.getStringExtra("draft_title") ?: ""
                val dueDate = intent.getStringExtra("draft_due_date")
                val dueTime = intent.getStringExtra("draft_due_time")
                val hasDueTime = intent.getBooleanExtra("draft_has_due_time", dueTime != null)
                val priorityStr = intent.getStringExtra("draft_priority")
                val categoryStr = intent.getStringExtra("draft_category")
                val recurrenceStr = intent.getStringExtra("draft_recurrence")
                val reminderOffset = if (intent.hasExtra("draft_reminder_offset")) intent.getIntExtra("draft_reminder_offset", 0) else null
                val hasReminder = intent.getBooleanExtra("draft_has_reminder", reminderOffset != null)

                val priority = try {
                    if (priorityStr != null) TaskPriority.valueOf(priorityStr) else TaskPriority.MEDIUM
                } catch (e: Exception) { TaskPriority.MEDIUM }

                val category = try {
                    if (categoryStr != null) TaskCategory.valueOf(categoryStr) else TaskCategory.CUSTOM
                } catch (e: Exception) { TaskCategory.CUSTOM }

                val recurrence = try {
                    if (recurrenceStr != null) TaskRecurrence.valueOf(recurrenceStr) else TaskRecurrence.NONE
                } catch (e: Exception) { TaskRecurrence.NONE }

                val draft = TaskDraft(
                    title = title,
                    dueDate = dueDate,
                    dueTime = dueTime,
                    hasDueTime = hasDueTime,
                    priority = priority,
                    category = category,
                    recurrence = recurrence,
                    reminderOffsetMinutes = reminderOffset,
                    hasReminder = hasReminder
                )
                navigationTargetState.value = NavigationTarget.AddTask(draft)
            }
            "tasks" -> {
                val tab = intent.getStringExtra("tasks_tab") ?: "ALL"
                navigationTargetState.value = NavigationTarget.Tasks(tab)
            }
            "edit_task" -> {
                val taskId = intent.getStringExtra("task_id")
                if (taskId != null) {
                    navigationTargetState.value = NavigationTarget.EditTask(taskId)
                }
            }
            "diagnostics" -> {
                navigationTargetState.value = NavigationTarget.Diagnostics
            }
            "bot_settings" -> {
                navigationTargetState.value = NavigationTarget.BotSettings
            }
        }
    }
}
