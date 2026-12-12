package com.taskscheduling.app.feature.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.assistant.AssistantChatMessage
import com.taskscheduling.app.ui.theme.AppTheme
import com.taskscheduling.app.ui.theme.GlassCyan
import com.taskscheduling.app.ui.theme.GlassEmerald
import com.taskscheduling.app.ui.theme.GlassIndigo
import com.taskscheduling.app.voice.SpeechEngineError
import com.taskscheduling.app.voice.SpeechEngineListener
import com.taskscheduling.app.voice.WhisperCppSpeechRecognitionEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onNavigateToExecution: (String) -> Unit,
    onNavigateToBuilder: (String?) -> Unit,
    onNavigateToVoice: () -> Unit,
    onNavigateToAssistant: () -> Unit,
    onNavigateToAiPreview: () -> Unit,
    onNavigateToTasks: () -> Unit = {},
    onNavigateToProfile: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val activities by viewModel.activities.collectAsState()
    val colors = AppTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val controller = TaskSchedulingAccessibilityService.instance?.assistantController
    val fallbackMessages = remember {
        MutableStateFlow(
            listOf(
                AssistantChatMessage(
                    isUser = false,
                    text = "Hi! Tap the mic or type any command (e.g. \"Change my wallpaper\" or \"Open Bluetooth\")."
                )
            )
        )
    }
    val chatMessages by (controller?.chatMessages ?: fallbackMessages).collectAsState()

    val whisperEngine = remember(context) { WhisperCppSpeechRecognitionEngine.getInstance(context) }
    var isMicListening by remember { mutableStateOf(false) }
    var committedSpeechPrefix by remember { mutableStateOf("") }

    fun startWhisperMic() {
        committedSpeechPrefix = uiState.commandText.trim()
        scope.launch {
            if (!whisperEngine.isModelLoaded) {
                whisperEngine.initialize()
            }
            val started = whisperEngine.startListening(
                object : SpeechEngineListener {
                    override fun onReady() {
                        isMicListening = true
                    }

                    override fun onBeginningOfSpeech() {}

                    override fun onPartialResult(hypothesis: String) {
                        val clean = hypothesis.trim()
                        if (clean.isNotEmpty()) {
                            val combined = if (committedSpeechPrefix.isEmpty()) clean else "$committedSpeechPrefix $clean"
                            viewModel.onCommandChange(combined)
                        }
                    }

                    override fun onResult(recognizedText: String) {
                        val clean = recognizedText.trim()
                        if (clean.isNotEmpty()) {
                            val combined = if (committedSpeechPrefix.isEmpty()) clean else "$committedSpeechPrefix $clean"
                            committedSpeechPrefix = combined
                            viewModel.onCommandChange(combined)
                        }
                    }

                    override fun onError(error: SpeechEngineError) {
                        isMicListening = false
                    }

                    override fun onStopped() {
                        isMicListening = false
                    }
                },
                continuous = true
            )
            if (started) isMicListening = true
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startWhisperMic()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (isMicListening) {
                whisperEngine.stopListening()
            }
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(chatMessages.size) {
        if (chatMessages.isNotEmpty()) {
            listState.animateScrollToItem(chatMessages.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Minimal Chatbot Header (no three-dot menu)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Task Scheduling",
                    color = colors.textPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (uiState.isNetworkConnected) GlassEmerald else colors.textTertiary)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (uiState.isNetworkConnected) "ONLINE" else "OFFLINE",
                    color = if (uiState.isNetworkConnected) GlassEmerald else colors.textSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Main Chatbot Feed (Live AI Steps & Conversation)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(chatMessages) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.isUser) Arrangement.End else Arrangement.Start
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (msg.isUser) GlassIndigo.copy(alpha = 0.25f) else colors.surfaceSecondary
                            )
                            .border(
                                1.dp,
                                if (msg.isUser) GlassIndigo.copy(alpha = 0.5f) else colors.borderSubtle,
                                RoundedCornerShape(14.dp)
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = msg.text,
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            lineHeight = 19.sp
                        )
                    }
                }
            }
        }

        // Dynamic Recent Questions / Commands (replaces static MockDataProvider history)
        val recentQuestions = chatMessages.filter { it.isUser }.map { it.text }.distinct().takeLast(3).reversed()
        if (recentQuestions.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Recent Questions",
                color = colors.textTertiary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                recentQuestions.forEach { q ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surfaceSecondary)
                            .clickable { viewModel.onCommandChange(q) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = q,
                            color = colors.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "RE-RUN",
                            color = GlassCyan,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Bottom Chatbot Input Bar (Type + Send + Mic Mute + Live Continuous Whisper Mic)
        var isMicMuted by remember { mutableStateOf(false) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = uiState.commandText,
                onValueChange = { viewModel.onCommandChange(it) },
                placeholder = {
                    Text(
                        if (isMicMuted) "Mic muted" else if (isMicListening) "Listening (Whisper live)..." else "Type or speak a command...",
                        fontSize = 13.sp
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (isMicListening) Color(0xFFEF4444) else GlassCyan,
                    unfocusedBorderColor = if (isMicListening) Color(0xFFEF4444) else colors.borderSubtle,
                    focusedTextColor = colors.textPrimary,
                    unfocusedTextColor = colors.textPrimary
                ),
                modifier = Modifier.weight(1f)
            )

            IconButton(
                onClick = {
                    isMicMuted = !isMicMuted
                    if (isMicMuted && isMicListening) {
                        whisperEngine.stopListening()
                        isMicListening = false
                    }
                },
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (isMicMuted) Color(0xFFEF4444).copy(alpha = 0.22f) else colors.surfaceSecondary)
                    .border(1.dp, if (isMicMuted) Color(0xFFEF4444) else colors.borderSubtle, CircleShape)
            ) {
                Icon(
                    imageVector = if (isMicMuted) Icons.Default.MicOff else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (isMicMuted) "Unmute mic" else "Mute mic",
                    tint = if (isMicMuted) Color(0xFFEF4444) else colors.textSecondary
                )
            }

            IconButton(
                onClick = {
                    if (isMicListening) {
                        whisperEngine.stopListening()
                        isMicListening = false
                    }
                    val cmd = uiState.commandText.trim()
                    if (cmd.isNotEmpty()) {
                        val liveController = TaskSchedulingAccessibilityService.instance?.assistantController
                        if (liveController != null) {
                            viewModel.onCommandChange("")
                            committedSpeechPrefix = ""
                            liveController.processCommand(cmd)
                        } else {
                            android.widget.Toast.makeText(
                                context,
                                "Please enable Task Scheduling Accessibility Service first",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(GlassIndigo)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send command",
                    tint = colors.textPrimary
                )
            }

            IconButton(
                onClick = {
                    if (isMicMuted) {
                        isMicMuted = false
                    }
                    if (isMicListening) {
                        whisperEngine.stopListening()
                        isMicListening = false
                    } else {
                        val hasMic = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasMic) {
                            startWhisperMic()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                },
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(if (isMicListening) Color(0xFFEF4444).copy(alpha = 0.22f) else GlassCyan.copy(alpha = 0.2f))
                    .border(1.dp, if (isMicListening) Color(0xFFEF4444) else GlassCyan, CircleShape)
            ) {
                Icon(
                    imageVector = if (isMicListening) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = if (isMicListening) "Stop listening" else "Voice input",
                    tint = if (isMicListening) Color(0xFFEF4444) else GlassCyan
                )
            }
        }
    }
}
