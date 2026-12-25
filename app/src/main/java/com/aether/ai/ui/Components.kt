package com.aether.ai.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.sin

@Composable
fun ThreeDotLoader(modifier: Modifier = Modifier, animate: Boolean = true) {
    val color = LocalAetherColors.current.accent
    val phase = if (animate) rememberInfiniteTransition(label = "Reply dots").animateFloat(
        0f, (2 * Math.PI).toFloat(),
        infiniteRepeatable(tween(940, easing = LinearEasing)),
        label = "Dot wave"
    ) else null
    Canvas(modifier.size(37.dp, 23.dp).semantics { contentDescription = "Waiting for reply" }) {
        repeat(3) { index ->
            val lift = phase?.let { (1f + sin(it.value - index * 1.1f)) * 0.5f } ?: 0.45f
            drawCircle(
                color = color.copy(alpha = 0.46f + 0.54f * lift),
                radius = (3.1f + 0.7f * lift).dp.toPx(),
                center = Offset((5.5f + 13f * index).dp.toPx(), center.y + (2f - 6f * lift).dp.toPx())
            )
        }
    }
}

/**
 * Live microphone amplitude meter. Bar heights are driven by the real RMS value
 * reported by the speech recogniser, shaped by a fixed visual profile.
 */
@Composable
fun AmplitudeWave(amplitude: Float, active: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalAetherColors.current
    Canvas(modifier) {
        val bars = 27
        val gap = size.width / bars
        val mid = size.height / 2
        for (i in 0 until bars) {
            val profile = 0.35f + 0.65f * abs(sin(i * 0.55f + 0.8f))
            val live = if (active) amplitude * profile else 0.08f * profile
            val h = (live * size.height).coerceAtLeast(2.dp.toPx())
            drawRoundRect(
                color = if (active) colors.accent else colors.textTertiary,
                topLeft = Offset(i * gap + gap * 0.22f, mid - h / 2),
                size = Size(gap * 0.56f, h),
                cornerRadius = CornerRadius(gap * 0.3f)
            )
        }
    }
}

@Composable
fun AetherChip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    tint: Color = LocalAetherColors.current.accent,
    onClick: (() -> Unit)? = null
) {
    val colors = LocalAetherColors.current
    Surface(
        modifier = modifier.then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
        shape = RoundedCornerShape(50),
        color = if (selected) tint.copy(alpha = 0.16f) else colors.surfaceHigh,
        border = androidx.compose.foundation.BorderStroke(
            1.dp, if (selected) tint.copy(alpha = 0.55f) else colors.outline
        )
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            color = if (selected) tint else colors.textSecondary,
            style = androidx.compose.material3.MaterialTheme.typography.labelMedium
        )
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        modifier = modifier.padding(horizontal = 4.dp),
        color = LocalAetherColors.current.textTertiary,
        style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium
    )
}

@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
    val colors = LocalAetherColors.current
    val clipboard = LocalClipboardManager.current
    val blocks = remember(text) { splitFences(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            if (block.first) {
                Surface(
                    color = colors.surfaceHigh,
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                block.second.lineSequence().firstOrNull().orEmpty().take(24),
                                color = colors.textTertiary,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            IconButton(onClick = { clipboard.setText(AnnotatedString(block.second)) }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy code", tint = colors.textSecondary, modifier = Modifier.size(15.dp))
                            }
                        }
                        Text(
                            block.second,
                            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                                .horizontalScrollIfNeeded(),
                            color = colors.textPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            lineHeight = 19.sp
                        )
                    }
                }
            } else if (block.second.isNotBlank()) {
                Text(
                    inlineMarkdown(block.second, colors.textPrimary, colors.accent),
                    style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
                    color = colors.textPrimary
                )
            }
        }
    }
}

@Composable
private fun Modifier.horizontalScrollIfNeeded(): Modifier =
    this.then(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()))

private fun splitFences(text: String): List<Pair<Boolean, String>> {
    val out = ArrayList<Pair<Boolean, String>>()
    val parts = text.split("```")
    parts.forEachIndexed { i, part ->
        if (part.isBlank()) return@forEachIndexed
        if (i % 2 == 1) {
            val body = part.substringAfter('\n', part)
            out.add(true to body.trimEnd())
        } else {
            out.add(false to part.trim())
        }
    }
    if (out.isEmpty()) out.add(false to text)
    return out
}

private fun inlineMarkdown(text: String, primary: Color, accent: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    val s = text
    while (i < s.length) {
        when {
            s.startsWith("**", i) -> {
                val end = s.indexOf("**", i + 2)
                if (end > i) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(s.substring(i + 2, end)) }
                    i = end + 2
                } else { append("**"); i += 2 }
            }
            s[i] == '*' && i + 1 < s.length && s[i + 1] != '*' -> {
                val end = s.indexOf('*', i + 1)
                if (end > i + 1 && s.substring(i + 1, end).none { it == '\n' }) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(s.substring(i + 1, end)) }
                    i = end + 1
                } else { append('*'); i++ }
            }
            s[i] == '`' -> {
                val end = s.indexOf('`', i + 1)
                if (end > i) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = accent, background = accent.copy(alpha = 0.1f))) {
                        append(s.substring(i + 1, end))
                    }
                    i = end + 1
                } else { append('`'); i++ }
            }
            s.startsWith("### ", i) -> {
                val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp)) { append(s.substring(i + 4, end)) }
                i = end
            }
            s.startsWith("## ", i) -> {
                val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = 17.sp)) { append(s.substring(i + 3, end)) }
                i = end
            }
            s.startsWith("# ", i) -> {
                val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = 19.sp)) { append(s.substring(i + 2, end)) }
                i = end
            }
            s.startsWith("- ", i) || s.startsWith("* ", i) -> {
                append("• ")
                i += 2
            }
            else -> {
                append(s[i]); i++
            }
        }
    }
}

@Composable
fun StatPill(label: String, value: String, tint: Color = LocalAetherColors.current.textSecondary) {
    Row(
        Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(LocalAetherColors.current.surfaceHigh)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(label, color = LocalAetherColors.current.textTertiary, fontSize = 10.sp)
        Text(value, color = tint, fontSize = 10.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun Ring(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = LocalAetherColors.current.accent,
    track: Color = LocalAetherColors.current.outline,
    stroke: androidx.compose.ui.unit.Dp = 3.dp
) {
    Canvas(modifier) {
        val pad = stroke.toPx() / 2
        drawArc(
            color = track, startAngle = -90f, sweepAngle = 360f, useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(size.width - stroke.toPx(), size.height - stroke.toPx()),
            style = Stroke(width = stroke.toPx())
        )
        drawArc(
            color = color, startAngle = -90f, sweepAngle = 360f * progress.coerceIn(0f, 1f), useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(size.width - stroke.toPx(), size.height - stroke.toPx()),
            style = Stroke(width = stroke.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        )
    }
}
