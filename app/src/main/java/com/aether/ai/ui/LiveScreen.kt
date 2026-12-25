package com.aether.ai.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.aether.ai.live.*
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun LiveScreen(chatBusy: Boolean, name: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = LocalAetherColors.current
    val state by LiveSession.state.collectAsState()
    val vision = state.modelReady
    androidx.activity.compose.BackHandler(onBack = onBack)

    var transcript by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var showShare by remember { mutableStateOf(false) }
    var rememberFacts by remember { mutableStateOf(false) }
    var endOptions by rememberSaveable { mutableStateOf(false) }
    var glowOptions by remember { mutableStateOf(false) }
    var permissionError by remember { mutableStateOf("") }
    var question by rememberSaveable { mutableStateOf("") }
    var keyboardQuestion by rememberSaveable { mutableStateOf(false) }
    var modeSelectorVisible by remember { mutableStateOf(!state.active && !chatBusy) }
    var pendingLiveMode by remember {
        mutableStateOf(
            if (LiveSession.isInternetAvailable(context)) LiveMode.ONLINE else LiveMode.OFFLINE
        )
    }
    var onlineAvailable by remember { mutableStateOf(LiveSession.isInternetAvailable(context)) }

    DisposableEffect(context) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onlineAvailable = LiveSession.isInternetAvailable(context)
            }
            override fun onLost(network: Network) {
                onlineAvailable = LiveSession.isInternetAvailable(context)
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                onlineAvailable = LiveSession.isInternetAvailable(context)
            }
        }
        runCatching { cm?.registerDefaultNetworkCallback(callback) }
        onDispose {
            runCatching { cm?.unregisterNetworkCallback(callback) }
        }
    }

    val effectiveOnlineAvailable = if (state.active) state.internetAvailable else onlineAvailable

    val requestCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) LiveSession.dispatch(context, LiveService.CAMERA) else permissionError = "Camera permission denied"
    }
    val requestMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            LiveSession.dispatch(context, LiveService.START)
        } else permissionError = "Microphone permission denied"
    }
    val requestShare = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) LiveSession.dispatch(context, LiveService.SCREEN, data)
    }

    fun control(action: String) = LiveSession.dispatch(context, action)
    fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    LaunchedEffect(state.active) {
        if (!state.active) rememberFacts = false
        else LiveSession.service?.setRememberFacts(rememberFacts)
    }

    val camera = state.source == LiveSource.CAMERA
    val forceDark = camera
    val text = if (forceDark) Color.White else colors.textPrimary
    val panel = if (forceDark) Color(0xe8172631) else colors.surfaceHigh
    val mutedText = if (forceDark) Color(0xffc3d8e4) else colors.textSecondary
    val accent = if (forceDark) Color(0xff94e3f2) else colors.accent
    val shape = RoundedCornerShape(28.dp)
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current

    if (endOptions) AlertDialog(
        onDismissRequest = { endOptions = false },
        title = { Text("End Live?") },
        text = { Text("The microphone and any camera or screen sharing will stop.") },
        confirmButton = { TextButton(onClick = { endOptions = false; control(LiveService.END) }) { Text("Keep Model Loaded") } },
        dismissButton = { TextButton(onClick = { endOptions = false; control(LiveService.STOP_AI) }) { Text("Stop AI Model") } }
    )
    if (glowOptions) AlertDialog(
        onDismissRequest = { glowOptions = false },
        title = { Text("Edge glow") },
        text = { Slider(value = state.glow, onValueChange = { LiveSession.service?.setGlow(it) }) },
        confirmButton = { TextButton(onClick = { glowOptions = false }) { Text("Done") } }
    )

    Box(Modifier.fillMaxSize().background(colors.background)) {
        if (camera) {
            val preview = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
            DisposableEffect(preview) {
                val live = LiveSession.service
                live?.setPreview(preview.surfaceProvider)
                onDispose { live?.setPreview(null) }
            }
            AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
        } else {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to Color.Transparent, 0.56f to Color.Transparent,
                1f to Color(0xff397fe6).copy(alpha = if (colors.background == Color.Black) .21f else .16f)
            )))
        }
        if (state.active) AndroidView(factory = { LiveEdgeView(it) }, modifier = Modifier.fillMaxSize())

        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                LiveButton(Icons.AutoMirrored.Outlined.ArrowBack, "Back", panel, text, onClick = onBack)
                Text(
                    if (camera) "Live" else "Aether Live",
                    color = text,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(start = 6.dp),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                val chipMode = if (state.active) state.liveMode else pendingLiveMode
                val chipLabel = when {
                    state.active && state.componentStatus.anyFallback && chipMode == LiveMode.ONLINE -> "FALLBACK"
                    chipMode == LiveMode.ONLINE -> "ONLINE"
                    else -> "OFFLINE"
                }
                AetherChip(
                    text = chipLabel,
                    selected = chipMode == LiveMode.ONLINE,
                    modifier = Modifier.padding(start = 4.dp),
                    tint = if (chipMode == LiveMode.ONLINE) colors.accent else colors.success,
                    onClick = { modeSelectorVisible = true }
                )
                if (camera) LiveButton(Icons.Outlined.FlipCameraAndroid, "Switch camera", panel, text) { control(LiveService.FLIP) }
                LiveButton(
                    Icons.Outlined.Subtitles,
                    "Transcript",
                    if (transcript) accent.copy(alpha = .30f) else panel,
                    text
                ) { transcript = !transcript }
                LiveButton(
                    if (state.speaker) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                    if (state.speaker) "Mute assistant voice" else "Enable assistant voice",
                    panel,
                    text,
                    enabled = state.active
                ) { control(LiveService.SPEAKER) }
                Box {
                    LiveButton(Icons.Outlined.MoreVert, "Live options", panel, text) { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Switch Online / Offline") }, onClick = {
                            menu = false
                            modeSelectorVisible = true
                        })
                        DropdownMenuItem(text = { Text("Type a question") }, enabled = state.modelReady, onClick = {
                            menu = false
                            keyboardQuestion = true
                            transcript = true
                        })
                        DropdownMenuItem(text = { Text("Floating controls permission") }, onClick = {
                            menu = false
                            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))
                            runCatching { context.startActivity(intent) }.onFailure { permissionError = "Floating controls settings unavailable" }
                        })
                        DropdownMenuItem(
                            text = { Text("Save facts from this session") },
                            trailingIcon = { Checkbox(rememberFacts, null) },
                            enabled = state.active,
                            onClick = {
                                rememberFacts = !rememberFacts
                                LiveSession.service?.setRememberFacts(rememberFacts)
                                menu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(if (state.visualHints) "Disable visual suggestions" else "Enable visual suggestions") },
                            enabled = state.active && vision,
                            onClick = {
                                LiveSession.service?.setVisualHints(!state.visualHints)
                                menu = false
                            }
                        )
                        DropdownMenuItem(text = { Text("Edge glow intensity") }, enabled = state.active, onClick = {
                            menu = false
                            glowOptions = true
                        })
                        DropdownMenuItem(
                            text = { Text("Interrupt reply") },
                            enabled = state.active && (state.phase == LivePhase.SPEAKING || state.phase == LivePhase.THINKING),
                            onClick = { menu = false; control(LiveService.INTERRUPT) }
                        )
                        DropdownMenuItem(text = { Text("Stop AI and unload model") }, enabled = state.active, onClick = {
                            menu = false
                            control(LiveService.STOP_AI)
                        })
                    }
                }
            }

            // Subtle cloud / network / fallback status row
            if (state.active) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val cloudActive = state.liveMode == LiveMode.ONLINE && !state.componentStatus.aiFallback
                    val sourceTag = when (state.source) {
                        LiveSource.CAMERA -> " · Camera"
                        LiveSource.SCREEN -> " · Screen"
                        LiveSource.NONE -> ""
                    }
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (effectiveOnlineAvailable) colors.success else colors.warning)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = buildString {
                            append(if (cloudActive) "Cloud active" else "On-device")
                            append(sourceTag)
                            state.lastLatencyMs?.let { append(" · ${it}ms") }
                        },
                        color = mutedText,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            AnimatedVisibility(
                visible = state.active && (state.componentStatus.notice.isNotBlank() || state.internetRestoredOffer),
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(150))
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = panel,
                    border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.35f))
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.Info, null, tint = accent, modifier = Modifier.size(16.dp))
                        Text(
                            text = if (state.internetRestoredOffer) "Internet restored. Resume Online mode?"
                            else state.componentStatus.notice,
                            color = text,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f)
                        )
                        if (state.internetRestoredOffer) {
                            TextButton(
                                onClick = { LiveSession.dispatchModeSwitch(context, LiveMode.ONLINE) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Resume", color = accent)
                            }
                        }
                        IconButton(
                            onClick = { control(LiveService.DISMISS_NOTICE) },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(Icons.Outlined.Close, "Dismiss", tint = mutedText, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (transcript) {
                    val lastReply = state.transcript.lastOrNull()?.takeIf { it.first == "Aether" }?.second
                    val streaming = state.reply.takeIf { it.isNotBlank() && it != lastReply }
                    val current = state.transcript + listOfNotNull(
                        streaming?.let { "Aether" to it },
                        state.partial.takeIf { it.isNotBlank() }?.let { "You" to it }
                    )
                    val scroll = rememberLazyListState()
                    LaunchedEffect(current.size) { if (current.isNotEmpty()) scroll.scrollToItem(current.lastIndex) }
                    LazyColumn(
                        Modifier.fillMaxWidth().padding(vertical = 14.dp).background(panel, shape).padding(16.dp),
                        state = scroll,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (current.isEmpty()) item { Text("Your spoken conversation appears here.", color = mutedText) }
                        items(current) { (role, words) ->
                            Column {
                                Text(role, color = accent, style = MaterialTheme.typography.labelMedium)
                                Text(words, color = text, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                } else if (!camera) {
                    val isBusyState = state.active && (
                        state.conversationState == LiveConversationState.TRANSCRIBING ||
                            state.conversationState == LiveConversationState.UNDERSTANDING ||
                            state.conversationState == LiveConversationState.PROCESSING ||
                            state.conversationState == LiveConversationState.RECONNECTING
                        )
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(max = 460.dp)) {
                        Box(Modifier.size(102.dp), contentAlignment = Alignment.Center) {
                            LiveOrb(Modifier.fillMaxSize(), accent, state.active && !state.muted)
                            Icon(Icons.Outlined.GraphicEq, null, tint = accent, modifier = Modifier.size(37.dp))
                        }
                        Spacer(Modifier.height(22.dp))
                        Text(
                            if (state.modelReady && !state.muted) "I’m listening${if (name.isBlank()) "" else ", $name"}" else "Talk with Aether",
                            color = text,
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(8.dp))
                        if (isBusyState) {
                            ThreeDotLoader(modifier = Modifier.padding(vertical = 4.dp))
                        }
                        Text(
                            when {
                                state.active && state.downloadProgress != null -> "Downloading Gemma · ${((state.downloadProgress ?: 0f) * 100).toInt()}%"
                                state.active && !state.modelReady -> if (state.liveMode == LiveMode.ONLINE) "Connecting online live…" else "Preparing the offline Live model…"
                                state.source == LiveSource.SCREEN && !state.sourceReady -> "Waiting for a shared frame…"
                                state.active && state.conversationState != LiveConversationState.LISTENING && state.conversationState != LiveConversationState.IDLE ->
                                    state.conversationState.label
                                state.source == LiveSource.SCREEN -> state.partial.ifBlank { state.reply.ifBlank { "Screen sharing is on" } }
                                state.active && state.muted -> state.reply.ifBlank { "Microphone muted" }
                                state.active -> state.partial.ifBlank { state.reply.ifBlank { "Speak whenever you’re ready" } }
                                chatBusy -> "Wait for the chat reply to finish."
                                else -> "Choose Online or Offline to begin"
                            },
                            color = mutedText,
                            textAlign = TextAlign.Center
                        )
                    }
                } else if (!state.sourceReady || state.reply.isNotBlank() || state.phase == LivePhase.THINKING) {
                    Text(
                        if (!state.sourceReady) "Opening camera…" else state.reply.ifBlank { state.conversationState.label },
                        color = text,
                        textAlign = TextAlign.Center,
                        maxLines = 5,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                            .background(panel, shape).padding(horizontal = 18.dp, vertical = 10.dp)
                    )
                }
            }

            (permissionError.ifBlank { state.error }).takeIf { it.isNotBlank() }?.let { error ->
                Text(
                    error,
                    color = colors.danger,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(8.dp),
                    textAlign = TextAlign.Center
                )
            }

            if (state.active) {
                if (keyboardQuestion) {
                    OutlinedTextField(
                        value = question,
                        onValueChange = { question = it.take(1500) },
                        singleLine = true,
                        label = { Text("Ask Aether") },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        trailingIcon = {
                            IconButton(enabled = question.isNotBlank(), onClick = {
                                LiveSession.service?.submitQuestion(question)
                                question = ""
                                keyboardQuestion = false
                            }) { Icon(Icons.Outlined.Send, "Send question") }
                        }
                    )
                }
                Row(
                    Modifier.fillMaxWidth().widthIn(max = 540.dp).padding(bottom = 14.dp).background(panel, shape)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box {
                        LiveButton(Icons.Outlined.Add, "Screen sharing controls", Color.Transparent, text, enabled = vision) { showShare = true }
                        DropdownMenu(expanded = showShare, onDismissRequest = { showShare = false }) {
                            DropdownMenuItem(
                                text = { Text(if (state.source == LiveSource.SCREEN) "Stop sharing screen" else "Share screen") },
                                onClick = {
                                    showShare = false
                                    permissionError = ""
                                    if (state.source == LiveSource.SCREEN) control(LiveService.SOURCE_OFF)
                                    else requestShare.launch(context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
                                }
                            )
                        }
                    }
                    LiveButton(
                        if (camera) Icons.Outlined.VideocamOff else Icons.Outlined.Videocam,
                        if (camera) "Stop camera" else "Start camera",
                        if (camera) accent.copy(alpha = .3f) else Color.Transparent,
                        text,
                        enabled = vision
                    ) {
                        permissionError = ""
                        if (camera) control(LiveService.SOURCE_OFF)
                        else if (hasPermission(Manifest.permission.CAMERA)) control(LiveService.CAMERA)
                        else requestCamera.launch(Manifest.permission.CAMERA)
                    }
                    LiveWaveform(Modifier.weight(1f), accent, state.muted, state.phase)
                    LiveButton(
                        if (state.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                        if (state.muted) "Unmute microphone" else "Mute microphone",
                        if (state.muted) accent.copy(alpha = .3f) else Color.Transparent,
                        text
                    ) { control(LiveService.MUTE) }
                    LiveButton(Icons.Outlined.CallEnd, "End Live", Color(0xffaa3348), Color.White) {
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        endOptions = true
                    }
                }
            } else {
                Button(
                    enabled = !chatBusy,
                    modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 20.dp),
                    onClick = {
                        permissionError = ""
                        modeSelectorVisible = true
                    }
                ) {
                    Icon(Icons.Outlined.GraphicEq, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Start Live")
                }
            }
        }

        LiveModeSelector(
            visible = modeSelectorVisible,
            currentMode = if (state.active) state.liveMode else pendingLiveMode,
            onlineAvailable = effectiveOnlineAvailable,
            activeSession = state.active,
            onSelect = { mode ->
                pendingLiveMode = mode
                modeSelectorVisible = false
                permissionError = ""
                if (state.active) {
                    LiveSession.dispatchModeSwitch(context, mode)
                } else {
                    LiveSession.pendingMode = mode
                    if (hasPermission(Manifest.permission.RECORD_AUDIO)) LiveSession.dispatch(context, LiveService.START)
                    else requestMic.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onDismiss = { modeSelectorVisible = false }
        )
    }
}

@Composable
private fun LiveOrb(modifier: Modifier, color: Color, animate: Boolean) {
    val level by LiveSession.level.collectAsState()
    val motion = if (animate) rememberInfiniteTransition(label = "Live orb").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
        label = "Orb breath"
    ) else null
    Canvas(modifier) {
        val movement = (motion?.value ?: 0f) * .13f + level * .13f
        val radius = size.minDimension * (.34f + movement)
        drawCircle(
            Brush.radialGradient(
                listOf(color.copy(alpha = .25f), color.copy(alpha = .10f), Color.Transparent),
                center = center,
                radius = radius * 1.48f
            ),
            radius = radius * 1.48f
        )
        drawCircle(color.copy(alpha = .38f), radius = radius, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
    }
}

@Composable
private fun LiveButton(
    icon: ImageVector,
    label: String,
    background: Color,
    color: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).background(background, RoundedCornerShape(17.dp))
    ) {
        Icon(icon, label, tint = color.copy(alpha = if (enabled) 1f else .36f))
    }
}

@Composable
private fun LiveWaveform(modifier: Modifier, color: Color, muted: Boolean, phase: LivePhase) {
    val raw by LiveSession.level.collectAsState()
    val amount = animateFloatAsState(if (muted) 0f else raw, tween(105), label = "Live audio level")
    Canvas(modifier.height(43.dp).semantics { contentDescription = if (muted) "Microphone muted" else phase.label }) {
        val level = amount.value
        val n = if (size.width < 62.dp.toPx()) 7 else 11
        val spacing = size.width / (n + 1)
        for (i in 1..n) {
            val envelope = sin(PI * i / (n + 1)).toFloat()
            val height = (2.dp.toPx() + size.height * level * envelope * (.27f + .08f * (i % 4))).coerceAtMost(size.height / 2)
            drawLine(
                color,
                Offset(i * spacing, center.y - height),
                Offset(i * spacing, center.y + height),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
    }
}
