package com.taskscheduling.app.feature.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForwardIos
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.taskscheduling.app.accessibility.TaskSchedulingAccessibilityService
import com.taskscheduling.app.data.repository.BotSettingsRepository
import com.taskscheduling.app.data.repository.SettingsRepository
import com.taskscheduling.app.v2.DeviceContextProvider
import com.taskscheduling.app.v2.V2ServerClient
import com.taskscheduling.app.v2.V2ServerDiscovery
import com.taskscheduling.app.domain.model.AppSettings
import com.taskscheduling.app.domain.model.ThemeMode
import com.taskscheduling.app.ui.theme.AccentEmerald
import com.taskscheduling.app.ui.theme.AppTheme
import com.taskscheduling.app.ui.theme.Glass3DButton
import com.taskscheduling.app.ui.theme.GlassCard
import com.taskscheduling.app.ui.theme.GlassCyan
import com.taskscheduling.app.ui.theme.GlassEmerald
import com.taskscheduling.app.ui.theme.GlassFilterChip
import com.taskscheduling.app.ui.theme.GlassIndigo
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    val appSettings: StateFlow<AppSettings> = settingsRepository.getAppSettings()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    fun updateSettings(newSettings: AppSettings) {
        viewModelScope.launch {
            settingsRepository.updateAppSettings(newSettings)
        }
    }
}

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onNavigateToOnboarding: () -> Unit = {},
    onNavigateToDiagnosticCenter: () -> Unit = {},
    onNavigateToBotSettings: () -> Unit = {},
    onNavigateToProfile: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val settings by viewModel.appSettings.collectAsState()
    val context = LocalContext.current
    val colors = AppTheme.colors
    val isAccessibilityActive = TaskSchedulingAccessibilityService.instance != null

    // Overflow menu & dialog states
    var showOptionsMenu by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }

    // Expanded section toggles
    var isAppearanceExpanded by remember { mutableStateOf(true) }
    var isGeneralExpanded by remember { mutableStateOf(false) }
    var isVoiceExpanded by remember { mutableStateOf(false) }
    var isAccessibilityExpanded by remember { mutableStateOf(false) }
    var isAssistantExpanded by remember { mutableStateOf(false) }
    var isStorageExpanded by remember { mutableStateOf(false) }
    var isAboutExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Header with working three-dot overflow menu
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Settings",
                    color = colors.textPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "App preferences & configuration",
                    color = colors.textSecondary,
                    fontSize = 12.5.sp
                )
            }
        }

        // 1b. Dedicated v2.1 Laptop Server Connection Card (Top of Settings)
        val botRepo = remember { BotSettingsRepository.getInstance(context) }
        val botPrefs by botRepo.botPreferences.collectAsState()
        val scope = rememberCoroutineScope()
        val v2Client = remember { V2ServerClient() }
        var serverToken by remember(botPrefs.v2ServerToken) { mutableStateOf(botPrefs.v2ServerToken) }
        var serverUrl by remember(botPrefs.v2ServerUrl) { mutableStateOf(botPrefs.v2ServerUrl) }
        var geminiApiKey by remember(botPrefs.geminiApiKey) { mutableStateOf(botPrefs.geminiApiKey) }
        val directGeminiClient = remember { com.taskscheduling.app.v2.DirectGeminiClient() }
        var geminiStatus by remember {
            mutableStateOf(
                if (botPrefs.geminiApiKey.isNotBlank()) "Key saved • Tap Test Gemini API"
                else "Paste your Gemini API key and tap Test Gemini API"
            )
        }
        var geminiConnected by remember { mutableStateOf(false) }
        var serverStatus by remember { mutableStateOf("Tap Test Server or Auto-Find") }
        var isConnected by remember { mutableStateOf(false) }

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "AI Laptop Server",
                        color = colors.textPrimary,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isConnected) "CONNECTED" else "DISCONNECTED",
                        color = if (isConnected) GlassEmerald else colors.textTertiary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = serverToken,
                    onValueChange = {
                        serverToken = it
                        botRepo.updatePreferences(botPrefs.copy(v2ServerToken = it.trim()))
                    },
                    label = { Text("Pairing Token (X-TS-Token)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = {
                        serverUrl = it
                        botRepo.updatePreferences(botPrefs.copy(v2ServerUrl = it.trim()))
                    },
                    label = { Text("Server URL (e.g. http://192.168.31.74:8000)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))
                Text(text = serverStatus, color = colors.textSecondary, fontSize = 11.5.sp)
                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Glass3DButton(
                        text = "Auto-Find",
                        onClick = {
                            scope.launch {
                                serverStatus = "Searching Wi-Fi..."
                                val res = V2ServerDiscovery.discoverServerUrl(expectedToken = serverToken.trim())
                                res.fold(
                                    onSuccess = { url ->
                                        serverUrl = url
                                        botRepo.updatePreferences(botPrefs.copy(v2ServerUrl = url, v2ServerToken = serverToken.trim()))
                                        val dev = DeviceContextProvider.collect(context)
                                        v2Client.registerDevice(url, dev, serverToken.trim())
                                        isConnected = true
                                        serverStatus = "Connected: $url (${dev.model})"
                                    },
                                    onFailure = { err ->
                                        isConnected = false
                                        serverStatus = "Not found (${err.message ?: "timeout"})"
                                    }
                                )
                            }
                        }
                    )
                    Glass3DButton(
                        text = "Test Server",
                        onClick = {
                            scope.launch {
                                serverStatus = "Checking..."
                                val cleanUrl = serverUrl.trim()
                                val res = v2Client.checkHealth(cleanUrl)
                                res.fold(
                                    onSuccess = { info ->
                                        val dev = DeviceContextProvider.collect(context)
                                        v2Client.registerDevice(cleanUrl, dev, serverToken.trim())
                                        isConnected = true
                                        serverStatus = "Connected (v${info.version} • ${info.modelMode})"
                                    },
                                    onFailure = {
                                        isConnected = false
                                        serverStatus = "Offline / Unreachable"
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }

        // 1b-2. Dedicated Direct Gemini API Box (No Local Server Required)
        val isDirectActive = botPrefs.v2ModelMode.equals("direct_gemini", ignoreCase = true)
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Direct Gemini API (No Server)",
                        color = colors.textPrimary,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when {
                            geminiConnected -> "CONNECTED"
                            isDirectActive && geminiApiKey.isNotBlank() -> "ACTIVE"
                            else -> "NOT TESTED"
                        },
                        color = when {
                            geminiConnected -> GlassEmerald
                            isDirectActive && geminiApiKey.isNotBlank() -> GlassEmerald
                            else -> colors.textTertiary
                        },
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = geminiApiKey,
                    onValueChange = {
                        geminiApiKey = it
                        geminiConnected = false
                        botRepo.updatePreferences(
                            botPrefs.copy(
                                geminiApiKey = it.trim(),
                                v2ModelMode = "direct_gemini"
                            )
                        )
                    },
                    label = { Text("Gemini API Key (Hidden)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))
                Text(text = geminiStatus, color = colors.textSecondary, fontSize = 11.5.sp)
                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Glass3DButton(
                        text = "Test Gemini API",
                        onClick = {
                            scope.launch {
                                val cleanKey = geminiApiKey.trim()
                                if (cleanKey.isBlank()) {
                                    geminiConnected = false
                                    geminiStatus = "Enter your Gemini API key first"
                                    return@launch
                                }
                                botRepo.updatePreferences(
                                    botPrefs.copy(
                                        geminiApiKey = cleanKey,
                                        v2ModelMode = "direct_gemini"
                                    )
                                )
                                geminiStatus = "Testing Gemini API..."
                                val res = directGeminiClient.testConnection(cleanKey)
                                res.fold(
                                    onSuccess = { msg ->
                                        geminiConnected = true
                                        geminiStatus = msg
                                    },
                                    onFailure = { err ->
                                        geminiConnected = false
                                        geminiStatus = "Failed: ${err.message ?: "Unknown error"}"
                                    }
                                )
                            }
                        }
                    )
                    Glass3DButton(
                        text = if (isDirectActive) "Mode: Direct" else "Use Direct API",
                        onClick = {
                            botRepo.updatePreferences(
                                botPrefs.copy(
                                    geminiApiKey = geminiApiKey.trim(),
                                    v2ModelMode = "direct_gemini"
                                )
                            )
                            geminiStatus = if (geminiApiKey.isNotBlank()) {
                                "Direct Gemini API mode enabled (local server bypassed)"
                            } else {
                                "Direct mode selected • Paste API key above"
                            }
                        }
                    )
                }
            }
        }

        // 1c. Dedicated App Version Box & In-App Update Installer
        val installedPkgInfo = remember {
            try {
                context.packageManager.getPackageInfo(context.packageName, 0)
            } catch (_: Exception) {
                null
            }
        }
        val installedVersionName = installedPkgInfo?.versionName ?: "2.2.4"
        var updateStatus by remember { mutableStateOf("Installed: v$installedVersionName") }
        var latestApkUrl by remember { mutableStateOf("https://github.com/shiva4040/Task-scheduling/releases/latest/download/TaskScheduling.apk") }
        var downloadProgress by remember { mutableStateOf<Float?>(null) }
        var downloadedApkFile by remember { mutableStateOf<java.io.File?>(null) }

        fun installDownloadedApk(apkFile: java.io.File) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    !context.packageManager.canRequestPackageInstalls()
                ) {
                    updateStatus = "Allow 'Install unknown apps' for Task Scheduling, then tap Install Update again."
                    val permIntent = Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
                    context.startActivity(permIntent)
                    return
                }
                val apkUri = androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(installIntent)
            } catch (e: Exception) {
                updateStatus = "Install failed: ${e.message}"
            }
        }

        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "App Version & Updates",
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(GlassIndigo.copy(alpha = 0.2f))
                            .border(1.dp, GlassCyan.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "v$installedVersionName",
                            color = GlassCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = updateStatus, color = colors.textSecondary, fontSize = 12.sp)
                if (downloadProgress != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { downloadProgress ?: 0f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Glass3DButton(
                        text = "Check Update",
                        onClick = {
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                try {
                                    val conn = (java.net.URL("https://api.github.com/repos/shiva4040/Task-scheduling/releases/latest").openConnection() as java.net.HttpURLConnection).apply {
                                        connectTimeout = 5000
                                        readTimeout = 5000
                                    }
                                    val body = conn.inputStream.bufferedReader().readText()
                                    conn.disconnect()
                                    val json = org.json.JSONObject(body)
                                    val tag = json.optString("tag_name", "latest")
                                    val assets = json.optJSONArray("assets")
                                    if (assets != null) {
                                        for (i in 0 until assets.length()) {
                                            val a = assets.getJSONObject(i)
                                            if (a.optString("name").endsWith(".apk")) {
                                                latestApkUrl = a.optString("browser_download_url", latestApkUrl)
                                                break
                                            }
                                        }
                                    }
                                    updateStatus = "Latest available: $tag"
                                } catch (_: Exception) {
                                    // Fallback to GitHub web redirect when api.github.com is rate-limited
                                    try {
                                        val webConn = (java.net.URL("https://github.com/shiva4040/Task-scheduling/releases/latest").openConnection() as java.net.HttpURLConnection).apply {
                                            instanceFollowRedirects = false
                                            connectTimeout = 5000
                                            readTimeout = 5000
                                        }
                                        val loc = webConn.getHeaderField("Location").orEmpty()
                                        webConn.disconnect()
                                        val tag = loc.substringAfterLast("/tag/", "").ifBlank { "latest" }
                                        latestApkUrl = "https://github.com/shiva4040/Task-scheduling/releases/latest/download/TaskScheduling.apk"
                                        updateStatus = if (tag != "latest") "Latest available: $tag" else "Ready to download latest APK"
                                    } catch (_: Exception) {
                                        updateStatus = "Could not check (offline)"
                                    }
                                }
                            }
                        }
                    )
                    if (downloadedApkFile?.exists() == true && downloadProgress == null) {
                        Glass3DButton(
                            text = "Install Update",
                            onClick = { downloadedApkFile?.let { installDownloadedApk(it) } }
                        )
                    } else {
                        Glass3DButton(
                            text = if (downloadProgress != null) "Downloading..." else "Download & Update",
                            onClick = {
                                if (downloadProgress != null) return@Glass3DButton
                                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                    try {
                                        downloadProgress = 0.01f
                                        updateStatus = "Downloading TaskScheduling.apk inside app..."
                                        val updatesDir = java.io.File(context.cacheDir, "updates").apply { mkdirs() }
                                        val tmpFile = java.io.File(updatesDir, "TaskScheduling.apk.tmp")
                                        val outFile = java.io.File(updatesDir, "TaskScheduling.apk")
                                        if (tmpFile.exists()) tmpFile.delete()

                                        // Follow cross-host GitHub -> objects.githubusercontent.com 302 redirects manually
                                        var currentUrl = latestApkUrl
                                        var conn: java.net.HttpURLConnection? = null
                                        for (hop in 0..8) {
                                            val c = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                                                instanceFollowRedirects = false
                                                connectTimeout = 10000
                                                readTimeout = 30000
                                                setRequestProperty("User-Agent", "TaskScheduling-Android")
                                            }
                                            val code = c.responseCode
                                            if (code in 300..399) {
                                                val loc = c.getHeaderField("Location")
                                                c.disconnect()
                                                if (loc.isNullOrBlank()) throw IllegalStateException("Empty redirect location")
                                                currentUrl = java.net.URL(java.net.URL(currentUrl), loc).toString()
                                            } else if (code in 200..299) {
                                                conn = c
                                                break
                                            } else {
                                                c.disconnect()
                                                throw IllegalStateException("HTTP $code")
                                            }
                                        }
                                        val activeConn = conn ?: throw IllegalStateException("Too many redirects")
                                        val total = activeConn.contentLengthLong.coerceAtLeast(1L)
                                        activeConn.inputStream.use { input ->
                                            tmpFile.outputStream().use { output ->
                                                val buf = ByteArray(16 * 1024)
                                                var readSum = 0L
                                                while (true) {
                                                    val n = input.read(buf)
                                                    if (n <= 0) break
                                                    output.write(buf, 0, n)
                                                    readSum += n
                                                    val pct = (readSum.toFloat() / total.toFloat()).coerceIn(0.01f, 0.99f)
                                                    downloadProgress = pct
                                                    updateStatus = "Downloading: ${(pct * 100).toInt()}%"
                                                }
                                            }
                                        }
                                        activeConn.disconnect()

                                        // Verify downloaded file is a valid APK (PK zip header & > 500KB)
                                        val header = ByteArray(2)
                                        tmpFile.inputStream().use { it.read(header) }
                                        val isValidApk = tmpFile.length() > 500_000L && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
                                        if (!isValidApk) {
                                            tmpFile.delete()
                                            throw IllegalStateException("Downloaded file is not a valid APK (${tmpFile.length()} bytes)")
                                        }
                                        if (outFile.exists()) outFile.delete()
                                        tmpFile.renameTo(outFile)

                                        downloadedApkFile = outFile
                                        downloadProgress = null
                                        updateStatus = "Download complete! Tap Install Update."
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                            installDownloadedApk(outFile)
                                        }
                                    } catch (e: Exception) {
                                        downloadProgress = null
                                        updateStatus = "Download failed: ${e.message ?: "Network error"}"
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

        // 2. User Profile Card -> opens Profile screen
        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onNavigateToProfile)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(GlassIndigo, GlassCyan))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Person,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column {
                        Text(
                            text = settings.userName.ifBlank { "Shiva" },
                            color = colors.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Tap to view profile & local account",
                            color = GlassIndigo,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos,
                    contentDescription = null,
                    tint = colors.textTertiary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        // 3. Appearance & Theme (Deeply Configurable)
        SettingsCollapsibleSection(
            icon = Icons.Default.Palette,
            title = "Appearance & Theme",
            subtitle = "Theme (${settings.themeMode.name.lowercase().replaceFirstChar { it.uppercase() }}), accent & display",
            isExpanded = isAppearanceExpanded,
            onToggle = { isAppearanceExpanded = !isAppearanceExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // Theme selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Application Theme:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            ThemeMode.LIGHT to "Light (White-First)",
                            ThemeMode.DARK to "Dark (Deep Charcoal)",
                            ThemeMode.SYSTEM to "System Default"
                        ).forEach { (mode, label) ->
                            GlassFilterChip(
                                selected = settings.themeMode == mode,
                                onClick = { viewModel.updateSettings(settings.copy(themeMode = mode)) },
                                label = label,
                                accentColor = GlassIndigo
                            )
                        }
                    }
                }

                // Accent Color Selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Accent Color:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Indigo", "Cyan", "Emerald", "Rose", "Amber").forEach { accent ->
                            GlassFilterChip(
                                selected = settings.accentColorName.equals(accent, ignoreCase = true),
                                onClick = { viewModel.updateSettings(settings.copy(accentColorName = accent)) },
                                label = accent,
                                accentColor = when (accent) {
                                    "Cyan" -> GlassCyan
                                    "Emerald" -> GlassEmerald
                                    "Rose" -> Color(0xFFF43F5E)
                                    "Amber" -> Color(0xFFF59E0B)
                                    else -> GlassIndigo
                                }
                            )
                        }
                    }
                }

                // Font Scale Selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Display Font Scale:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            1.0f to "Standard (1.0x)",
                            1.15f to "Large (1.15x)"
                        ).forEach { (scale, label) ->
                            GlassFilterChip(
                                selected = kotlin.math.abs(settings.fontSizeScale - scale) < 0.05f,
                                onClick = { viewModel.updateSettings(settings.copy(fontSizeScale = scale)) },
                                label = label,
                                accentColor = GlassIndigo
                            )
                        }
                    }
                }

                // Reduced Motion Switch
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Reduced Motion",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Minimizes animations across tabs, dialogs, and orb",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.reducedMotion,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(reducedMotion = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }

                // Reset Appearance Button
                Glass3DButton(
                    text = "Reset Appearance Defaults",
                    onClick = {
                        viewModel.updateSettings(
                            settings.copy(
                                themeMode = ThemeMode.LIGHT,
                                accentColorName = "Indigo",
                                fontSizeScale = 1.0f,
                                reducedMotion = false
                            )
                        )
                    },
                    isSecondary = true,
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = 36.dp
                )
            }
        }

        // 4. General App Preferences
        SettingsCollapsibleSection(
            icon = Icons.Default.Settings,
            title = "General",
            subtitle = "Speed (${settings.executionSpeed}x), confirmations & safety",
            isExpanded = isGeneralExpanded,
            onToggle = { isGeneralExpanded = !isGeneralExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // Execution speed multiplier
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Execution Speed Multiplier",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "${settings.executionSpeed}x",
                            color = GlassIndigo,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Slider(
                        value = settings.executionSpeed,
                        onValueChange = { viewModel.updateSettings(settings.copy(executionSpeed = it)) },
                        valueRange = 0.5f..2.5f,
                        steps = 3,
                        colors = SliderDefaults.colors(
                            thumbColor = GlassIndigo,
                            activeTrackColor = GlassIndigo
                        )
                    )
                }

                // Stop on first error
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Stop On First Error",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Aborts workflow if a gesture fails or target is missing",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.stopOnError,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(stopOnError = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }

                // Confirm before execution
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Confirm Before Execution",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Prompts confirmation dialog before running gestures",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.confirmBeforeExecution,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(confirmBeforeExecution = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }

                // Haptic feedback
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Haptic Touch Feedback",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Subtle tactile response on taps and speech recognition triggers",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.hapticFeedbackEnabled,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(hapticFeedbackEnabled = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }

                // Auto-clear completed tasks
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Auto-Archive Completed Tasks",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Automatically moves finished tasks to history log",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.autoClearCompletedTasks,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(autoClearCompletedTasks = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }
            }
        }

        // 5. Voice & Speech Recognition
        SettingsCollapsibleSection(
            icon = Icons.Default.Mic,
            title = "Voice & Speech",
            subtitle = "${settings.speechEngine.replace("_", " ")} (100% Offline)",
            isExpanded = isVoiceExpanded,
            onToggle = { isVoiceExpanded = !isVoiceExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Select Speech Recognition Engine:",
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "WHISPER_LARGE_V3_TURBO" to "Whisper.cpp (Optimal)",
                        "SHERPA_ONNX" to "Sherpa-ONNX (Fallback)",
                        "VOSK" to "Vosk (Legacy)"
                    ).forEach { (engineKey, label) ->
                        GlassFilterChip(
                            selected = settings.speechEngine == engineKey,
                            onClick = { viewModel.updateSettings(settings.copy(speechEngine = engineKey)) },
                            label = label,
                            accentColor = GlassIndigo
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(GlassEmerald.copy(alpha = 0.08f))
                        .border(1.dp, GlassEmerald.copy(alpha = 0.25f), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "✓ 100% On-Device Offline Processing\nZero audio frames sent to external cloud servers. Calibrated for Samsung Galaxy Tab A9 hardware acceleration.",
                        color = colors.textPrimary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Glass3DButton(
                        text = "Test Recognition",
                        onClick = onNavigateToDiagnosticCenter,
                        accentColor = GlassIndigo,
                        modifier = Modifier.weight(1f),
                        minHeight = 36.dp
                    )
                    Glass3DButton(
                        text = "Bot Settings",
                        onClick = onNavigateToBotSettings,
                        isSecondary = true,
                        modifier = Modifier.weight(1f),
                        minHeight = 36.dp
                    )
                }
            }
        }

        // 6. Automation & Accessibility
        SettingsCollapsibleSection(
            icon = Icons.Default.Accessibility,
            title = "Automation",
            subtitle = "Delay (${settings.stepDelayMs}ms), timeouts & service status",
            isExpanded = isAccessibilityExpanded,
            onToggle = { isAccessibilityExpanded = !isAccessibilityExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Step Delay
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Inter-Step Gesture Delay:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(200L to "Fast (200ms)", 500L to "Normal (500ms)", 1000L to "Slow (1.0s)").forEach { (delay, label) ->
                            GlassFilterChip(
                                selected = settings.stepDelayMs == delay,
                                onClick = { viewModel.updateSettings(settings.copy(stepDelayMs = delay)) },
                                label = label,
                                accentColor = GlassIndigo
                            )
                        }
                    }
                }

                // Step Timeout
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Maximum Step Timeout:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(10 to "10s", 15 to "15s (Default)", 30 to "30s").forEach { (timeout, label) ->
                            GlassFilterChip(
                                selected = settings.stepTimeoutSeconds == timeout,
                                onClick = { viewModel.updateSettings(settings.copy(stepTimeoutSeconds = timeout)) },
                                label = label,
                                accentColor = GlassIndigo
                            )
                        }
                    }
                }

                // Service Status
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Accessibility Service",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (isAccessibilityActive) "Active & dispatching touchless gestures" else "Service disabled. Tap Enable to open Android settings.",
                            color = if (isAccessibilityActive) GlassEmerald else colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }

                    Glass3DButton(
                        text = if (isAccessibilityActive) "Active ✓" else "Enable",
                        onClick = {
                            try {
                                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            } catch (_: Exception) {}
                        },
                        accentColor = if (isAccessibilityActive) GlassEmerald else GlassIndigo,
                        minHeight = 36.dp
                    )
                }
            }
        }

        // 7. Floating Assistant (Orb)
        SettingsCollapsibleSection(
            icon = Icons.Default.SmartToy,
            title = "Floating Assistant",
            subtitle = "Orb overlay (${if (settings.overlayOrbEnabled) "Enabled" else "Disabled"}), size & opacity",
            isExpanded = isAssistantExpanded,
            onToggle = { isAssistantExpanded = !isAssistantExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Enable Floating Orb Overlay",
                            color = colors.textPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Renders draggable glass orb over all Android applications",
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = settings.overlayOrbEnabled,
                        onCheckedChange = { viewModel.updateSettings(settings.copy(overlayOrbEnabled = it)) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = GlassEmerald
                        )
                    )
                }

                // Orb Size
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Floating Orb Size:",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(48 to "Compact (48dp)", 56 to "Standard (56dp)", 64 to "Large (64dp)").forEach { (size, label) ->
                            GlassFilterChip(
                                selected = settings.floatingOrbSizeDp == size,
                                onClick = { viewModel.updateSettings(settings.copy(floatingOrbSizeDp = size)) },
                                label = label,
                                accentColor = GlassIndigo
                            )
                        }
                    }
                }

                // Orb Opacity
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Orb Glass Opacity",
                            color = colors.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "${(settings.floatingOrbOpacity * 100).toInt()}%",
                            color = GlassIndigo,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Slider(
                        value = settings.floatingOrbOpacity,
                        onValueChange = { viewModel.updateSettings(settings.copy(floatingOrbOpacity = it)) },
                        valueRange = 0.5f..1.0f,
                        steps = 4,
                        colors = SliderDefaults.colors(
                            thumbColor = GlassIndigo,
                            activeTrackColor = GlassIndigo
                        )
                    )
                }
            }
        }

        // 8. Storage & Persistence
        SettingsCollapsibleSection(
            icon = Icons.Default.Storage,
            title = "Workflow & Storage",
            subtitle = "Local SQLite & JSON repository persistence",
            isExpanded = isStorageExpanded,
            onToggle = { isStorageExpanded = !isStorageExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Local Storage Persistence",
                    color = colors.textPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "• Workflows saved to local JSON & room database\n• Instant recovery & persistent settings across device reboots\n• 100% on-device private data isolation without network dependencies",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )

                Glass3DButton(
                    text = "Reset All App Preferences",
                    onClick = { showResetDialog = true },
                    isSecondary = true,
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = 36.dp
                )
            }
        }

        // 9. About & Diagnostics
        SettingsCollapsibleSection(
            icon = Icons.Default.Info,
            title = "Diagnostics & About",
            subtitle = "Task Scheduling 1.0 • Samsung Galaxy Tab A9 Native",
            isExpanded = isAboutExpanded,
            onToggle = { isAboutExpanded = !isAboutExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Task Scheduling 1.0 • Touchless Phone Automation",
                    color = colors.textPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Task Scheduling v$installedVersionName\nNative Kotlin + Jetpack Compose + Whisper.cpp + AccessibilityService\nHybrid AI & touchless workflow execution",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )

                Glass3DButton(
                    text = "Open Diagnostics Center",
                    onClick = onNavigateToDiagnosticCenter,
                    accentColor = GlassIndigo,
                    modifier = Modifier.fillMaxWidth(),
                    minHeight = 36.dp
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }

    // Reset confirmation dialog
    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Reset All Settings?", color = colors.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This will restore all appearance, speed, and automation preferences to their factory defaults. Your saved workflows and tasks will not be deleted.",
                    color = colors.textSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.updateSettings(AppSettings())
                        showResetDialog = false
                    }
                ) {
                    Text("Reset", color = GlassIndigo, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("Cancel", color = colors.textSecondary)
                }
            },
            containerColor = colors.surface
        )
    }

    // About Dialog
    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = { Text("About Task Scheduling", color = colors.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                val aboutVer = try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "2.2.4"
                } catch (_: Exception) { "2.2.4" }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Task Scheduling v$aboutVer", fontWeight = FontWeight.Bold, color = colors.textPrimary)
                    Text("Version: v$aboutVer", color = colors.textSecondary, fontSize = 12.sp)
                    Text("Architecture: 100% Offline Native Android", color = colors.textSecondary, fontSize = 12.sp)
                    Text("Speech Engine: Whisper.cpp / Sherpa-ONNX / Vosk", color = colors.textSecondary, fontSize = 12.sp)
                    Text("Automation: Android AccessibilityService & Gesture Dispatch", color = colors.textSecondary, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text("Close", color = GlassIndigo, fontWeight = FontWeight.Bold)
                }
            },
            containerColor = colors.surface
        )
    }
}

@Composable
private fun SettingsCollapsibleSection(
    icon: ImageVector,
    title: String,
    subtitle: String,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    val colors = AppTheme.colors

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(1.dp, colors.borderSubtle, RoundedCornerShape(16.dp))
            .clickable(onClick = onToggle)
            .padding(14.dp)
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(GlassIndigo.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = GlassIndigo,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column {
                        Text(
                            text = title,
                            color = colors.textPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(1.dp))
                        Text(
                            text = subtitle,
                            color = colors.textSecondary,
                            fontSize = 11.5.sp
                        )
                    }
                }

                Icon(
                    imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.AutoMirrored.Filled.ArrowForwardIos,
                    contentDescription = null,
                    tint = colors.textTertiary,
                    modifier = Modifier.size(if (isExpanded) 20.dp else 14.dp)
                )
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.borderSubtle)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    content()
                }
            }
        }
    }
}
