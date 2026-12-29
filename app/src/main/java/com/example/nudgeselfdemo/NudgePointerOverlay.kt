package com.example.nudgeselfdemo

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen non-touchable, non-focusable accessibility overlay backed by a custom
 * Android [View] drawing directly on [Canvas] with [Paint] and [ValueAnimator].
 */
class NudgePointerOverlay(context: Context) {

    val serviceContext = context // ✅ Keep the AccessibilityService context directly!

    private val windowManager =
        serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: PointerOverlayView? = null

    fun attach() {
        mainHandler.post {
            val view = ensureAttached()
            val bounds = fetchDisplayBounds()
            val attached = view != null && view.isAttachedToWindow
            if (view != null) {
                view.visibility = View.VISIBLE
                view.alpha = 1f
                view.invalidate()
            }
            Log.d("NUDGE_DEBUG", "attach(): attached=$attached, w=${bounds.width()}, h=${bounds.height()}")
        }
    }

    fun showCommand(command: NudgeCommand, onDisplayed: (() -> Unit)? = null) {
        val boundsDesc = when (command) {
            is NudgeCommand.Point -> command.targetBounds.toShortString()
            is NudgeCommand.TypeHint -> command.targetBounds.toShortString()
            else -> "none"
        }
        Log.d("NUDGE_DEBUG", "showCommand(): command=$command, targetBounds=$boundsDesc")

        val apply = {
            val view = ensureAttached()
            if (view != null) {
                view.visibility = View.VISIBLE
                view.alpha = 1f
                view.updateCommand(command)
                view.invalidate()
                onDisplayed?.invoke()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply()
        } else {
            mainHandler.post(apply)
        }
    }

    fun hide() {
        mainHandler.post {
            overlayView?.let { view ->
                view.clearCommand()
                view.visibility = View.GONE
            }
        }
    }

    fun release() {
        mainHandler.post {
            val view = overlayView ?: return@post
            overlayView = null
            view.clearCommand()
            runCatching {
                windowManager.removeViewImmediate(view)
            }
        }
    }

    private fun ensureAttached(): PointerOverlayView? {
        val existing = overlayView
        if (existing != null && existing.isAttachedToWindow) {
            return existing
        }
        if (existing != null) {
            runCatching { windowManager.removeViewImmediate(existing) }
            overlayView = null
        }

        val bounds = fetchDisplayBounds()
        val view = PointerOverlayView(serviceContext).apply {
            visibility = View.VISIBLE
            alpha = 1f
        }

        val params = WindowManager.LayoutParams(
            bounds.width(),
            bounds.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            width = bounds.width()
            height = bounds.height()
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        return try {
            windowManager.addView(view, params)
            overlayView = view
            view
        } catch (e: Exception) {
            Log.e("NUDGE_DEBUG", "ensureAttached(): failed to addView", e)
            null
        }
    }

    private fun fetchDisplayBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
    }

    private class PointerOverlayView(context: Context) : View(context) {

        init {
            setWillNotDraw(false)
        }

        private val density = resources.displayMetrics.density
        private fun dp(value: Float): Float = value * density
        private fun sp(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

        private var currentCommand: NudgeCommand? = null

        private var pointerX: Float = 0f
        private var pointerY: Float = 0f
        private var hasInitializedPointer = false
        private var slideFromX: Float = 0f
        private var slideFromY: Float = 0f
        private var slideToX: Float = 0f
        private var slideToY: Float = 0f

        private var pulseProgress: Float = 0f
        private var swipeProgress: Float = 0f

        private val targetRectF = RectF()
        private val bubbleRectF = RectF()
        private val badgeRectF = RectF()
        private val debugBadgeRectF = RectF()
        private val cursorPath = Path()

        // Debug pill paints
        private val debugBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.MAGENTA
        }
        private val debugBadgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            color = Color.WHITE
        }
        private val debugBadgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = sp(12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        // Pointer & instruction paints
        private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val highlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3.5f)
        }
        private val pulseRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3f)
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(9f)
            strokeCap = Paint.Cap.ROUND
        }
        private val cursorShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(6f)
            strokeJoin = Paint.Join.ROUND
            color = Color.argb(235, 17, 24, 39)
        }
        private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val cursorInnerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.8f)
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(242, 17, 24, 39)
        }
        private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.rgb(255, 213, 79)
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp(11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val instructionTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = sp(16.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        private val slideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                pointerX = slideFromX + (slideToX - slideFromX) * f
                pointerY = slideFromY + (slideToY - slideFromY) * f
                invalidate()
            }
        }

        private val pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                pulseProgress = anim.animatedValue as Float
                invalidate()
            }
        }

        private val swipeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                swipeProgress = anim.animatedValue as Float
                invalidate()
            }
        }

        fun updateCommand(command: NudgeCommand) {
            val previous = currentCommand
            currentCommand = command

            when (command) {
                is NudgeCommand.Point, is NudgeCommand.TypeHint -> {
                    swipeAnimator.cancel()
                    if (!pulseAnimator.isRunning) {
                        pulseAnimator.start()
                    }
                    val bounds = targetBoundsOf(command)
                    val targetX = bounds.exactCenterX()
                    val targetY = bounds.exactCenterY()

                    if (!hasInitializedPointer || previous is NudgeCommand.SwipeHint) {
                        val dm = resources.displayMetrics
                        pointerX = dm.widthPixels * 0.5f
                        pointerY = dm.heightPixels * 0.5f
                        hasInitializedPointer = true
                    }

                    if (abs(slideToX - targetX) > dp(2f) || abs(slideToY - targetY) > dp(2f)) {
                        slideAnimator.cancel()
                        slideFromX = pointerX
                        slideFromY = pointerY
                        slideToX = targetX
                        slideToY = targetY
                        slideAnimator.start()
                    }
                }

                is NudgeCommand.SwipeHint -> {
                    slideAnimator.cancel()
                    pulseAnimator.cancel()
                    if (!swipeAnimator.isRunning) {
                        swipeAnimator.start()
                    }
                }

                is NudgeCommand.Done -> {
                    slideAnimator.cancel()
                    pulseAnimator.cancel()
                    swipeAnimator.cancel()
                    hasInitializedPointer = false
                    slideToX = 0f
                    slideToY = 0f
                }
            }

            invalidate()
        }

        fun clearCommand() {
            currentCommand = null
            hasInitializedPointer = false
            slideToX = 0f
            slideToY = 0f
            slideAnimator.cancel()
            pulseAnimator.cancel()
            swipeAnimator.cancel()
            invalidate()
        }

        override fun onDetachedFromWindow() {
            slideAnimator.cancel()
            pulseAnimator.cancel()
            swipeAnimator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            Log.d("NUDGE_DEBUG", "onDraw called, canvas=${canvas.width}x${canvas.height}")

            // Always draw persistent debug badge when attached, even if currentCommand == null
            drawDebugBadge(canvas)

            val command = currentCommand ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            when (command) {
                is NudgeCommand.Point, is NudgeCommand.TypeHint -> {
                    val raw = targetBoundsOf(command)
                    val isType = command is NudgeCommand.TypeHint
                    val accent = if (isType) Color.rgb(59, 130, 246) else Color.rgb(255, 193, 7)

                    val pad = dp(6f)
                    val left = (raw.left - pad).coerceAtLeast(dp(4f))
                    val top = (raw.top - pad).coerceAtLeast(dp(4f))
                    val right = (raw.right + pad).coerceAtMost(w - dp(4f))
                    val bottom = (raw.bottom + pad).coerceAtMost(h - dp(4f))
                    targetRectF.set(
                        left,
                        top,
                        max(left + dp(28f), right),
                        max(top + dp(28f), bottom)
                    )

                    highlightFillPaint.color = Color.argb(
                        40,
                        Color.red(accent),
                        Color.green(accent),
                        Color.blue(accent)
                    )
                    highlightStrokePaint.color = accent
                    canvas.drawRoundRect(targetRectF, dp(14f), dp(14f), highlightFillPaint)
                    canvas.drawRoundRect(targetRectF, dp(14f), dp(14f), highlightStrokePaint)

                    // Glowing pulsing ring around the cursor tip
                    val cx = pointerX.coerceIn(dp(16f), w - dp(16f))
                    val cy = pointerY.coerceIn(dp(16f), h - dp(16f))
                    val ringAlpha = ((1f - pulseProgress) * 210f).toInt().coerceIn(0, 255)
                    pulseRingPaint.color = Color.argb(
                        ringAlpha,
                        Color.red(accent),
                        Color.green(accent),
                        Color.blue(accent)
                    )
                    val pulseRadius = dp(14f + pulseProgress * 28f)
                    canvas.drawCircle(cx, cy, pulseRadius, pulseRingPaint)

                    drawArrowCursor(canvas, cx, cy, accent)
                    drawInstructionPill(
                        canvas = canvas,
                        badge = if (isType) "TYPE" else "TAP",
                        badgeColor = accent,
                        borderColor = Color.rgb(255, 213, 79),
                        instruction = command.spokenText(),
                        anchorX = cx,
                        anchorY = cy,
                        screenW = w,
                        screenH = h
                    )
                }

                is NudgeCommand.SwipeHint -> {
                    val accent = Color.rgb(255, 193, 7)
                    val cx = w * 0.5f
                    val cy = h * 0.54f
                    val spanX = w * 0.30f
                    val spanY = h * 0.18f

                    var startX = cx
                    var startY = cy
                    var endX = cx
                    var endY = cy
                    when (command.direction) {
                        SwipeDirection.LEFT -> {
                            startX = cx + spanX
                            endX = cx - spanX
                        }
                        SwipeDirection.RIGHT -> {
                            startX = cx - spanX
                            endX = cx + spanX
                        }
                        SwipeDirection.UP -> {
                            startY = cy + spanY
                            endY = cy - spanY
                        }
                        SwipeDirection.DOWN -> {
                            startY = cy - spanY
                            endY = cy + spanY
                        }
                    }

                    val curX = startX + (endX - startX) * swipeProgress
                    val curY = startY + (endY - startY) * swipeProgress

                    trailPaint.color = Color.argb(135, 255, 193, 7)
                    canvas.drawLine(startX, startY, endX, endY, trailPaint)

                    highlightFillPaint.color = Color.argb(95, 255, 193, 7)
                    canvas.drawCircle(curX, curY, dp(24f), highlightFillPaint)

                    drawArrowCursor(canvas, curX, curY, accent)
                    drawInstructionPill(
                        canvas = canvas,
                        badge = "SWIPE",
                        badgeColor = accent,
                        borderColor = Color.rgb(255, 213, 79),
                        instruction = command.instruction,
                        anchorX = cx,
                        anchorY = min(startY, endY) - dp(16f),
                        screenW = w,
                        screenH = h,
                        forceAbove = true
                    )
                }

                is NudgeCommand.Done -> {
                    drawInstructionPill(
                        canvas = canvas,
                        badge = "DONE",
                        badgeColor = Color.rgb(22, 163, 74),
                        borderColor = Color.rgb(34, 197, 94),
                        instruction = command.summary,
                        anchorX = w * 0.5f,
                        anchorY = h * 0.16f,
                        screenW = w,
                        screenH = h,
                        forceAbove = false
                    )
                }
            }
        }

        private fun drawDebugBadge(canvas: Canvas) {
            val label = "NUDGE OVERLAY ACTIVE"
            val x = 60f
            val y = 140f
            val padH = dp(10f)
            val padV = dp(6f)
            val textW = debugBadgeTextPaint.measureText(label)
            val fm = debugBadgeTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent

            debugBadgeRectF.set(x, y, x + textW + padH * 2, y + textH + padV * 2)
            canvas.drawRoundRect(debugBadgeRectF, dp(12f), dp(12f), debugBadgeBgPaint)
            canvas.drawRoundRect(debugBadgeRectF, dp(12f), dp(12f), debugBadgeBorderPaint)
            canvas.drawText(label, x + padH, y + padV - fm.ascent, debugBadgeTextPaint)
        }

        private fun drawArrowCursor(canvas: Canvas, tipX: Float, tipY: Float, fillColor: Int) {
            cursorPath.reset()
            cursorPath.moveTo(tipX, tipY)
            cursorPath.lineTo(tipX + dp(30f), tipY + dp(20f))
            cursorPath.lineTo(tipX + dp(16f), tipY + dp(22f))
            cursorPath.lineTo(tipX + dp(24f), tipY + dp(38f))
            cursorPath.lineTo(tipX + dp(16f), tipY + dp(41f))
            cursorPath.lineTo(tipX + dp(8f), tipY + dp(25f))
            cursorPath.lineTo(tipX + dp(1f), tipY + dp(36f))
            cursorPath.close()

            cursorFillPaint.color = fillColor
            canvas.drawPath(cursorPath, cursorShadowPaint)
            canvas.drawPath(cursorPath, cursorFillPaint)
            canvas.drawPath(cursorPath, cursorInnerBorderPaint)
        }

        private fun drawInstructionPill(
            canvas: Canvas,
            badge: String,
            badgeColor: Int,
            borderColor: Int,
            instruction: String,
            anchorX: Float,
            anchorY: Float,
            screenW: Float,
            screenH: Float,
            forceAbove: Boolean? = null
        ) {
            val sideMargin = dp(16f)
            val topBottomMargin = dp(48f)
            val padH = dp(16f)
            val padV = dp(12f)
            val maxTextWidth = min(dp(290f), screenW - sideMargin * 2 - padH * 2).toInt().coerceAtLeast(100)

            val textLayout = StaticLayout.Builder
                .obtain(instruction, 0, instruction.length, instructionTextPaint, maxTextWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(dp(2f), 1f)
                .setIncludePad(false)
                .build()

            var longestLine = 0f
            for (i in 0 until textLayout.lineCount) {
                longestLine = max(longestLine, textLayout.getLineWidth(i))
            }

            val badgeTextWidth = badgeTextPaint.measureText(badge)
            val badgePadH = dp(8f)
            val badgePadV = dp(3f)
            val badgeWidth = badgeTextWidth + badgePadH * 2
            val badgeHeight = dp(18f) + badgePadV
            val gapBetweenBadgeAndText = dp(6f)

            val contentWidth = max(longestLine, badgeWidth)
            val pillW = contentWidth + padH * 2
            val pillH = padV * 2 + badgeHeight + gapBetweenBadgeAndText + textLayout.height

            val placeAbove = forceAbove ?: (anchorY > screenH * 0.52f)
            val offsetGap = dp(44f)
            val pillX = (anchorX - pillW / 2f)
                .coerceIn(sideMargin, max(sideMargin, screenW - pillW - sideMargin))
            val pillY = if (placeAbove) {
                (anchorY - pillH - dp(20f)).coerceAtLeast(topBottomMargin)
            } else {
                (anchorY + offsetGap).coerceAtMost(max(topBottomMargin, screenH - pillH - topBottomMargin))
            }

            bubbleRectF.set(pillX, pillY, pillX + pillW, pillY + pillH)
            bubbleBorderPaint.color = borderColor
            canvas.drawRoundRect(bubbleRectF, dp(16f), dp(16f), bubbleBgPaint)
            canvas.drawRoundRect(bubbleRectF, dp(16f), dp(16f), bubbleBorderPaint)

            val badgeLeft = pillX + padH
            val badgeTop = pillY + padV
            badgeRectF.set(badgeLeft, badgeTop, badgeLeft + badgeWidth, badgeTop + badgeHeight)
            badgeBgPaint.color = badgeColor
            canvas.drawRoundRect(badgeRectF, dp(6f), dp(6f), badgeBgPaint)

            badgeTextPaint.color = if (badgeColor == Color.rgb(255, 193, 7)) {
                Color.rgb(17, 24, 39)
            } else {
                Color.WHITE
            }
            val badgeBaseline = badgeTop + badgeHeight / 2f -
                (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
            canvas.drawText(badge, badgeLeft + badgePadH, badgeBaseline, badgeTextPaint)

            canvas.save()
            canvas.translate(pillX + padH, badgeTop + badgeHeight + gapBetweenBadgeAndText)
            textLayout.draw(canvas)
            canvas.restore()
        }

        private fun targetBoundsOf(command: NudgeCommand): Rect = when (command) {
            is NudgeCommand.Point -> command.targetBounds
            is NudgeCommand.TypeHint -> command.targetBounds
            else -> Rect()
        }
    }
}
