package com.jarvis.assistant.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Animated arc-reactor core & rotating HUD telemetry rings for the two Reference UI
 * launcher themes (Crimson Cyber HUD and Royal Gold Tech HUD).
 */
class HudReactorRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class HudStyle { CRIMSON, GOLD }

    private var hudStyle: HudStyle = HudStyle.CRIMSON
    private var audioLevel = 0f
    private var smoothedAudio = 0f
    private var rotation = 0f
    private var pulsePhase = 0f
    private var lastFrameAt = 0L
    private var animator: ValueAnimator? = null
    private var isActiveState = false

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(6f)), 0f)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()

    init {
        setWillNotDraw(false)
    }

    fun setHudStyle(style: HudStyle) {
        if (hudStyle != style) {
            hudStyle = style
            invalidate()
        }
    }

    fun setAudioLevel(level: Float) {
        audioLevel = level.coerceIn(0f, 1f)
    }

    fun setActiveState(active: Boolean) {
        isActiveState = active
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startAnimator() else stopAnimator()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    fun pauseRendering() = stopAnimator()
    fun resumeRendering() {
        if (isAttachedToWindow && windowVisibility == VISIBLE) startAnimator()
    }

    private fun startAnimator() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 20000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                if (now - lastFrameAt < 33L) return@addUpdateListener
                lastFrameAt = now
                rotation = it.animatedValue as Float
                pulsePhase = (rotation * 4f) % 360f
                smoothedAudio += (audioLevel - smoothedAudio) * 0.25f
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f
        if (radius <= 0f) return

        val breath = (sin(Math.toRadians(pulsePhase.toDouble())).toFloat() + 1f) * 0.5f
        val energy = (smoothedAudio * 0.85f + breath * 0.15f + if (isActiveState) 0.18f else 0f).coerceIn(0f, 1.15f)

        if (hudStyle == HudStyle.CRIMSON) {
            drawCrimsonReactor(canvas, cx, cy, radius, energy)
        } else {
            drawGoldCobaltReactor(canvas, cx, cy, radius, energy)
        }
    }

    private fun drawCrimsonReactor(canvas: Canvas, cx: Float, cy: Float, radius: Float, energy: Float) {
        // Deep red radial reactor aura
        glowPaint.shader = RadialGradient(
            cx, cy, radius * (0.68f + energy * 0.08f),
            intArrayOf(
                Color.argb((180 + (energy * 65).toInt()).coerceAtMost(245), 255, 72, 58),
                Color.argb(120, 255, 36, 36),
                Color.argb(38, 160, 12, 18),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.28f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 0.72f, glowPaint)

        // Outer structural track
        ringPaint.strokeWidth = dp(1.4f)
        ringPaint.color = Color.argb(110, 255, 75, 62)
        canvas.drawCircle(cx, cy, radius * 0.94f, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.72f, ringPaint)

        // Equalizer power ticks around the middle ring (crimson arc reactor look)
        val barInner = radius * 0.43f
        val barOuterBase = radius * 0.54f
        tickPaint.strokeWidth = dp(2.3f)
        for (i in 0 until 48) {
            val angleDeg = i * 7.5 + rotation * 0.45
            val angle = Math.toRadians(angleDeg)
            val wave = ((sin(Math.toRadians(i * 22.5 + pulsePhase * 2.0)) + 1.0) * 0.5).toFloat()
            val extra = dp(4f) * wave * (0.4f + energy)
            val isCardinal = i % 6 == 0
            tickPaint.color = if (isCardinal) Color.argb(235, 255, 130, 118) else Color.argb(175, 255, 58, 48)
            val sx = cx + cos(angle).toFloat() * barInner
            val sy = cy + sin(angle).toFloat() * barInner
            val ex = cx + cos(angle).toFloat() * (barOuterBase + extra)
            val ey = cy + sin(angle).toFloat() * (barOuterBase + extra)
            canvas.drawLine(sx, sy, ex, ey, tickPaint)
        }

        // Counter-rotating neon arcs
        arcPaint.strokeWidth = dp(2.8f)
        arcPaint.color = Color.argb(235, 255, 86, 72)
        rect.set(cx - radius * 0.64f, cy - radius * 0.64f, cx + radius * 0.64f, cy + radius * 0.64f)
        canvas.drawArc(rect, rotation, 72f, false, arcPaint)
        canvas.drawArc(rect, rotation + 120f, 52f, false, arcPaint)
        canvas.drawArc(rect, rotation + 240f, 68f, false, arcPaint)

        // Inner reactor circle
        arcPaint.strokeWidth = dp(2.2f)
        arcPaint.color = Color.argb(220, 255, 165, 152)
        rect.set(cx - radius * 0.34f, cy - radius * 0.34f, cx + radius * 0.34f, cy + radius * 0.34f)
        canvas.drawArc(rect, -rotation * 1.4f, 110f, false, arcPaint)
        canvas.drawArc(rect, -rotation * 1.4f + 180f, 110f, false, arcPaint)

        // Dashed outer telemetry ring
        dashPaint.strokeWidth = dp(1.5f)
        dashPaint.color = Color.argb(145, 255, 90, 78)
        rect.set(cx - radius * 0.84f, cy - radius * 0.84f, cx + radius * 0.84f, cy + radius * 0.84f)
        canvas.drawArc(rect, -rotation * 0.35f, 360f, false, dashPaint)

        // Core center glow dot
        ringPaint.strokeWidth = dp(1.6f)
        ringPaint.color = Color.argb(230, 255, 196, 188)
        canvas.drawCircle(cx, cy, radius * (0.21f + energy * 0.02f), ringPaint)
    }

    private fun drawGoldCobaltReactor(canvas: Canvas, cx: Float, cy: Float, radius: Float, energy: Float) {
        // Electric cobalt blue inner reactor aura
        glowPaint.shader = RadialGradient(
            cx, cy, radius * (0.68f + energy * 0.07f),
            intArrayOf(
                Color.argb((170 + (energy * 65).toInt()).coerceAtMost(240), 56, 189, 248),
                Color.argb(110, 30, 110, 235),
                Color.argb(35, 12, 46, 118),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 0.72f, glowPaint)

        // Gold outer orbital frame ring
        ringPaint.strokeWidth = dp(2.0f)
        ringPaint.color = Color.argb(185, 242, 198, 90)
        canvas.drawCircle(cx, cy, radius * 0.94f, ringPaint)

        ringPaint.strokeWidth = dp(1.2f)
        ringPaint.color = Color.argb(135, 56, 189, 248)
        canvas.drawCircle(cx, cy, radius * 0.70f, ringPaint)

        // Brushed gold gear teeth / mechanical ticks
        val tickIn = radius * 0.58f
        val tickOut = radius * 0.67f
        tickPaint.strokeWidth = dp(2.6f)
        for (i in 0 until 36) {
            val angle = Math.toRadians(i * 10.0 + rotation * 0.4)
            tickPaint.color = if (i % 3 == 0) Color.argb(235, 248, 210, 114) else Color.argb(145, 212, 165, 62)
            val len = if (i % 3 == 0) tickOut + dp(3f) else tickOut
            canvas.drawLine(
                cx + cos(angle).toFloat() * tickIn,
                cy + sin(angle).toFloat() * tickIn,
                cx + cos(angle).toFloat() * len,
                cy + sin(angle).toFloat() * len,
                tickPaint
            )
        }

        // Cyan energy arcs
        arcPaint.strokeWidth = dp(2.8f)
        arcPaint.color = Color.argb(235, 72, 206, 255)
        rect.set(cx - radius * 0.50f, cy - radius * 0.50f, cx + radius * 0.50f, cy + radius * 0.50f)
        canvas.drawArc(rect, rotation, 86f, false, arcPaint)
        canvas.drawArc(rect, rotation + 140f, 64f, false, arcPaint)
        canvas.drawArc(rect, rotation + 260f, 70f, false, arcPaint)

        // Gold counter-rotating arcs
        arcPaint.strokeWidth = dp(2.0f)
        arcPaint.color = Color.argb(215, 242, 198, 90)
        rect.set(cx - radius * 0.77f, cy - radius * 0.77f, cx + radius * 0.77f, cy + radius * 0.77f)
        canvas.drawArc(rect, -rotation * 0.75f, 70f, false, arcPaint)
        canvas.drawArc(rect, -rotation * 0.75f + 180f, 70f, false, arcPaint)

        // Inner dial border behind the clock
        ringPaint.strokeWidth = dp(1.8f)
        ringPaint.color = Color.argb(220, 125, 218, 255)
        canvas.drawCircle(cx, cy, radius * (0.40f + energy * 0.02f), ringPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
