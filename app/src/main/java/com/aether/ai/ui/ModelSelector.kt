package com.aether.ai.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.indication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.aether.ai.chat.ChatBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Top-bar model switcher matching the clean inline header (`Aether <Model> ⌄`) with
 * a dropdown menu and vertical swipe gestures (swipe up = previous model, swipe down = next model).
 */
@Composable
internal fun ModelSelector(
    backend: ChatBackend,
    modelLoaded: Boolean,
    loading: Boolean,
    loadProgress: Float,
    configured: Set<ChatBackend>,
    onSelect: (ChatBackend) -> Unit,
    onOpenSettings: (() -> Unit)? = null
) {
    val colors = LocalAetherColors.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var mounted by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    // Tracks transition direction: -1 = swipe up (previous model), 1 = swipe down (next model).
    var slideDirection by remember { mutableIntStateOf(1) }
    val dragOffset = remember { Animatable(0f) }

    val latestBackend by rememberUpdatedState(backend)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestMounted by rememberUpdatedState(mounted)

    fun openMenu() {
        mounted = true
        visible = true
    }

    fun closeMenu() {
        visible = false
    }

    fun cycleBackend(step: Int) {
        val entries = ChatBackend.entries
        val currentIndex = entries.indexOf(latestBackend).coerceAtLeast(0)
        val nextIndex = (currentIndex + step + entries.size) % entries.size
        slideDirection = step
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        latestOnSelect(entries[nextIndex])
    }

    LaunchedEffect(visible, mounted) {
        if (!visible && mounted) {
            delay(150)
            mounted = false
        }
    }

    val swipeTriggerPx = with(density) { 20.dp.toPx() }
    val quickFlickPx = with(density) { 12.dp.toPx() }
    val maxDragVisualPx = with(density) { 16.dp.toPx() }
    val interactionSource = remember { MutableInteractionSource() }

    val modelShortName = backend.shortName(loading = loading, loadProgress = loadProgress)

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            Row(
                Modifier
                    .onGloballyPositioned { anchor = it }
                    .clip(RoundedCornerShape(12.dp))
                    .indication(interactionSource, ripple())
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = "Aether $modelShortName. ${backend.subtitle}"
                        onClick {
                            if (latestMounted) closeMenu() else openMenu()
                            true
                        }
                    }
                    .pointerInput(swipeTriggerPx, quickFlickPx, maxDragVisualPx) {
                        val touchSlop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val press = PressInteraction.Press(down.position)
                            scope.launch { interactionSource.emit(press) }
                            val startPos = down.position
                            var lastPos = startPos
                            var totalDy = 0f
                            var isDragging = false
                            var switched = false

                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                lastPos = change.position
                                if (!change.pressed) {
                                    if (isDragging) change.consume()
                                    break
                                }
                                totalDy = change.position.y - startPos.y
                                if (!isDragging && abs(totalDy) >= touchSlop) {
                                    isDragging = true
                                    scope.launch { interactionSource.emit(PressInteraction.Cancel(press)) }
                                }
                                if (isDragging) {
                                    change.consume()
                                    if (!latestMounted) {
                                        val damped = (totalDy * 0.45f).coerceIn(-maxDragVisualPx, maxDragVisualPx)
                                        if (!switched) {
                                            scope.launch { dragOffset.snapTo(damped) }
                                        }
                                        if (!switched && abs(totalDy) >= swipeTriggerPx) {
                                            switched = true
                                            // Swipe up (< 0) -> previous model (-1); swipe down (> 0) -> next model (+1).
                                            cycleBackend(if (totalDy < 0f) -1 else 1)
                                            scope.launch {
                                                dragOffset.animateTo(
                                                    0f,
                                                    spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (isDragging) {
                                if (!switched && !latestMounted && abs(totalDy) >= quickFlickPx) {
                                    cycleBackend(if (totalDy < 0f) -1 else 1)
                                }
                                if (!switched || dragOffset.value != 0f) {
                                    scope.launch {
                                        dragOffset.animateTo(
                                            0f,
                                            spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)
                                        )
                                    }
                                }
                            } else {
                                val inside = lastPos.x in 0f..size.width.toFloat() &&
                                    lastPos.y in 0f..size.height.toFloat()
                                scope.launch {
                                    interactionSource.emit(
                                        if (inside) PressInteraction.Release(press)
                                        else PressInteraction.Cancel(press)
                                    )
                                }
                                if (inside) {
                                    if (latestMounted) closeMenu() else openMenu()
                                }
                            }
                        }
                    }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Aether",
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textPrimary,
                    maxLines = 1
                )
                Spacer(Modifier.width(5.dp))
                Box(
                    Modifier
                        .clipToBounds()
                        .graphicsLayer { translationY = dragOffset.value }
                ) {
                    AnimatedContent(
                        targetState = backend,
                        transitionSpec = {
                            val dir = slideDirection
                            val spec = spring<IntOffset>(
                                dampingRatio = 0.85f,
                                stiffness = 540f
                            )
                            if (dir < 0) {
                                // Swipe up: current exits up, previous enters from below.
                                (slideInVertically(spec) { it } + fadeIn(tween(120))) togetherWith
                                    (slideOutVertically(spec) { -it } + fadeOut(tween(90)))
                            } else {
                                // Swipe down: current exits down, next enters from above.
                                (slideInVertically(spec) { -it } + fadeIn(tween(120))) togetherWith
                                    (slideOutVertically(spec) { it } + fadeOut(tween(90)))
                            }.using(SizeTransform(clip = true))
                        },
                        label = "ModelTriggerLabel"
                    ) { target ->
                        val label = target.shortName(
                            loading = loading && target == backend,
                            loadProgress = loadProgress
                        )
                        val labelConfigured = !target.isCloud || target in configured
                        Text(
                            label,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Normal,
                            color = if (target.isCloud && !labelConfigured) colors.warning else colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.width(3.dp))
                Icon(
                    Icons.Outlined.KeyboardArrowDown,
                    contentDescription = "Choose model",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (mounted) {
                Popup(
                    popupPositionProvider = remember(anchor, density) { AnchorBelowProvider(anchor, density) },
                    onDismissRequest = { closeMenu() },
                    properties = PopupProperties(focusable = true)
                ) {
                    ModelMenu(
                        visible = visible,
                        backend = backend,
                        modelLoaded = modelLoaded,
                        loading = loading,
                        loadProgress = loadProgress,
                        configured = configured,
                        onSelect = { option ->
                            slideDirection = if (option.ordinal >= backend.ordinal) 1 else -1
                            closeMenu()
                            onSelect(option)
                        },
                        onOpenSettings = onOpenSettings?.let { open ->
                            {
                                closeMenu()
                                open()
                            }
                        }
                    )
                }
            }
        }
    }
}

private fun ChatBackend.shortName(loading: Boolean, loadProgress: Float): String = when {
    this == ChatBackend.AETHER && loading -> "Local · ${(loadProgress * 100).toInt()}%"
    this == ChatBackend.AETHER -> "Local"
    this == ChatBackend.NEMETRON -> "Nemotron"
    this == ChatBackend.QWEN -> "Qwen"
    else -> label
}

private fun ChatBackend.menuTitle(): String = when (this) {
    ChatBackend.AETHER -> "Aether Local"
    ChatBackend.NEMETRON -> "Nemotron"
    ChatBackend.QWEN -> "Qwen"
}

@Composable
private fun ModelMenu(
    visible: Boolean,
    backend: ChatBackend,
    modelLoaded: Boolean,
    loading: Boolean,
    loadProgress: Float,
    configured: Set<ChatBackend>,
    onSelect: (ChatBackend) -> Unit,
    onOpenSettings: (() -> Unit)?
) {
    val colors = LocalAetherColors.current
    val isDark = colors.background.luminance() < 0.5f
    val menuSurface = if (isDark) Color(0xFF1E1F22) else colors.surface
    val dividerColor = if (isDark) Color(0xFF35373B) else colors.outline

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(120)) + scaleIn(tween(150), initialScale = 0.94f),
        exit = fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.96f)
    ) {
        Surface(
            modifier = Modifier.width(288.dp),
            shape = RoundedCornerShape(28.dp),
            color = menuSurface,
            shadowElevation = 18.dp
        ) {
            Column(Modifier.padding(vertical = 10.dp)) {
                ChatBackend.entries.forEach { option ->
                    val locked = option.isCloud && option !in configured
                    val detail = when {
                        locked -> "API key required"
                        option == ChatBackend.AETHER && loading ->
                            "On-device · Loading ${(loadProgress * 100).toInt()}%"
                        option == ChatBackend.AETHER && modelLoaded -> "On-device · Offline"
                        option == ChatBackend.AETHER && backend.isCloud -> "On-device · Tap to load"
                        option == ChatBackend.AETHER -> "On-device · Unavailable"
                        else -> option.subtitle
                    }
                    ModelOptionRow(
                        title = option.menuTitle(),
                        detail = detail,
                        selected = option == backend,
                        locked = locked,
                        onClick = { onSelect(option) }
                    )
                }

                HorizontalDivider(
                    color = dividerColor,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                )

                if (onOpenSettings != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenSettings)
                            .padding(start = 56.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Model & API settings",
                            color = colors.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Normal
                        )
                        Icon(
                            Icons.Outlined.ChevronRight,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    Text(
                        "Live mode is configured separately.",
                        modifier = Modifier.padding(start = 56.dp, end = 20.dp, top = 10.dp, bottom = 10.dp),
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelOptionRow(
    title: String,
    detail: String,
    selected: Boolean,
    locked: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalAetherColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 14.dp, end = 20.dp, top = 13.dp, bottom = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(42.dp), contentAlignment = Alignment.Center) {
            when {
                selected -> Icon(
                    Icons.Outlined.Check,
                    contentDescription = "Selected",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
                locked -> Icon(
                    Icons.Outlined.Lock,
                    contentDescription = "Locked",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Normal,
                lineHeight = 22.sp
            )
            Spacer(Modifier.height(2.dp))
            Text(
                detail,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 18.sp
            )
        }
    }
}

/** Places the dropdown directly beneath the header trigger, aligned to its gutter. */
private class AnchorBelowProvider(
    private val anchor: LayoutCoordinates?,
    private val density: Density
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val bounds = runCatching { anchor?.boundsInWindow() }.getOrNull()
        val left = bounds?.left?.toInt() ?: anchorBounds.left
        val top = bounds?.top?.toInt() ?: anchorBounds.top
        val bottom = bounds?.bottom?.toInt() ?: anchorBounds.bottom
        val horizontalPull = with(density) { 14.dp.roundToPx() }
        val edgeMargin = with(density) { 12.dp.roundToPx() }
        val gap = with(density) { 4.dp.roundToPx() }
        val maxX = (windowSize.width - popupContentSize.width - edgeMargin).coerceAtLeast(edgeMargin)
        val x = (left - horizontalPull).coerceIn(edgeMargin, maxX)
        val below = bottom + gap
        val y = if (below + popupContentSize.height <= windowSize.height) below
        else (top - popupContentSize.height - gap).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}
