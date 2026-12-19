package com.local.lanmirror.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Lightweight, non-interactive overlay view that draws instant touch dots,
 * ripple rings, and fading drag trails on the Viewer dashboard during mirroring.
 */
class TouchIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val FADE_DURATION_MS = 280L
        private const val MAX_TRAIL_POINTS = 14
        private const val MAX_ACTIVE_POINTERS = 5
        private const val COLOR_REMOTE_TOUCH = 0xFF10B981.toInt() // Emerald
        private const val COLOR_PAN_MODE = 0xFF3B82F6.toInt()     // Blue
    }

    private data class TrailPoint(val x: Float, val y: Float)

    private data class ActivePointer(
        var x: Float,
        var y: Float,
        val downTimeMs: Long,
        val trail: ArrayDeque<TrailPoint> = ArrayDeque(MAX_TRAIL_POINTS)
    )

    private data class FadingTouch(
        val x: Float,
        val y: Float,
        val endTimeMs: Long,
        val color: Int
    )

    private val density = resources.displayMetrics.density
    private val activeDotRadius = 11f * density
    private val activeRingRadius = 21f * density
    private val ringStrokeWidth = 2.5f * density
    private val trailStrokeWidth = 5f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringStrokeWidth
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = trailStrokeWidth
    }
    private val whiteBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        color = Color.WHITE
    }
    private val trailPath = Path()

    private val activePointers = HashMap<Int, ActivePointer>(MAX_ACTIVE_POINTERS)
    private val fadingTouches = ArrayList<FadingTouch>(6)

    var indicatorEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                clearTouches()
            }
        }

    var isPanMode: Boolean = false

    fun onMirrorTouchEvent(event: MotionEvent) {
        if (!indicatorEnabled) return
        val now = SystemClock.uptimeMillis()
        val color = if (isPanMode) COLOR_PAN_MODE else COLOR_REMOTE_TOUCH

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                if (activePointers.size < MAX_ACTIVE_POINTERS) {
                    val p = ActivePointer(x, y, now)
                    p.trail.addLast(TrailPoint(x, y))
                    activePointers[id] = p
                }
                postInvalidateOnAnimation()
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val p = activePointers[id] ?: continue
                    val x = event.getX(i)
                    val y = event.getY(i)
                    p.x = x
                    p.y = y
                    if (p.trail.size >= MAX_TRAIL_POINTS) {
                        p.trail.removeFirst()
                    }
                    p.trail.addLast(TrailPoint(x, y))
                }
                postInvalidateOnAnimation()
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val p = activePointers.remove(id)
                val x = p?.x ?: event.getX(idx)
                val y = p?.y ?: event.getY(idx)
                fadingTouches.add(FadingTouch(x, y, now, color))
                postInvalidateOnAnimation()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                for (p in activePointers.values) {
                    fadingTouches.add(FadingTouch(p.x, p.y, now, color))
                }
                activePointers.clear()
                postInvalidateOnAnimation()
            }
        }
    }

    fun clearTouches() {
        activePointers.clear()
        fadingTouches.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!indicatorEnabled) return
        if (activePointers.isEmpty() && fadingTouches.isEmpty()) return

        val now = SystemClock.uptimeMillis()
        val activeColor = if (isPanMode) COLOR_PAN_MODE else COLOR_REMOTE_TOUCH
        var needsNextFrame = false

        // Draw active pointers and drag trails
        for (p in activePointers.values) {
            if (p.trail.size >= 2) {
                trailPath.reset()
                var first = true
                for (pt in p.trail) {
                    if (first) {
                        trailPath.moveTo(pt.x, pt.y)
                        first = false
                    } else {
                        trailPath.lineTo(pt.x, pt.y)
                    }
                }
                trailPaint.color = activeColor
                trailPaint.alpha = 115
                canvas.drawPath(trailPath, trailPaint)
            }

            // Outer ripple ring that settles shortly after touch down
            val downElapsed = (now - p.downTimeMs).coerceIn(0L, 180L)
            val rippleProgress = downElapsed / 180f
            val ringRadius = activeDotRadius + (activeRingRadius - activeDotRadius) * rippleProgress
            strokePaint.color = activeColor
            strokePaint.alpha = (220 - (60 * rippleProgress)).toInt()
            canvas.drawCircle(p.x, p.y, ringRadius, strokePaint)

            // Crisp filled touch dot with white border for contrast on any screen
            fillPaint.color = activeColor
            fillPaint.alpha = 185
            canvas.drawCircle(p.x, p.y, activeDotRadius, fillPaint)
            whiteBorderPaint.alpha = 230
            canvas.drawCircle(p.x, p.y, activeDotRadius, whiteBorderPaint)

            if (downElapsed < 180L) {
                needsNextFrame = true
            }
        }

        // Draw fading ripples after finger lifts
        val it = fadingTouches.iterator()
        while (it.hasNext()) {
            val touch = it.next()
            val elapsed = now - touch.endTimeMs
            if (elapsed >= FADE_DURATION_MS) {
                it.remove()
                continue
            }
            val progress = elapsed.toFloat() / FADE_DURATION_MS.toFloat()
            val alpha = max(0, ((1f - progress) * 210f).toInt())
            val radius = activeDotRadius + (activeRingRadius * 1.45f - activeDotRadius) * progress

            strokePaint.color = touch.color
            strokePaint.alpha = alpha
            canvas.drawCircle(touch.x, touch.y, radius, strokePaint)

            fillPaint.color = touch.color
            fillPaint.alpha = (alpha * 0.45f).toInt()
            canvas.drawCircle(touch.x, touch.y, activeDotRadius * (1f - progress * 0.4f), fillPaint)
            needsNextFrame = true
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }
}
