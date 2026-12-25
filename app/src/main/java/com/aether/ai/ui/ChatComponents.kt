package com.aether.ai.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.ai.data.Message
import com.aether.ai.chat.visibleReply
import com.aether.ai.documents.PendingFile

@Composable
fun AetherTopBar(
    onMenu: () -> Unit,
    modelSelector: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit
) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onMenu) {
            Icon(Icons.Outlined.Menu, contentDescription = "Open sidebar", tint = colors.textPrimary)
        }
        Box(Modifier.weight(1f).padding(start = 2.dp, end = 4.dp)) {
            modelSelector()
        }
        actions()
    }
}

@Composable
fun MessageBubble(message: Message, isStreaming: Boolean = false, attachments: List<String> = emptyList(), animate: Boolean = true) {
    val colors = LocalAetherColors.current
    val isUser = message.role == "user"
    val content = if (isUser || isStreaming) message.content
        else remember(message.content) { visibleReply(message.content, complete = true) }
    if (isStreaming && content.isBlank()) {
        ThreeDotLoader(Modifier.padding(start = 22.dp, top = 13.dp, bottom = 13.dp), animate = animate)
        return
    }
    if (!isUser && content.isBlank()) return
    val bubbleColor = if (isUser) colors.surfaceHigh else Color.Transparent
    val bubbleShape = RoundedCornerShape(topStart = 19.dp, topEnd = 19.dp, bottomStart = 19.dp, bottomEnd = 5.dp)

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 9.dp),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top
    ) {
        if (!isUser) AetherMark(Modifier.size(24.dp).padding(top = 2.dp))
        Column(
            if (isUser) Modifier.fillMaxWidth(0.83f).wrapContentWidth(Alignment.End)
                .background(bubbleColor, bubbleShape).padding(horizontal = 15.dp, vertical = 10.dp)
            else Modifier.weight(1f).padding(top = 2.dp)
        ) {
            if (isUser) {
                attachments.forEach { name ->
                    Text(name, color = colors.accent, style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(bottom = 4.dp))
                }
                Text(
                    content,
                    color = colors.textPrimary,
                    style = MaterialTheme.typography.bodyLarge
                )
            } else {
                MarkdownText(content)
            }
        }
    }
}

@Composable
fun AttachmentPreview(attachment: PendingFile, onRemove: () -> Unit) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, colors.outline, RoundedCornerShape(10.dp))) {
            attachment.thumbnail?.let { bitmap ->
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                )
            }
            Box(
                Modifier.align(Alignment.TopEnd).padding(3.dp).size(18.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = 0.65f))
                    .clickable { onRemove() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Outlined.Close, contentDescription = "Remove ${attachment.name}", tint = Color.White, modifier = Modifier.size(12.dp))
            }
        }
        Column {
            Text(attachment.name, color = colors.textSecondary, style = MaterialTheme.typography.labelMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun Composer(
    value: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onAttach: () -> Unit,
    onMic: () -> Unit,
    onStop: () -> Unit = {},
    isGenerating: Boolean = false,
    listening: Boolean = false,
    amplitude: Float = 0f,
    partial: String = "",
    enabled: Boolean,
    attachmentEnabled: Boolean = enabled,
    microphoneEnabled: Boolean = enabled,
    canSend: Boolean = value.isNotBlank(),
    placeholder: String = "Ask Aether"
) {
    val colors = LocalAetherColors.current
    val capsule = RoundedCornerShape(percent = 50)
    Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        if (listening) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AmplitudeWave(amplitude = amplitude, active = true, modifier = Modifier.weight(1f).height(28.dp))
                Text(
                    if (partial.isBlank()) "Listening…" else partial,
                    modifier = Modifier.weight(2.4f),
                    color = if (partial.isBlank()) colors.textTertiary else colors.textPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = onMic, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Stop listening", tint = colors.danger, modifier = Modifier.size(18.dp))
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 62.dp)
                .clip(capsule)
                .background(colors.surfaceHigh)
                .border(1.dp, colors.outline.copy(alpha = 0.65f), capsule)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onAttach, enabled = attachmentEnabled, modifier = Modifier.size(46.dp)) {
                Icon(
                    Icons.Outlined.Add, contentDescription = "Add attachment",
                    tint = if (attachmentEnabled) colors.textPrimary.copy(alpha = 0.88f) else colors.textTertiary.copy(alpha = 0.5f),
                    modifier = Modifier.size(24.dp)
                )
            }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp, vertical = 8.dp)) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    textStyle = TextStyle(color = colors.textPrimary, fontSize = 17.sp, lineHeight = 23.sp),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.accent),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 104.dp),
                    maxLines = 4,
                    decorationBox = { field ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (value.isEmpty()) Text(
                                placeholder, color = colors.textTertiary, fontSize = 17.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            field()
                        }
                    }
                )
            }
            IconButton(onClick = onMic, enabled = microphoneEnabled && !isGenerating, modifier = Modifier.size(44.dp)) {
                Icon(
                    if (listening) Icons.Outlined.GraphicEq else Icons.Outlined.Mic,
                    contentDescription = "Voice input",
                    tint = when {
                        listening -> colors.accent
                        microphoneEnabled && !isGenerating -> colors.textPrimary.copy(alpha = 0.85f)
                        else -> colors.textTertiary.copy(alpha = 0.5f)
                    },
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(2.dp))
            val actionEnabled = isGenerating || (enabled && canSend)
            IconButton(
                onClick = if (isGenerating) onStop else onSend,
                enabled = actionEnabled,
                modifier = Modifier.size(46.dp)
            ) {
                Box(
                    Modifier.size(42.dp).clip(CircleShape).background(
                        if (actionEnabled) colors.accent else colors.accent.copy(alpha = 0.22f)
                    ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (isGenerating) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.Send,
                        contentDescription = if (isGenerating) "Stop" else "Send",
                        tint = if (actionEnabled) colors.onAccent else colors.textSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}
