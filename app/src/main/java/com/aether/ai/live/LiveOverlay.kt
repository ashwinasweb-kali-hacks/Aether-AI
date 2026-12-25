package com.aether.ai.live

import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class LiveOverlay(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private var edge: LiveEdgeView? = null
    private var card: LinearLayout? = null
    private var header: TextView? = null
    private var activityIcon: OverlayWaveform? = null
    private var indicator: View? = null
    private val indicatorBackground = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL
    }
    private var response: TextView? = null
    private var mute: TextView? = null
    private var source: TextView? = null
    private var expanded = false
    private var hiding = false
    private var shownActivity: IslandActivity? = null
    private val layoutFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

    fun refresh() {
        val state = LiveSession.state.value
        if (!state.active || !Settings.canDrawOverlays(context)) {
            close()
            return
        }
        if (LiveSession.activityVisible.value) {
            hide()
            return
        }
        if (hiding) {
            close()
        }
        if (edge == null) {
            val view = LiveEdgeView(context)
            val params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                layoutFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                alpha = 0.65f
                drawAcrossInsets()
            }
            if (runCatching { windows.addView(view, params) }.isSuccess) {
                edge = view
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(250).start()
            }
        }
        if (card == null) addCard()
        val activity = when {
            state.phase == LivePhase.STARTING -> IslandActivity.STARTING
            state.conversationState == LiveConversationState.RECONNECTING -> IslandActivity.RECONNECTING
            state.conversationState == LiveConversationState.TRANSCRIBING -> IslandActivity.TRANSCRIBING
            state.phase == LivePhase.THINKING ||
                state.conversationState == LiveConversationState.UNDERSTANDING ||
                state.conversationState == LiveConversationState.PROCESSING -> IslandActivity.THINKING
            state.phase == LivePhase.SPEAKING -> IslandActivity.SPEAKING
            state.userSpeaking && !state.muted -> IslandActivity.LISTENING
            state.source == LiveSource.SCREEN && !state.muted -> IslandActivity.SHARING
            state.source == LiveSource.CAMERA && !state.muted -> IslandActivity.CAMERA
            state.muted -> IslandActivity.MUTED
            else -> IslandActivity.LISTENING
        }
        val modeTag = when {
            state.componentStatus.anyFallback -> if (state.liveMode == LiveMode.ONLINE) " • Fallback" else " • Offline"
            state.liveMode == LiveMode.ONLINE -> " • Online"
            else -> " • Offline"
        }
        val fullHeader = activity.label + modeTag
        if (shownActivity != activity || header?.text?.toString() != fullHeader) {
            shownActivity = activity
            header?.text = fullHeader
            activityIcon?.update(activity)
            indicatorBackground.setColor(activity.color)
            indicator?.invalidate()
            indicator?.let {
                it.animate().cancel()
                it.scaleX = .58f
                it.scaleY = .58f
                it.animate().scaleX(1f).scaleY(1f).setDuration(190)
                    .setInterpolator(OvershootInterpolator(1.2f)).start()
            }
        }
        if (expanded) {
            response?.updateLabel(state.reply.ifBlank { "Speak to Aether" }.takeLast(450))
            mute?.updateLabel(if (state.muted) "Unmute" else "Mute")
            source?.updateLabel(if (state.source == LiveSource.NONE) "Return to camera and sharing controls" else "Stop camera or screen")
        }
    }

    private fun addCard() {
        val root = object : LinearLayout(context) {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
                super.onConfigurationChanged(newConfig)
                val current = layoutParams as? WindowManager.LayoutParams ?: return
                if (anchor(current)) post {
                    if (card === this) runCatching { windows.updateViewLayout(this, current) }
                }
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xff0a0b0d.toInt())
                cornerRadius = dp(25).toFloat()
            }
        }
        fun button(label: String, click: () -> Unit) = TextView(context).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setPadding(dp(13), 0, dp(13), 0)
            setTextColor(0xffe4f6ff.toInt())
            setOnClickListener { click() }
        }
        val actions = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val controls = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = dp((resources.configuration.screenHeightDp - 100).coerceAtLeast(120))
                val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), limit)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST))
            }
        }.apply {
            visibility = View.GONE
            addView(actions)
        }
        val compact = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(15), 0)
            isFocusable = true
        }
        fun showOptions(show: Boolean) {
            if (expanded == show) return
            expanded = show
            controls.animate().cancel()
            if (show) {
                val wasHidden = controls.visibility != View.VISIBLE
                controls.visibility = View.VISIBLE
                if (wasHidden) {
                    controls.alpha = 0f
                    controls.translationY = -dp(7).toFloat()
                }
                controls.animate().alpha(1f).translationY(0f).setDuration(210)
                    .setInterpolator(DecelerateInterpolator()).start()
            } else {
                controls.animate().alpha(0f).translationY(-dp(7).toFloat()).setDuration(150)
                    .setInterpolator(DecelerateInterpolator()).withEndAction {
                        if (!expanded) controls.visibility = View.GONE
                    }.start()
            }
            compact.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            refresh()
        }
        val open = { context.startActivity(LiveService.openIntent(context)) }
        compact.setOnClickListener { showOptions(!expanded) }
        compact.setOnLongClickListener { showOptions(true); true }
        bindGestures(compact, ::showOptions, open)
        val waveform = OverlayWaveform(context)
        activityIcon = waveform
        compact.addView(waveform, LinearLayout.LayoutParams(dp(31), dp(27)))
        header = TextView(context).apply {
            textSize = 13.5f
            setTextColor(0xfff4f6f9.toInt())
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), 0, dp(8), 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also { compact.addView(it, LinearLayout.LayoutParams(0, -1, 1f)) }
        indicator = View(context).apply {
            background = indicatorBackground
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { compact.addView(it, LinearLayout.LayoutParams(dp(8), dp(8))) }
        root.addView(compact, LinearLayout.LayoutParams(-1, dp(48)))
        fun action(value: String) = LiveSession.dispatch(context, value)
        val latest = TextView(context).apply {
            maxWidth = dp(285)
            maxLines = 5
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(0xffd0e6f8.toInt())
            setPadding(dp(12), dp(5), dp(12), dp(8))
        }
        response = latest
        actions.addView(latest)
        mute = button("Mute") { action(LiveService.MUTE) }.also(actions::addView)
        actions.addView(button("Interrupt reply") { action(LiveService.INTERRUPT) })
        source = button("Stop sharing") {
            if (LiveSession.state.value.source == LiveSource.NONE) open() else action(LiveService.SOURCE_OFF)
        }.also(actions::addView)
        actions.addView(button("Open Live", open))
        actions.addView(button("Toggle edge glow") { action(LiveService.GLOW) })
        actions.addView(button("End Live") { action(LiveService.END) })
        actions.addView(button("Stop AI") { action(LiveService.STOP_AI) })
        actions.setPadding(dp(7), 0, dp(7), dp(6))
        root.addView(controls, LinearLayout.LayoutParams(-1, -2))
        val params = WindowManager.LayoutParams(dp(210), -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            layoutFlags or WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or if (Build.VERSION.SDK_INT >= 30) Gravity.LEFT else Gravity.CENTER_HORIZONTAL
            y = dp(8)
            drawAcrossInsets()
        }
        anchor(params)
        root.alpha = 0f
        root.scaleX = .82f
        root.scaleY = .82f
        root.translationY = -dp(12).toFloat()
        root.pivotY = 0f
        if (runCatching { windows.addView(root, params) }.isSuccess) {
            card = root
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(245).setInterpolator(OvershootInterpolator(.65f)).start()
        }
    }

    private fun bindGestures(view: View, expand: (Boolean) -> Unit, open: () -> Unit) {
        var displacement = 0f
        var horizontal = false
        var downX = 0f
        var downY = 0f
        var holdCancelled = false
        var held = false
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val holdTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        val hold = Runnable {
            if (!holdCancelled && !held && view.isAttachedToWindow) held = view.performLongClick()
        }
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                displacement = 0f
                horizontal = false
                view.animate().scaleX(.97f).scaleY(.95f).setDuration(85).start()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean =
                if (held || holdCancelled) true else view.performClick()

            override fun onDoubleTap(e: MotionEvent): Boolean {
                view.removeCallbacks(hold)
                holdCancelled = true
                open()
                return true
            }

            override fun onScroll(first: MotionEvent?, current: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (first == null) return false
                displacement = current.rawY - first.rawY
                horizontal = kotlin.math.abs(current.rawX - first.rawX) > kotlin.math.abs(displacement)
                if (!horizontal) {
                    view.translationY = (displacement * .17f).coerceIn(-dp(7).toFloat(), dp(14).toFloat())
                }
                return true
            }
        }).apply { setIsLongpressEnabled(false) }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.removeCallbacks(hold)
                    downX = event.rawX
                    downY = event.rawY
                    holdCancelled = false
                    held = false
                    view.postDelayed(hold, holdTimeout)
                }
                MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(event.rawX - downX) > touchSlop ||
                    kotlin.math.abs(event.rawY - downY) > touchSlop) {
                    holdCancelled = true
                    view.removeCallbacks(hold)
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(hold)
                    if (event.eventTime - event.downTime >= holdTimeout) hold.run()
                }
                MotionEvent.ACTION_CANCEL -> {
                    holdCancelled = true
                    view.removeCallbacks(hold)
                }
            }
            detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (event.actionMasked == MotionEvent.ACTION_UP && !held && !horizontal && kotlin.math.abs(displacement) >= dp(17)) {
                    expand(displacement > 0)
                }
                view.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(180)
                    .setInterpolator(OvershootInterpolator(.65f)).start()
            }
            true
        }
    }

    private fun WindowManager.LayoutParams.drawAcrossInsets() {
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(0)
            setFitInsetsSides(0)
        }
    }

    private fun anchor(params: WindowManager.LayoutParams): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val metrics = windows.currentWindowMetrics
        val insets = metrics.windowInsets
        val cutout = insets.displayCutout
        val notch = cutout?.boundingRectTop?.takeUnless { it.isEmpty }
        val displayWidth = metrics.bounds.width()
        if (displayWidth < 1) return false
        val width = minOf(dp(210), (displayWidth - dp(16)).coerceAtLeast(1))
        val centerX = notch?.centerX() ?: displayWidth / 2
        val x = (centerX - width / 2).coerceIn(0, displayWidth - width)
        val y = if (notch != null) {
            maxOf(dp(8), notch.centerY() - dp(15))
        } else {
            maxOf(insets.getInsets(WindowInsets.Type.statusBars()).top, cutout?.safeInsetTop ?: 0) + dp(5)
        }
        if (params.x == x && params.y == y && params.width == width) return false
        params.x = x
        params.y = y
        params.width = width
        return true
    }

    private fun hide() {
        val root = card
        if (root == null) {
            close()
            return
        }
        if (hiding) return
        hiding = true
        root.postDelayed({
            if (card === root && hiding) (root.layoutParams as? WindowManager.LayoutParams)?.let { params ->
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                params.alpha = .25f
                runCatching { windows.updateViewLayout(root, params) }
            }
        }, 95)
        edge?.animate()?.alpha(0f)?.setDuration(150)?.start()
        root.animate().alpha(0f).scaleX(.9f).scaleY(.87f).translationY(-dp(9).toFloat())
            .setDuration(155).setInterpolator(DecelerateInterpolator())
            .withEndAction { if (card === root && hiding) close() }.start()
    }

    fun close() {
        hiding = false
        card?.let { it.animate().cancel(); runCatching { windows.removeViewImmediate(it) } }
        edge?.let { it.animate().cancel(); runCatching { windows.removeViewImmediate(it) } }
        card = null
        edge = null
        header = null
        activityIcon = null
        indicator = null
        response = null
        mute = null
        source = null
        expanded = false
        shownActivity = null
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private fun TextView.updateLabel(value: String) {
        if (text?.toString() != value) text = value
    }
}

private enum class IslandActivity(val label: String, val color: Int) {
    STARTING("Starting Live", 0xffaeb3bd.toInt()),
    LISTENING("Listening", 0xff36cb83.toInt()),
    TRANSCRIBING("Transcribing", 0xff70d6ff.toInt()),
    THINKING("Thinking", 0xffaeb3bd.toInt()),
    SPEAKING("Speaking", 0xff65aaff.toInt()),
    RECONNECTING("Reconnecting", 0xffffb020.toInt()),
    CAMERA("Camera active", 0xff36cb83.toInt()),
    SHARING("Sharing screen", 0xffbd9aff.toInt()),
    MUTED("Mic muted", 0xffaeb3bd.toInt())
}

private class OverlayWaveform(context: Context) : View(context) {
    private var activity = IslandActivity.STARTING
    private var easedLevel = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.resources.displayMetrics.density * 2.5f
    }
    private val cameraLens = Path()

    fun update(next: IslandActivity) {
        activity = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        paint.color = activity.color
        paint.alpha = 255
        val w = width.toFloat()
        val h = height.toFloat()
        val center = h / 2
        paint.style = Paint.Style.FILL
        if (activity == IslandActivity.CAMERA) {
            canvas.drawRoundRect(w * .1f, h * .27f, w * .61f, h * .73f, h * .12f, h * .12f, paint)
            cameraLens.reset()
            cameraLens.moveTo(w * .56f, h * .4f)
            cameraLens.lineTo(w * .9f, h * .26f)
            cameraLens.lineTo(w * .9f, h * .74f)
            cameraLens.lineTo(w * .56f, h * .6f)
            cameraLens.close()
            canvas.drawPath(cameraLens, paint)
            return
        }
        if (activity == IslandActivity.SHARING) {
            paint.style = Paint.Style.STROKE
            canvas.drawRoundRect(w * .13f, h * .23f, w * .87f, h * .65f, h * .08f, h * .08f, paint)
            canvas.drawLine(w * .5f, h * .69f, w * .5f, h * .8f, paint)
            canvas.drawLine(w * .36f, h * .8f, w * .64f, h * .8f, paint)
            return
        }
        val time = SystemClock.uptimeMillis() / 170.0
        val waveform = activity == IslandActivity.LISTENING || activity == IslandActivity.SPEAKING
        easedLevel += ((if (waveform) LiveSession.level.value else 0f) - easedLevel) * .24f
        val count = if (waveform) 6 else 3
        for (i in 1..count) {
            val x = w * i.toFloat() / (count + 1)
            if (!waveform) {
                if (activity == IslandActivity.THINKING || activity == IslandActivity.TRANSCRIBING) {
                    paint.alpha = (165 + 70 * kotlin.math.sin(time + i)).toInt()
                }
                canvas.drawCircle(x, center, paint.strokeWidth * .72f, paint)
            } else {
                val shape = when (i) { 1, 6 -> .13f; 3 -> .35f; 4 -> .21f; else -> .27f }
                val flutter = kotlin.math.sin(time * 1.6 + i).toFloat()
                val extent = h * (shape * (.78f + .22f * flutter) + easedLevel * (.15f + .08f * flutter))
                canvas.drawLine(x, center - extent, x, center + extent, paint)
            }
        }
        if (waveform || activity == IslandActivity.THINKING || activity == IslandActivity.TRANSCRIBING) {
            postInvalidateOnAnimation()
        }
    }
}

internal class LiveEdgeView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val matrix = Matrix()
    private var shader: SweepGradient? = null
    private var currentColor = 0
    private var shownLevel = 0f
    private var speechBloom = 0f
    private var lastFrame = 0L
    private var glow = 0f
    private var cachedSharing = false
    private val blend = android.animation.ArgbEvaluator()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { shader = null }

    override fun onDraw(canvas: Canvas) {
        val state = LiveSession.state.value
        if (!state.active) return
        val now = SystemClock.uptimeMillis()
        val sharing = state.source == LiveSource.SCREEN
        val elapsed = if (lastFrame == 0L) 16f else (now - lastFrame).coerceAtMost(48).toFloat()
        lastFrame = now
        shownLevel += (LiveSession.level.value - shownLevel) * (elapsed / 105f)
        val speaking = sharing && state.phase == LivePhase.SPEAKING && !state.userSpeaking
        val bloomTarget = if (speaking) .35f + shownLevel * .65f else 0f
        speechBloom += (bloomTarget - speechBloom) * (elapsed / if (speaking) 90f else 185f)
        val requestedGlow = if (sharing) (state.glow * 1.48f).coerceAtMost(1.25f) else state.glow
        glow += (requestedGlow - glow) * (elapsed / 130f)
        val target = when {
            state.error.isNotBlank() -> 0xffc15766.toInt()
            sharing && state.userSpeaking -> 0xff4ef0b3.toInt()
            speaking -> 0xff58b8ff.toInt()
            sharing && state.phase == LivePhase.THINKING -> 0xffa676ff.toInt()
            sharing -> 0xff7298ff.toInt()
            state.muted -> 0xff7b8baa.toInt()
            state.phase == LivePhase.SPEAKING -> 0xffaa79fd.toInt()
            state.phase == LivePhase.THINKING -> 0xff7188fc.toInt()
            state.source == LiveSource.CAMERA -> 0xff52cca1.toInt()
            else -> 0xff4cdeca.toInt()
        }
        val color = if (currentColor == 0 || currentColor == target) target
            else if (elapsed > 0 && now % 250L < 20) target
            else blend.evaluate(elapsed / 100f, currentColor, target) as Int
        if (shader == null || currentColor != color || cachedSharing != sharing) {
            currentColor = color
            cachedSharing = sharing
            shader = SweepGradient(width / 2f, height / 2f,
                if (sharing) intArrayOf(color, 0xdc5cb8ff.toInt(), color, 0xbb9a87ff.toInt(), color)
                else intArrayOf(color, 0x275885ff, 0xff829df7.toInt(), 0x275885ff, color), null)
            paint.shader = shader
        }
        matrix.setRotate((now % 7200L) / 20f, width / 2f, height / 2f)
        shader?.setLocalMatrix(matrix)
        val density = resources.displayMetrics.density
        val inset = density * if (sharing) 1f else 1.8f
        rect.set(inset, inset, width - inset, height - inset)
        val radius = if (android.os.Build.VERSION.SDK_INT >= 31) {
            rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat()?.takeIf { it > 0 }
        } else null
        val corner = radius ?: density * 27f
        val breath = 12f * kotlin.math.sin((now % 3600) * (2 * Math.PI / 3600)).toFloat()
        val brightness = (((if (sharing) 177 else if (state.muted) 60 else 145) +
            shownLevel * 72 + speechBloom * 60 + breath) * glow).toInt().coerceIn(0, 255)
        for (i in (if (sharing) 6 else 3) downTo 1) {
            paint.strokeWidth = density * if (sharing) {
                if (i == 1) 2.4f + speechBloom * 1.2f else i * (2.2f + speechBloom * 4.8f)
            } else i * (1.6f + shownLevel)
            paint.alpha = if (sharing && i > 1) brightness / (i * 2) else brightness / i
            canvas.drawRoundRect(rect, corner, corner, paint)
        }
        if (glow > .01f) postInvalidateOnAnimation() else postInvalidateDelayed(250)
    }
}
