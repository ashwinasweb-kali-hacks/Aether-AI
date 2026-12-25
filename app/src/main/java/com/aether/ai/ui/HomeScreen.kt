package com.aether.ai.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aether.ai.chat.ChatUiState
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun HomeScreen(
    state: ChatUiState,
    userName: String,
    onMenu: () -> Unit,
    onSend: (String) -> Boolean,
    onFiles: (List<Uri>, Boolean) -> Unit,
    onSettings: () -> Unit,
    onLive: () -> Unit,
    onVoice: () -> Unit,
    onSelectBackend: (com.aether.ai.chat.ChatBackend) -> Unit,
    onDismissError: () -> Unit,
    animationsEnabled: Boolean
) {
    val colors = LocalAetherColors.current
    val context = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    var attachmentMenu by remember { mutableStateOf(false) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onVoice()
    }
    val name = userName.trim()
    Box(Modifier.fillMaxSize().background(colors.background)) {
        Canvas(Modifier.matchParentSize()) {
            drawRect(
                Brush.radialGradient(
                    colors = listOf(colors.accent.copy(alpha = 0.25f), Color.Transparent),
                    center = Offset(size.width * 0.27f, size.height * 1.03f),
                    radius = size.height * 0.66f
                )
            )
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            AetherTopBar(
                onMenu = onMenu,
                modelSelector = {
                    ModelSelector(
                        backend = state.backend,
                        modelLoaded = state.modelLoaded,
                        loading = state.loadingModel,
                        loadProgress = state.loadProgress,
                        configured = state.configuredBackends,
                        onSelect = onSelectBackend,
                        onOpenSettings = onSettings
                    )
                },
                actions = {
                    IconButton(onClick = onLive) {
                        Icon(Icons.Outlined.GraphicEq, "Aether Live", tint = colors.accent)
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Outlined.Settings, "Settings", tint = colors.textSecondary)
                    }
                }
            )
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 26.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AetherMark(Modifier.size(86.dp), animate = animationsEnabled)
                    Spacer(Modifier.height(24.dp))
                    Text(
                        if (name.isBlank()) "What’s on your mind?" else "What’s on your mind,\n$name?",
                        style = MaterialTheme.typography.displaySmall.copy(fontFamily = FontFamily.Serif, lineHeight = 42.sp),
                        color = colors.textPrimary,
                        textAlign = TextAlign.Center
                    )
                }
            }
            Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp)) {
                Text(
                    when {
                        state.backend.isCloud && !state.cloudConfigured -> "${state.backend.label} · API key needed"
                        state.backend.isCloud -> "${state.backend.label} · ${state.backend.provider?.vendor} cloud"
                        state.loadingModel -> "Loading model · ${(state.loadProgress * 100).toInt()}%"
                        state.modelLoaded -> if (state.visionSupported) "On-device · Vision ready" else "On-device · Ready"
                        else -> "On-device AI unavailable"
                    },
                    color = colors.textTertiary,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            Box(Modifier.align(Alignment.CenterHorizontally)) {
                Composer(
                    value = input,
                    onValueChange = { input = it },
                    onSend = { if (input.isNotBlank() && onSend(input.trim())) input = "" },
                    onAttach = { attachmentMenu = true },
                    onMic = {
                        if (state.listening || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED) onVoice()
                        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    listening = state.listening,
                    amplitude = state.voiceAmplitude,
                    partial = state.voicePartial,
                    enabled = true,
                    microphoneEnabled = state.canChat && !state.isGenerating,
                    canSend = !state.isGenerating && input.isNotBlank(),
                    placeholder = "Ask Aether"
                )
                AttachmentMenu(attachmentMenu, state.visionAvailable, { attachmentMenu = false }, onFiles)
            }
        }
        if (state.error != null) {
            AlertDialog(
                onDismissRequest = onDismissError,
                confirmButton = {
                    Row {
                        if (state.errorCanFallback && state.backend.isCloud) {
                            TextButton(onClick = { onSelectBackend(com.aether.ai.chat.ChatBackend.AETHER); onDismissError() }) {
                                Text("Switch to AETHER")
                            }
                        }
                        TextButton(onClick = onDismissError) { Text("OK") }
                    }
                },
                title = { Text("Model unavailable") },
                text = { Text(state.error) },
                containerColor = colors.surfaceHigh
            )
        }
    }
}

@Composable
internal fun AetherMark(modifier: Modifier = Modifier, animate: Boolean = false) {
    val colors = LocalAetherColors.current
    val phase = if (animate) rememberInfiniteTransition(label = "Home atom").animateFloat(
        0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(5500, easing = LinearEasing)),
        label = "Electron orbit"
    ) else null
    Canvas(modifier) {
        val unit = size.minDimension
        val orbit = Size(unit * 0.78f, unit * 0.38f)
        val origin = Offset(center.x - orbit.width / 2, center.y - orbit.height / 2)
        val stroke = Stroke(width = unit * 0.025f)
        val angle = phase?.value ?: 0f
        val tilt = sin(angle) * 8f
        rotate(-36f + tilt) {
            drawOval(colors.accent, origin, orbit, style = stroke)
            drawCircle(colors.success, unit * 0.046f, center + Offset(
                cos(angle) * orbit.width / 2f, sin(angle) * orbit.height / 2f
            ))
        }
        rotate(36f - tilt) {
            drawOval(colors.textTertiary, origin, orbit, style = stroke)
            if (animate) drawCircle(colors.accent, unit * 0.035f, center + Offset(
                -cos(angle) * orbit.width / 2f, sin(angle) * orbit.height / 2f
            ))
        }
        drawCircle(colors.accent, radius = unit * (0.078f + if (animate) 0.008f * sin(angle) else 0f))
    }
}
