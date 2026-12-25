package com.aether.ai.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aether.ai.live.LiveMode

/**
 * Minimal animated mode-selection popup displayed when opening Live conversation
 * or switching modes mid-session. Disables Online mode when internet connectivity
 * is unavailable while keeping Offline mode accessible.
 */
@Composable
fun LiveModeSelector(
    visible: Boolean,
    currentMode: LiveMode,
    onlineAvailable: Boolean,
    activeSession: Boolean = false,
    onSelect: (LiveMode) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalAetherColors.current

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + scaleIn(tween(220), initialScale = 0.92f),
        exit = fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.94f)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.56f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
                .padding(horizontal = 22.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 420.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    ),
                shape = RoundedCornerShape(24.dp),
                color = colors.surface,
                tonalElevation = 2.dp,
                shadowElevation = 20.dp,
                border = BorderStroke(1.dp, colors.outline)
            ) {
                Column(Modifier.padding(20.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            if (activeSession) "Switch live mode" else "Choose live mode",
                            color = colors.textPrimary,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    (if (onlineAvailable) colors.success else colors.danger).copy(alpha = 0.14f)
                                )
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (onlineAvailable) colors.success else colors.danger)
                            )
                            Text(
                                if (onlineAvailable) "Internet connected" else "Offline",
                                color = if (onlineAvailable) colors.success else colors.danger,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    LiveModeCard(
                        mode = LiveMode.ONLINE,
                        title = "ONLINE MODE",
                        bullets = listOf(
                            "Cloud-powered intelligence",
                            "High-quality speech recognition",
                            "Natural neural voice responses",
                            "Advanced camera & screen understanding",
                            "Internet connection required"
                        ),
                        selected = currentMode == LiveMode.ONLINE,
                        enabled = onlineAvailable,
                        disabledHint = if (!onlineAvailable) "Requires active internet connection" else null,
                        onClick = { onSelect(LiveMode.ONLINE) },
                        colors = colors
                    )

                    Spacer(Modifier.height(10.dp))

                    LiveModeCard(
                        mode = LiveMode.OFFLINE,
                        title = "OFFLINE MODE",
                        bullets = listOf(
                            "Fully on-device processing",
                            "No internet connection required",
                            "Existing local AI model & voice",
                            "No cloud API consumption"
                        ),
                        selected = currentMode == LiveMode.OFFLINE,
                        enabled = true,
                        disabledHint = null,
                        onClick = { onSelect(LiveMode.OFFLINE) },
                        colors = colors
                    )

                    if (activeSession) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Switching preserves your ongoing conversation and memory.",
                            color = colors.textTertiary,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) {
                            Text("Cancel", color = colors.textSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveModeCard(
    mode: LiveMode,
    title: String,
    bullets: List<String>,
    selected: Boolean,
    enabled: Boolean,
    disabledHint: String?,
    onClick: () -> Unit,
    colors: AetherColors
) {
    val bg = when {
        !enabled -> colors.surfaceHigh.copy(alpha = 0.5f)
        selected -> colors.accent.copy(alpha = 0.16f)
        else -> colors.surfaceHigh
    }
    val border = when {
        !enabled -> colors.outline.copy(alpha = 0.5f)
        selected -> colors.accent.copy(alpha = 0.65f)
        else -> colors.outline
    }

    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.52f)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = if (mode == LiveMode.ONLINE) Icons.Outlined.Cloud else Icons.Outlined.CloudOff,
            contentDescription = null,
            tint = if (enabled) colors.accent else colors.textTertiary,
            modifier = Modifier.padding(top = 2.dp).size(22.dp)
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title,
                    color = if (enabled) colors.textPrimary else colors.textTertiary,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                )
            }
            Spacer(Modifier.height(4.dp))
            bullets.forEach { item ->
                Text(
                    "• $item",
                    color = if (enabled) colors.textSecondary else colors.textTertiary,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(vertical = 1.dp)
                )
            }
            if (disabledHint != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    disabledHint,
                    color = colors.danger,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        if (selected && enabled) {
            Icon(
                Icons.Outlined.CheckCircle,
                contentDescription = "Selected",
                tint = colors.accent,
                modifier = Modifier.padding(top = 2.dp).size(20.dp)
            )
        }
    }
}
