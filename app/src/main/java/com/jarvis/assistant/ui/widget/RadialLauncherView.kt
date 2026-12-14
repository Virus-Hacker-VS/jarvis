package com.jarvis.assistant.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Arranges child launcher nodes evenly around a circular orbit while keeping any
 * child tagged "center_core" centered inside the ring.
 */
class RadialLauncherView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private var orbitRadiusFraction = 0.405f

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
        val size = min(w, h).toFloat()
        val orbitRadius = size * orbitRadiusFraction

        val orbitChildren = mutableListOf<View>()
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
                orbitChildren.add(child)
            }
        }

        val count = orbitChildren.size
        if (count == 0) return
        val startAngleDeg = -90.0
        val stepDeg = 360.0 / count

        orbitChildren.forEachIndexed { index, child ->
            val angle = Math.toRadians(startAngleDeg + index * stepDeg)
            val x = cx + cos(angle).toFloat() * orbitRadius
            val y = cy + sin(angle).toFloat() * orbitRadius
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val left = (x - cw / 2f).toInt()
            val top = (y - ch / 2f).toInt()
            child.layout(left, top, left + cw, top + ch)
        }
    }

    fun animateOrbitEntrance() {
        var idx = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != View.VISIBLE || child.tag == "center_core") continue
            child.scaleX = 0.55f
            child.scaleY = 0.55f
            child.alpha = 0f
            child.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setStartDelay((idx * 24L).coerceAtMost(240L))
                .setDuration(260L)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
            idx++
        }
    }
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
