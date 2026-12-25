package com.aether.ai.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.aether.ai.chat.ChatUiState
import com.aether.ai.chat.ChatViewModel

@Composable
fun ChatScreen(
    vm: ChatViewModel,
    state: ChatUiState,
    onMenu: () -> Unit,
    onHome: () -> Unit,
    onLive: () -> Unit,
    onSettings: () -> Unit,
    onSelectBackend: (com.aether.ai.chat.ChatBackend) -> Unit,
    onRegenerate: () -> Unit,
    animationsEnabled: Boolean
) {
    val colors = LocalAetherColors.current
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var input by rememberSaveable(state.activeId) { mutableStateOf("") }

    var attachmentMenu by remember { mutableStateOf(false) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.startVoice()
    }

    fun requestMic() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) vm.startVoice() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    val showStreaming = state.isReplying || state.streamingText.isNotEmpty()
    val showRegenerate = !showStreaming && state.messages.lastOrNull()?.role == "assistant"
    LaunchedEffect(state.activeId, state.messages.lastOrNull()?.id, state.streamingText.length, showStreaming) {
        if (state.messages.isNotEmpty() || showStreaming) {
            // The footer follows the spacer, saved messages, and optional live reply.
            val footerIndex = 1 + state.messages.size + (if (showStreaming) 1 else 0) + (if (showRegenerate) 1 else 0)
            listState.scrollToItem(footerIndex)
        }
    }

    Box(Modifier.fillMaxSize().background(colors.background)) {
        if (animationsEnabled) {
            AnimatedVisibility(
                visible = state.isReplying,
                modifier = Modifier.matchParentSize(),
                enter = fadeIn(tween(240)),
                exit = fadeOut(tween(680))
            ) {
                ReplyGlow(Modifier.fillMaxSize())
            }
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
                        Icon(Icons.Outlined.GraphicEq, contentDescription = "Aether Live", tint = colors.accent)
                    }
                    IconButton(onClick = onHome) {
                        Icon(Icons.Outlined.Home, contentDescription = "Home", tint = colors.textSecondary)
                    }
                    IconButton(onClick = { vm.newConversation() }) {
                        Icon(Icons.Outlined.Add, contentDescription = "New chat", tint = colors.accent)
                    }
                }
            )

            if (state.modelMissing && !state.backend.isCloud) {
                MissingModelBanner()
            }

            Box(Modifier.weight(1f)) {
                if (state.messages.isEmpty() && !showStreaming) {
                    EmptyChat(
                        onSuggestion = { text -> vm.send(text) },
                        hasImage = state.visionAvailable,
                        backend = state.backend
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.widthIn(max = 840.dp).fillMaxSize().align(Alignment.TopCenter)
                    ) {
                        item { Spacer(Modifier.height(8.dp)) }
                        items(state.messages, key = { it.id }) { msg ->
                            MessageBubble(msg, attachments = state.attachmentNames[msg.id].orEmpty())
                        }
                        if (showStreaming) {
                            item("streaming") {
                                val streamingMsg = com.aether.ai.data.Message(
                                    id = "streaming",
                                    conversationId = state.activeId ?: "",
                                    role = "assistant",
                                    content = state.streamingText,
                                    imagePath = null,
                                    createdAt = System.currentTimeMillis(),
                                    tokens = 0,
                                    stats = null
                                )
                            MessageBubble(streamingMsg, isStreaming = state.isReplying, animate = animationsEnabled)
                            }
                        }
                        if (showRegenerate) {
                            item("regenerate") {
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 50.dp, end = 18.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Regenerate",
                                        modifier = Modifier.clickable { onRegenerate() }
                                            .padding(horizontal = 4.dp, vertical = 3.dp),
                                        color = colors.textTertiary,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                        item { Spacer(Modifier.height(10.dp)) }
                    }
                }
            }

            if (state.attachments.isNotEmpty()) {
                LazyColumn(Modifier.heightIn(max = 175.dp)) {
                    items(state.attachments, key = { it.id }) { attachment ->
                        AttachmentPreview(attachment) { vm.removeAttachment(attachment.id) }
                    }
                }
            }
            if (state.processingAttachments) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 18.dp))
                Text("Processing attachments…", Modifier.padding(start = 18.dp, top = 5.dp), color = colors.textSecondary)
            }

            Box(Modifier.align(Alignment.CenterHorizontally)) {
                Composer(
                    value = input,
                    onValueChange = { input = it },
                    onSend = { if (vm.send(input)) input = "" },
                    onAttach = { attachmentMenu = true },
                    onMic = { if (state.listening) vm.cancelVoice() else requestMic() },
                    onStop = { vm.cancelGeneration() },
                    isGenerating = state.isReplying,
                    listening = state.listening,
                    amplitude = state.voiceAmplitude,
                    partial = state.voicePartial,
                    enabled = true,
                    microphoneEnabled = state.canChat && !state.isGenerating,
                    attachmentEnabled = state.canChat && !state.processingAttachments && !state.isGenerating,
                    canSend = !state.isGenerating && !state.processingAttachments &&
                        (input.isNotBlank() || state.attachments.isNotEmpty())
                )
                AttachmentMenu(attachmentMenu, state.visionAvailable, { attachmentMenu = false }, vm::attachFiles)
            }

            if (state.loadingModel) {
                LinearProgressIndicator(
                    progress = { state.loadProgress },
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.accent,
                    trackColor = colors.outline
                )
            }
        }
    }

    if (state.error != null) {
        AlertDialog(
            onDismissRequest = { vm.dismissError() },
            confirmButton = {
                Row {
                    if (state.errorCanFallback && state.backend.isCloud) {
                        TextButton(onClick = { vm.switchToAether() }) { Text("Switch to AETHER") }
                    }
                    TextButton(onClick = { vm.dismissError() }) { Text("OK") }
                }
            },
            title = { Text("Something went wrong") },
            text = { Text(state.error) },
            containerColor = colors.surfaceHigh
        )
    }
}

@Composable
private fun ReplyGlow(modifier: Modifier) {
    val colors = LocalAetherColors.current
    val transition = rememberInfiniteTransition(label = "Reply glow")
    val intensity by transition.animateFloat(
        initialValue = 0.38f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
        label = "Glow intensity"
    )
    Canvas(modifier) {
        val radius = size.minDimension * 0.90f
        drawRect(Brush.radialGradient(
            colors = listOf(colors.accent.copy(alpha = intensity * 0.46f), Color.Transparent),
            center = Offset(size.width * (1.02f - intensity * 0.16f), size.height * 0.27f),
            radius = radius
        ))
        drawRect(Brush.radialGradient(
            colors = listOf(colors.success.copy(alpha = intensity * 0.20f), Color.Transparent),
            center = Offset(size.width * 0.08f, size.height * (0.81f - intensity * 0.12f)),
            radius = radius
        ))
    }
}

@Composable
private fun MissingModelBanner() {
    val colors = LocalAetherColors.current
    Surface(
        color = colors.warning.copy(alpha = 0.1f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "The default on-device model is unavailable.",
                modifier = Modifier.weight(1f),
                color = colors.warning,
                style = MaterialTheme.typography.bodyMedium
            )

        }
    }
}

@Composable
private fun EmptyChat(onSuggestion: (String) -> Unit, hasImage: Boolean, backend: com.aether.ai.chat.ChatBackend) {
    val colors = LocalAetherColors.current
    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Ask anything",
            color = colors.textPrimary,
            style = MaterialTheme.typography.headlineSmall
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (backend.isCloud) "Generated by ${backend.provider?.vendor}. Only the current turn is sent."
            else "Your words, photos and memories never leave this device.",
            color = colors.textTertiary,
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(22.dp))
        val suggestions = buildList {
            add("Summarise a long note into 5 bullet points")
            add("Explain quantum entanglement like I'm 15")
            if (hasImage) add("Read the text in a photo I attach")
            add("Draft a polite leave request for Monday")
        }
        suggestions.forEach { s ->
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .clickable { onSuggestion(s) }
            ) {
                Text(
                    s,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)
                        .fillMaxWidth()
                        .then(Modifier),
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
