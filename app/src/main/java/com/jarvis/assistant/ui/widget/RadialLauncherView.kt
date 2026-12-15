package com.jarvis.assistant.ui.widget

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Interactive rotatable circular orbit launcher.
 * Arranges child nodes around a circular track while keeping any child tagged
 * "center_core" centered, and supports smooth touch rotation with inertial fling spin,
 * haptic slot ticks, and spiral entrance animation.
 */
class RadialLauncherView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private var orbitRadiusFraction = 0.405f
    private var orbitOffsetDeg = 0f
    private var lastHapticSlot = Int.MIN_VALUE

    private var isDraggingOrbit = false
    private var downX = 0f
    private var downY = 0f
    private var lastTouchAngleDeg = 0f
    private var velocityTracker: VelocityTracker? = null
    private var flingAnimator: ValueAnimator? = null
    private var entranceAnimator: ValueAnimator? = null

    var onOrbitSpinListener: ((angleDeg: Float, deltaDeg: Float) -> Unit)? = null

    var isGoldTheme: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val touchSlopPx: Float by lazy { dp(10f) }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dashedTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(8f)), 0f)
    }
    private val tetherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val apexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val orbitRect = RectF()

    init {
        setWillNotDraw(false)
    }

    override fun dispatchDraw(canvas: Canvas) {
        drawOrbitHudBackdrop(canvas)
        super.dispatchDraw(canvas)
    }

    private fun drawOrbitHudBackdrop(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val size = min(w, h)
        if (size <= 0f) return

        val orbitRadius = size * orbitRadiusFraction
        val coreEdge = size * 0.31f
        val accentHex = if (isGoldTheme) Color.rgb(242, 198, 90) else Color.rgb(255, 75, 62)
        val secondaryHex = if (isGoldTheme) Color.rgb(72, 206, 255) else Color.rgb(255, 165, 152)

        // Outer dashed orbital rail track
        dashedTrackPaint.color = Color.argb(95, Color.red(accentHex), Color.green(accentHex), Color.blue(accentHex))
        dashedTrackPaint.strokeWidth = dp(1.4f)
        orbitRect.set(cx - orbitRadius, cy - orbitRadius, cx + orbitRadius, cy + orbitRadius)
        canvas.drawArc(orbitRect, -orbitOffsetDeg * 0.35f, 360f, false, dashedTrackPaint)

        // Outer calibration perimeter ring
        val outerPerimeter = orbitRadius + dp(33f)
        trackPaint.color = Color.argb(55, Color.red(secondaryHex), Color.green(secondaryHex), Color.blue(secondaryHex))
        trackPaint.strokeWidth = dp(1.0f)
        canvas.drawCircle(cx, cy, outerPerimeter, trackPaint)

        // Compass cardinal micro ticks on perimeter ring
        for (i in 0 until 24) {
            val deg = i * 15.0 + orbitOffsetDeg * 0.25
            val rad = Math.toRadians(deg)
            val isMajor = i % 6 == 0
            trackPaint.color = if (isMajor) {
                Color.argb(170, Color.red(accentHex), Color.green(accentHex), Color.blue(accentHex))
            } else {
                Color.argb(70, Color.red(secondaryHex), Color.green(secondaryHex), Color.blue(secondaryHex))
            }
            trackPaint.strokeWidth = if (isMajor) dp(1.8f) else dp(1.0f)
            val rIn = outerPerimeter - (if (isMajor) dp(6f) else dp(3f))
            canvas.drawLine(
                cx + cos(rad).toFloat() * rIn,
                cy + sin(rad).toFloat() * rIn,
                cx + cos(rad).toFloat() * outerPerimeter,
                cy + sin(rad).toFloat() * outerPerimeter,
                trackPaint
            )
        }

        // Dynamic glowing radial tether lines connecting center reactor to each orbit node
        val nodes = orbitChildren()
        if (nodes.isNotEmpty()) {
            val startAngleDeg = -90.0 + orbitOffsetDeg
            val stepDeg = 360.0 / nodes.size
            tetherPaint.strokeWidth = dp(1.1f)
            nodes.forEachIndexed { index, _ ->
                val deg = (startAngleDeg + index * stepDeg).toFloat()
                val rad = Math.toRadians(deg.toDouble())
                val normDelta = abs(shortestAngleDelta(deg, -90f))
                val apexAlpha = if (normDelta < 28f) 145 else 68
                tetherPaint.color = Color.argb(
                    apexAlpha,
                    Color.red(secondaryHex),
                    Color.green(secondaryHex),
                    Color.blue(secondaryHex)
                )
                val endR = orbitRadius - dp(26f)
                if (endR > coreEdge) {
                    canvas.drawLine(
                        cx + cos(rad).toFloat() * coreEdge,
                        cy + sin(rad).toFloat() * coreEdge,
                        cx + cos(rad).toFloat() * endR,
                        cy + sin(rad).toFloat() * endR,
                        tetherPaint
                    )
                }
            }
        }

        // 12 o'clock apex targeting reticle bracket
        val apexY = cy - outerPerimeter - dp(4f)
        apexPaint.color = Color.argb(215, Color.red(accentHex), Color.green(accentHex), Color.blue(accentHex))
        apexPaint.strokeWidth = dp(2.0f)
        canvas.drawLine(cx - dp(8f), apexY, cx, apexY - dp(5f), apexPaint)
        canvas.drawLine(cx, apexY - dp(5f), cx + dp(8f), apexY, apexPaint)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            width
        } else {
            min(width, height)
        }
        val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (child.tag == "center_core") {
                val coreSize = (size * 0.66f).toInt()
                val coreSpec = MeasureSpec.makeMeasureSpec(coreSize, MeasureSpec.EXACTLY)
                child.measure(coreSpec, coreSpec)
            } else {
                measureChild(child, exact, exact)
            }
        }
        setMeasuredDimension(width, size)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val cx = w / 2f
        val cy = h / 2f

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (child.tag == "center_core") {
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val left = (cx - cw / 2f).toInt()
                val top = (cy - ch / 2f).toInt()
                child.layout(left, top, left + cw, top + ch)
            } else {
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                // Lay out at center, then GPU translationX/Y positions along the rotatable orbit
                val left = (cx - cw / 2f).toInt()
                val top = (cy - ch / 2f).toInt()
                child.layout(left, top, left + cw, top + ch)
            }
        }
        repositionOrbitNodes()
    }

    private fun orbitChildren(): List<View> {
        val list = ArrayList<View>(childCount)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != View.GONE && child.tag != "center_core") {
                list.add(child)
            }
        }
        return list
    }

    private fun repositionOrbitNodes(radiusMultiplier: Float = 1f) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val orbitRadius = size * orbitRadiusFraction * radiusMultiplier
        val nodes = orbitChildren()
        val count = nodes.size
        if (count == 0) return

        val startAngleDeg = -90.0 + orbitOffsetDeg
        val stepDeg = 360.0 / count

        nodes.forEachIndexed { index, child ->
            val deg = startAngleDeg + index * stepDeg
            val rad = Math.toRadians(deg)
            child.translationX = cos(rad).toFloat() * orbitRadius
            child.translationY = sin(rad).toFloat() * orbitRadius

            // Subtle magnetic zoom as nodes pass the 12 o'clock apex (-90 deg)
            val normDelta = abs(shortestAngleDelta(deg.toFloat(), -90f))
            val apexBoost = (1f - (normDelta / 48f)).coerceIn(0f, 1f)
            val targetScale = 1f + apexBoost * 0.11f
            if (entranceAnimator?.isRunning != true) {
                child.scaleX = targetScale
                child.scaleY = targetScale
            }
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                isDraggingOrbit = false
                if (isInOrbitBand(ev.x, ev.y)) {
                    flingAnimator?.cancel()
                    lastTouchAngleDeg = angleAt(ev.x, ev.y)
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isInOrbitBand(downX, downY)) {
                    velocityTracker?.addMovement(ev)
                    val dist = hypot(ev.x - downX, ev.y - downY)
                    if (dist > touchSlopPx) {
                        isDraggingOrbit = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDraggingOrbit) {
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isInOrbitBand(event.x, event.y)) return false
                downX = event.x
                downY = event.y
                lastTouchAngleDeg = angleAt(event.x, event.y)
                isDraggingOrbit = false
                flingAnimator?.cancel()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dist = hypot(event.x - downX, event.y - downY)
                if (!isDraggingOrbit && dist > touchSlopPx && isInOrbitBand(downX, downY)) {
                    isDraggingOrbit = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (isDraggingOrbit) {
                    val newAngle = angleAt(event.x, event.y)
                    val delta = shortestAngleDelta(newAngle, lastTouchAngleDeg)
                    lastTouchAngleDeg = newAngle
                    applyOrbitDelta(delta, emitHaptic = true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val tracker = velocityTracker
                velocityTracker = null
                if (isDraggingOrbit && tracker != null) {
                    tracker.computeCurrentVelocity(1000, 5000f)
                    val angVelDegPerSec = computeAngularVelocityDegPerSec(
                        event.x, event.y, tracker.xVelocity, tracker.yVelocity
                    )
                    tracker.recycle()
                    isDraggingOrbit = false
                    startInertialFling(angVelDegPerSec)
                    return true
                }
                tracker?.recycle()
                isDraggingOrbit = false
            }
        }
        return super.onTouchEvent(event)
    }

    private fun applyOrbitDelta(deltaDeg: Float, emitHaptic: Boolean) {
        if (deltaDeg == 0f) return
        orbitOffsetDeg = (orbitOffsetDeg + deltaDeg) % 3600f
        repositionOrbitNodes()
        invalidate()
        onOrbitSpinListener?.invoke(orbitOffsetDeg, deltaDeg)

        if (emitHaptic) {
            val count = orbitChildren().size.coerceAtLeast(1)
            val stepDeg = 360f / count
            val slotBucket = (orbitOffsetDeg / stepDeg).roundToInt()
            if (slotBucket != lastHapticSlot) {
                lastHapticSlot = slotBucket
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    private fun startInertialFling(initialDegPerSec: Float) {
        if (abs(initialDegPerSec) < 25f) return
        flingAnimator?.cancel()
        val totalSpinDeg = (initialDegPerSec * 0.48f).coerceIn(-720f, 720f)
        val durationMs = (abs(totalSpinDeg) * 1.9f).toLong().coerceIn(320L, 1200L)
        var prevFraction = 0f

        flingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(2.3f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val delta = (f - prevFraction) * totalSpinDeg
                prevFraction = f
                applyOrbitDelta(delta, emitHaptic = false)
            }
            start()
        }
    }

    private fun isInOrbitBand(x: Float, y: Float): Boolean {
        val size = min(width, height).toFloat()
        if (size <= 0f) return false
        val r = hypot(x - width / 2f, y - height / 2f)
        return r >= size * 0.25f && r <= size * 0.56f
    }

    private fun angleAt(x: Float, y: Float): Float {
        return Math.toDegrees(atan2((y - height / 2f).toDouble(), (x - width / 2f).toDouble())).toFloat()
    }

    private fun computeAngularVelocityDegPerSec(
        x: Float,
        y: Float,
        vx: Float,
        vy: Float
    ): Float {
        val dx = x - width / 2f
        val dy = y - height / 2f
        val rSq = dx * dx + dy * dy
        if (rSq < 100f) return 0f
        // Cross product (r x v) / r^2 = rad/s
        val omegaRadPerSec = (dx * vy - dy * vx) / rSq
        return (omegaRadPerSec * (180.0 / PI)).toFloat()
    }

    private fun shortestAngleDelta(target: Float, current: Float): Float {
        var d = (target - current) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    fun animateOrbitEntrance() {
        val nodes = orbitChildren()
        if (nodes.isEmpty()) return

        entranceAnimator?.cancel()
        nodes.forEach { child ->
            child.alpha = 0f
            child.scaleX = 0.35f
            child.scaleY = 0.35f
        }

        val baseOffset = orbitOffsetDeg
        val spinInDeg = -54f
        entranceAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 620L
            interpolator = OvershootInterpolator(1.08f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val clampedAlpha = (t * 1.25f).coerceIn(0f, 1f)
                orbitOffsetDeg = baseOffset + spinInDeg * (1f - t)
                repositionOrbitNodes(radiusMultiplier = 0.42f + 0.58f * t)
                invalidate()
                nodes.forEach { child ->
                    val s = (0.35f + 0.65f * t).coerceIn(0.35f, 1.15f)
                    child.alpha = clampedAlpha
                    child.scaleX = s
                    child.scaleY = s
                }
                onOrbitSpinListener?.invoke(orbitOffsetDeg, 1.8f)
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        flingAnimator?.cancel()
        entranceAnimator?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}

/**
 * Custom metallic hexagonal or glowing circular frame for HUD launcher orbit nodes.
 */
class HudNodeFrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isHexagon: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var strokeColor: Int = Color.parseColor("#FF4B3E")
        set(value) {
            field = value
            invalidate()
        }

    var fillColor: Int = Color.parseColor("#E616080B")
        set(value) {
            field = value
            invalidate()
        }

    var innerRingColor: Int = Color.argb(95, 255, 160, 150)
        set(value) {
            field = value
            invalidate()
        }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hexPath = Path()
    private val innerHexPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - dp(2.5f)
        if (r <= 0f) return

        fillPaint.color = fillColor
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = dp(2.0f)
        innerPaint.color = innerRingColor
        innerPaint.strokeWidth = dp(1.0f)

        if (isHexagon) {
            buildHex(hexPath, cx, cy, r)
            buildHex(innerHexPath, cx, cy, r - dp(3.5f))
            canvas.drawPath(hexPath, fillPaint)
            canvas.drawPath(hexPath, strokePaint)
            canvas.drawPath(innerHexPath, innerPaint)
        } else {
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
            canvas.drawCircle(cx, cy, r - dp(3.5f), innerPaint)
        }
    }

    private fun buildHex(path: Path, cx: Float, cy: Float, radius: Float) {
        path.reset()
        for (i in 0 until 6) {
            val angle = Math.toRadians(-90.0 + i * 60.0)
            val px = cx + cos(angle).toFloat() * radius
            val py = cy + sin(angle).toFloat() * radius
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
