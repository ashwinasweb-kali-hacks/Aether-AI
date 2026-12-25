package com.aether.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.ai.cloud.CloudProvider
import com.aether.ai.di.AppContainer
import com.aether.ai.engine.NativeBridge
import com.aether.ai.memory.ConsolidationWorker
import kotlinx.coroutines.launch
import java.io.File

private val ACCENTS = listOf(
    "Electric blue" to 0xFF5278FF.toInt(),
    "Violet" to 0xFF8B6CFF.toInt(),
    "Teal" to 0xFF2EC4B6.toInt(),
    "Amber" to 0xFFFFB020.toInt(),
    "Rose" to 0xFFFF5C8A.toInt(),
    "Mint" to 0xFF4EDC88.toInt()
)

@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onThemeChange: (String) -> Unit,
    onAccentChange: (Int) -> Unit,
    fullScreen: Boolean,
    onFullScreenChange: (Boolean) -> Unit,
    onDeveloperModels: () -> Unit,
    onDeveloperModeChange: (Boolean) -> Unit,
    onCloudKeyChanged: () -> Unit
) {
    val colors = LocalAetherColors.current
    val settings = container.settings
    val scope = rememberCoroutineScope()

    var userName by remember { mutableStateOf(settings.userName) }
    var assistantName by remember { mutableStateOf(settings.assistantName) }
    var instructions by remember { mutableStateOf(settings.customInstructions) }
    var personality by remember { mutableStateOf(settings.personality) }
    var accent by remember { mutableStateOf(settings.accent) }
    var theme by remember { mutableStateOf(settings.theme) }
    var developerMode by remember { mutableStateOf(settings.developerMode) }
    var backgroundAi by remember { mutableStateOf(settings.backgroundAi) }
    var fontScale by remember { mutableStateOf(settings.fontScale) }
    var temperature by remember { mutableStateOf(settings.temperature) }
    var topP by remember { mutableStateOf(settings.topP) }
    var topK by remember { mutableStateOf(settings.topK.toFloat()) }
    var maxTokens by remember { mutableStateOf(settings.maxTokens.toFloat()) }
    var retention by remember { mutableStateOf(settings.retentionDays.toFloat()) }
    var showClearChats by remember { mutableStateOf(false) }
    var redactPii by remember { mutableStateOf(settings.cloudRedactPii) }
    var shareMemory by remember { mutableStateOf(settings.cloudShareMemory) }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        ScreenHeader("Settings", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {

            SectionLabel("You")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                OutlinedTextField(
                    value = userName,
                    onValueChange = { userName = it; settings.userName = it },
                    label = { Text("Your name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = fieldColors(colors)
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = assistantName,
                    onValueChange = { assistantName = it; settings.assistantName = it },
                    label = { Text("Assistant name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = fieldColors(colors)
                )
                Spacer(Modifier.height(10.dp))
                Text("Response style", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("concise" to "Concise", "balanced" to "Balanced", "detailed" to "Detailed").forEach { (key, label) ->
                        AetherChip(label, selected = personality == key) {
                            personality = key
                            settings.personality = key
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it; settings.customInstructions = it },
                    label = { Text("Custom instructions") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    colors = fieldColors(colors)
                )
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Appearance")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                Text("Theme", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("amoled" to "AMOLED", "light" to "Light", "system" to "System").forEach { (key, label) ->
                        FilterChip(
                            selected = theme == key,
                            onClick = { theme = key; onThemeChange(key) },
                            label = { Text(label) }
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("Accent", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ACCENTS.forEach { (name, argb) ->
                        val selected = accent == argb
                        Box(
                            Modifier.size(30.dp).clip(CircleShape)
                                .background(Color(argb))
                                .clickable {
                                    accent = argb
                                    onAccentChange(argb)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (selected) {
                                Icon(Icons.Outlined.Check, contentDescription = name, tint = Color.Black, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Text size", color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text("${(fontScale * 100).toInt()}%", color = colors.accent, style = MaterialTheme.typography.labelMedium)
                }
                Slider(
                    value = fontScale,
                    onValueChange = { fontScale = it; settings.fontScale = it },
                    valueRange = 0.85f..1.3f,
                    colors = sliderColors(colors)
                )
                ToggleRow("Animations", settings.animationsEnabled) { settings.animationsEnabled = it }
                ToggleRow("Full screen", fullScreen, onFullScreenChange)
                ToggleRow("Haptics", settings.haptics) { settings.haptics = it }
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Performance")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                Text("Background AI", color = colors.textPrimary, style = MaterialTheme.typography.titleMedium)
                listOf("ask" to "Ask every time", "keep" to "Always keep running", "stop" to "Always stop on exit")
                    .forEach { (key, label) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = backgroundAi == key, onClick = {
                                backgroundAi = key
                                settings.backgroundAi = key
                            })
                            Text(label, color = colors.textPrimary)
                        }
                    }
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Developer Mode")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                ToggleRow("Developer Mode", developerMode) {
                    onDeveloperModeChange(it)
                    developerMode = settings.developerMode
                }
                if (developerMode) OutlinedButton(onClick = onDeveloperModels) { Text("Model management") }
            }
            if (developerMode) {
            Spacer(Modifier.height(18.dp))
            SectionLabel("Cloud chat models")
            Spacer(Modifier.height(6.dp))
            CloudProviderCard(container, CloudProvider.NVIDIA, onCloudKeyChanged)
            Spacer(Modifier.height(12.dp))
            CloudProviderCard(container, CloudProvider.INFERWAY, onCloudKeyChanged)
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                ToggleRow("Redact personal data before sending", redactPii) {
                    redactPii = it
                    settings.cloudRedactPii = it
                }
                ToggleRow("Share memory context with cloud models", shareMemory) {
                    shareMemory = it
                    settings.cloudShareMemory = it
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Chat only. The memory database stays on this phone; each cloud turn sends your current message, " +
                        "redacted retrieved context and any attached file text or image. Sensitive memories are withheld. " +
                        "Regular chat models never handle Live sessions; Live Online mode uses Nemotron 3 Nano Omni separately.",
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
            }
            }
            if (developerMode) {
            Spacer(Modifier.height(18.dp))
            SectionLabel("Live conversation (online/offline)")
            Spacer(Modifier.height(6.dp))
            CloudProviderCard(container, CloudProvider.GROQ, onCloudKeyChanged)
            Spacer(Modifier.height(12.dp))
            SettingsCard {
                var tamilVoice by remember { mutableStateOf(settings.liveTamilVoice) }
                var englishVoice by remember { mutableStateOf(settings.liveEnglishVoice) }
                var ttsRate by remember { mutableStateOf(settings.liveEdgeTtsRate) }
                var ttsPitch by remember { mutableStateOf(settings.liveEdgeTtsPitch) }
                var ttsVolume by remember { mutableStateOf(settings.liveEdgeTtsVolume) }
                var ttsEndpoint by remember { mutableStateOf(settings.liveEdgeTtsEndpoint) }

                Text("Edge Neural TTS", color = colors.textPrimary, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text("Tamil voice", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AetherChip(
                        "Pallavi (Female)",
                        selected = tamilVoice == "ta-IN-PallaviNeural"
                    ) {
                        tamilVoice = "ta-IN-PallaviNeural"
                        settings.liveTamilVoice = tamilVoice
                    }
                    AetherChip(
                        "Valluvar (Male)",
                        selected = tamilVoice == "ta-IN-ValluvarNeural"
                    ) {
                        tamilVoice = "ta-IN-ValluvarNeural"
                        settings.liveTamilVoice = tamilVoice
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Indian English voice", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AetherChip(
                        "Neerja (Female)",
                        selected = englishVoice == "en-IN-NeerjaNeural"
                    ) {
                        englishVoice = "en-IN-NeerjaNeural"
                        settings.liveEnglishVoice = englishVoice
                    }
                    AetherChip(
                        "Prabhat (Male)",
                        selected = englishVoice == "en-IN-PrabhatNeural"
                    ) {
                        englishVoice = "en-IN-PrabhatNeural"
                        settings.liveEnglishVoice = englishVoice
                    }
                }
                Spacer(Modifier.height(10.dp))
                LabeledSlider("Rate", "%.1fx".format(ttsRate), ttsRate, 0.5f..2.0f, colors) {
                    ttsRate = it
                    settings.liveEdgeTtsRate = it
                }
                LabeledSlider("Pitch", "%.1fx".format(ttsPitch), ttsPitch, 0.5f..2.0f, colors) {
                    ttsPitch = it
                    settings.liveEdgeTtsPitch = it
                }
                LabeledSlider("Volume", "${(ttsVolume * 100).toInt()}%", ttsVolume, 0.0f..2.0f, colors) {
                    ttsVolume = it
                    settings.liveEdgeTtsVolume = it
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = ttsEndpoint,
                    onValueChange = { ttsEndpoint = it; settings.liveEdgeTtsEndpoint = it },
                    label = { Text("Custom Edge TTS HTTP endpoint (optional)") },
                    placeholder = { Text("Leave blank for built-in Edge Neural TTS") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = fieldColors(colors)
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Built-in Microsoft Edge Neural TTS needs no API key. It is an unofficial online service " +
                        "and automatically falls back to the on-device voice if unavailable.",
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
            }
            }
            if (developerMode) {
            Spacer(Modifier.height(18.dp))
            SectionLabel("Inference parameters")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                LabeledSlider("Temperature", "%.2f".format(temperature), temperature, 0f..1.5f, colors) {
                    temperature = it
                    settings.temperature = it
                }
                LabeledSlider("Top-p", "%.2f".format(topP), topP, 0.1f..1f, colors) {
                    topP = it
                    settings.topP = it
                }
                LabeledSlider("Top-k", topK.toInt().toString(), topK, 1f..100f, colors) {
                    topK = it
                    settings.topK = it.toInt()
                }
                LabeledSlider("Max response tokens", maxTokens.toInt().toString(), maxTokens, 128f..2048f, colors) {
                    maxTokens = it
                    settings.maxTokens = it.toInt()
                }
            }
            }
            Spacer(Modifier.height(18.dp))
            SectionLabel("Voice input")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                InfoRow("Recognition service", container.voice.recognitionServiceName())
                InfoRow("On-device recognition", if (container.voice.onDeviceRecognitionAvailable()) "available" else "not available")
                Spacer(Modifier.height(8.dp))
                Text(
                    "Android may route speech recognition to a cloud service if no offline language pack is installed. " +
                        "The app requests offline recognition first; the status above shows what the device reports.",
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = settings.sttLocale,
                    onValueChange = { settings.sttLocale = it },
                    label = { Text("Language tag (e.g. en-IN, ta-IN)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Translate, contentDescription = null, tint = colors.textTertiary) },
                    colors = fieldColors(colors)
                )
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Privacy & data")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                ToggleRow("Memory", settings.memoryEnabled) { settings.memoryEnabled = it }
                ToggleRow("Automatic memory extraction", settings.autoExtraction) { settings.autoExtraction = it }
                ToggleRow("Keep shared images", settings.storeImages) { settings.storeImages = it }
                ToggleRow("Background consolidation", settings.consolidationEnabled) {
                    settings.consolidationEnabled = it
                    if (it) ConsolidationWorker.schedulePeriodic(container.appContext)
                }
                LabeledSlider("Keep conversations for (days)", "${retention.toInt()}", retention, 7f..3650f, colors) {
                    retention = it
                    settings.retentionDays = it.toInt()
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { showClearChats = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.danger)
                    ) { Text("Delete all conversations") }
                }
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Storage")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                val dbBytes = container.memoryStore.databaseSizeBytes()
                val modelBytes = container.modelManager.list().sumOf { it.sizeBytes }
                InfoRow("Database", "%.1f MB".format(dbBytes / 1_000_000.0))
                InfoRow("Models", "%.2f GB".format(modelBytes / 1_000_000_000.0))
                InfoRow("Free space", "%.1f GB".format(container.modelManager.freeSpaceBytes() / 1_000_000_000.0))
                Text(
                    container.modelManager.modelsDir.absolutePath,
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Device management")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                val context = androidx.compose.ui.platform.LocalContext.current
                var address by remember { mutableStateOf(container.automation.tvAddress) }
                var tvName by remember { mutableStateOf("") }
                var tvProfiles by remember { mutableStateOf(container.automation.tvProfiles) }
                var connection by remember { mutableStateOf("") }
                val automationStatus by container.automation.status.collectAsState()
                val contactState by container.automation.contacts.state.collectAsState()
                LaunchedEffect(Unit) { container.automation.contacts.refreshInBackground() }
                val contactsPermission = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (granted) container.automation.contacts.refreshInBackground()
                    else connection = "Contacts permission was declined."
                }
                val runtimePermissions = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    connection = if (results.values.all { it }) "Permissions granted." else "Some permissions were declined."
                    if (results[android.Manifest.permission.READ_CONTACTS] == true) container.automation.contacts.refreshInBackground()
                }
                val folderPicker = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
                ) { uri -> if (uri != null) connection = try {
                    container.automation.files.authorize(uri)
                    "Folder authorized."
                } catch (e: Exception) { e.message ?: "Folder authorization failed." } }
                OutlinedTextField(
                    value = address, onValueChange = { address = it },
                    label = { Text("TV IP address and port") },
                    placeholder = { Text("192.168.1.20:5555") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), colors = fieldColors(colors)
                )
                OutlinedTextField(value = tvName, onValueChange = { tvName = it }, label = { Text("TV name") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), colors = fieldColors(colors))
                tvProfiles.forEach { (name, savedAddress) ->
                    TextButton(onClick = {
                        container.automation.selectTv(name)
                        address = savedAddress
                        tvName = name
                        connection = "Selected $name."
                    }) { Text("$name · $savedAddress") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            connection = try {
                                container.automation.saveTv(address, tvName)
                                tvProfiles = container.automation.tvProfiles
                                connection = "Connecting…"
                                container.automation.testTv()
                            } catch (e: Exception) { e.message ?: "Connection failed" }
                        }
                    }) { Text("Save and connect") }
                    OutlinedButton(onClick = { container.automation.stop() }) { Text("Stop automation") }
                }
                TextButton(onClick = {
                    scope.launch {
                        connection = "Finding your TV…"
                        connection = try {
                            val result = container.automation.testTv()
                            address = container.automation.tvAddress
                            tvProfiles = container.automation.tvProfiles
                            result
                        } catch (e: Exception) { e.message ?: "TV discovery failed" }
                    }
                }) { Text("Find and connect TV automatically") }
                if (connection.isNotBlank()) Text(connection, color = colors.textSecondary)
                if (automationStatus.isNotBlank()) Text(automationStatus, color = colors.textSecondary)
                val permissions = listOf(
                    "Accessibility controls" to android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS,
                    "Notification access" to android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                    "Do Not Disturb access" to android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
                    "Brightness permission" to android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS
                )
                permissions.forEach { (label, setting) ->
                    TextButton(onClick = {
                        val intent = android.content.Intent(setting)
                        if (setting == android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)
                            intent.data = android.net.Uri.parse("package:${context.packageName}")
                        context.startActivity(intent)
                    }) { Text(label) }
                }
                TextButton(onClick = {
                    runtimePermissions.launch(arrayOf(android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.CALL_PHONE))
                }) { Text("Contacts, calls and calendar permissions") }
                TextButton(onClick = {
                    if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        contactsPermission.launch(android.Manifest.permission.READ_CONTACTS)
                    } else {
                        scope.launch {
                            connection = try {
                                val synced = container.automation.contacts.sync()
                                "Synced ${synced.count} contacts."
                            } catch (e: Exception) { e.message ?: "Contact synchronization failed." }
                        }
                    }
                }) { Text("Sync contacts for WhatsApp and calls") }
                Text(
                    if (contactState.synced) "${contactState.count} contacts · ${contactState.phoneCount} phone numbers synced locally"
                    else contactState.error.ifBlank { "Contact synchronization ready." },
                    color = colors.textSecondary
                )
                TextButton(onClick = { folderPicker.launch(null) }) { Text("Authorize a file folder") }
                if (android.os.Build.VERSION.SDK_INT >= 31) TextButton(onClick = {
                    context.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        android.net.Uri.parse("package:${context.packageName}")))
                }) { Text("Precise alarms and timers") }
                var showHistory by remember { mutableStateOf(false) }
                TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "Hide automation history" else "Show automation history") }
                if (showHistory) Text(container.automation.history.ifBlank { "No recorded actions." }, color = colors.textSecondary)
            }
            Spacer(Modifier.height(18.dp))
            SectionLabel("About")
            Spacer(Modifier.height(6.dp))
            SettingsCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Info, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("Aether AI 1.0.0", color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                        Text("llama.cpp ${NativeBridge.nativeVersion()}", color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Aether runs on this phone by default: inference, speech, memory and storage stay local. " +
                        "Optional NEMETRON and QWEN chat modes send each turn to NVIDIA or Inferway when selected. " +
                        "Aether Live offers an Offline on-device mode (Gemma 4 E2B + Zipformer) and an optional Online mode " +
                        "(Nemotron 3 Nano Omni + Groq Whisper + Edge Neural TTS).",
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Model weights: Qwen3-VL-4B derivative (Apache-2.0). You are responsible for the licences of any model you import.",
                    color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                )
            }
            Spacer(Modifier.height(40.dp))
        }
    }

    if (showClearChats) {
        AlertDialog(
            onDismissRequest = { showClearChats = false },
            title = { Text("Delete all conversations?") },
            text = { Text("Messages will be permanently removed. Memories remain unless you delete them separately.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        container.conversations.clearAll()
                        showClearChats = false
                    }
                }) { Text("Delete", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { showClearChats = false }) { Text("Cancel") } },
            containerColor = colors.surfaceHigh
        )
    }
}

@Composable
private fun CloudProviderCard(
    container: AppContainer,
    provider: CloudProvider,
    onKeyChanged: () -> Unit
) {
    val colors = LocalAetherColors.current
    val scope = rememberCoroutineScope()
    val settings = container.settings
    val chatClient = container.cloudClient(provider)
    val probe: suspend () -> String = when (provider) {
        CloudProvider.GROQ -> ({ container.groqStt.probe() })
        else -> ({ chatClient!!.probe() })
    }

    var input by remember(provider) { mutableStateOf("") }
    var showKey by remember(provider) { mutableStateOf(false) }
    var stored by remember(provider) { mutableStateOf(container.credentials.isConfigured(provider)) }
    var testing by remember(provider) { mutableStateOf(false) }
    var status by remember(provider) { mutableStateOf<String?>(null) }
    var statusOk by remember(provider) { mutableStateOf(false) }
    var rpm by remember(provider) {
        mutableStateOf(
            (when (provider) {
                CloudProvider.NVIDIA -> settings.nvidiaRpm
                CloudProvider.GROQ -> settings.groqRpm
                else -> settings.inferwayRpm
            }).toFloat()
        )
    }
    var refresh by remember(provider) { mutableStateOf(0) }

    SettingsCard {
        Text(
            provider.displayName,
            color = colors.textPrimary, style = MaterialTheme.typography.titleMedium
        )
        Text(
            provider.modelId,
            color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (stored) "API key stored encrypted in the Android Keystore."
            else "No API key stored. ${provider.vendor} cannot answer until one is saved.",
            color = if (stored) colors.success else colors.warning,
            style = MaterialTheme.typography.labelMedium
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            label = { Text(provider.keyLabel) },
            placeholder = { Text(provider.keyPlaceholder) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None
                else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (showKey) "Hide key" else "Show key",
                        tint = colors.textTertiary
                    )
                }
            },
            colors = fieldColors(colors)
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    statusOk = container.credentials.save(provider, input)
                    stored = container.credentials.isConfigured(provider)
                    input = ""
                    status = if (statusOk) "Key saved to the Keystore." else "Could not encrypt the key on this device."
                    onKeyChanged()
                },
                enabled = input.isNotBlank()
            ) { Text("Save key") }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        testing = true
                        status = null
                        statusOk = runCatching { probe() }
                            .onSuccess { status = it }
                            .onFailure { status = it.message ?: "Connection failed" }
                            .isSuccess
                        testing = false
                        refresh++
                    }
                },
                enabled = stored && !testing
            ) { Text(if (testing) "Testing…" else "Test connection") }
            TextButton(
                onClick = {
                    container.credentials.clear(provider)
                    stored = false
                    status = null
                    onKeyChanged()
                }
            ) { Text("Remove", color = colors.danger) }
        }
        status?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, color = if (statusOk) colors.success else colors.danger,
                style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.height(8.dp))
        LabeledSlider("Request limit", "${rpm.toInt()} RPM", rpm, 5f..300f, colors) {
            rpm = it
            when (provider) {
                CloudProvider.NVIDIA -> settings.nvidiaRpm = it.toInt()
                CloudProvider.GROQ -> settings.groqRpm = it.toInt()
                else -> settings.inferwayRpm = it.toInt()
            }
            container.cloudLimiter(provider).permitsPerMinute = it.toInt()
        }
        val usage = remember(refresh, provider) { container.cloudUsage.today(provider) }
        Text(
            if (usage.hasActivity) {
                if (provider == CloudProvider.GROQ)
                    "Today on this device: ${usage.requests} requests · ${usage.audioSeconds}s audio submitted."
                else
                    "Today on this device: ${usage.requests} requests · ${usage.promptTokens} in / ${usage.completionTokens} out tokens."
            } else "Today on this device: no requests yet.",
            color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
        )
        remember(refresh, provider) { container.cloudUsage.rateLine(provider) }?.let {
            Spacer(Modifier.height(2.dp))
            Text(it, color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.height(2.dp))
        Text(
            "Free-tier limits are enforced by ${provider.vendor}. The app waits on 429 responses, " +
                "and never buys credits or switches models on its own.",
            color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    val colors = LocalAetherColors.current
    Surface(
        color = colors.surface,
        shape = RoundedCornerShape(16.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), content = content)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = LocalAetherColors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = colors.accent)
        )
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    colors: AetherColors,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(valueLabel, color = colors.accent, style = MaterialTheme.typography.labelMedium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = sliderColors(colors)
        )
    }
}

@Composable
private fun sliderColors(colors: AetherColors) = SliderDefaults.colors(
    thumbColor = colors.accent,
    activeTrackColor = colors.accent,
    inactiveTrackColor = colors.outline
)

@Composable
private fun fieldColors(colors: AetherColors) = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = colors.accent.copy(alpha = 0.6f),
    unfocusedBorderColor = colors.outline,
    focusedLabelColor = colors.accent,
    unfocusedLabelColor = colors.textTertiary,
    cursorColor = colors.accent,
    focusedTextColor = colors.textPrimary,
    unfocusedTextColor = colors.textPrimary
)
