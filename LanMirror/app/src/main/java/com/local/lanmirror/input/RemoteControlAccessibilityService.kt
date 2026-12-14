package com.local.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.local.lanmirror.network.Protocol
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Optional AccessibilityService for injecting low-latency reverse touch gestures (0x04)
 * and global navigation actions (0x05) on the Host phone.
 *
 * Uses tap-vs-drag classification on DOWN so quick taps dispatch a single 30ms tap
 * instead of holding a continuous stroke (preventing accidental long-presses / App Info).
 */
class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteControlA11y"
        private const val TAP_DURATION_MS = 30L
        private const val LONG_PRESS_THRESHOLD_MS = 420L
        private const val STROKE_STEP_MS = 16L
        private const val TOUCH_SLOP_PX = 18f

        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    private enum class TouchPhase {
        IDLE,
        PENDING_DOWN,
        CONTINUOUS_DRAG
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var phase = TouchPhase.IDLE
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    // API 26+ continuous stroke state
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var gestureInFlight = false
    private var lastX = 0f
    private var lastY = 0f
    private var pendingX = 0f
    private var pendingY = 0f
    private var hasPendingMove = false
    private var pendingUp = false

    // API 24-25 fallback stroke path state
    private var legacyPath: Path? = null

    private val longPressRunnable = Runnable {
        if (phase == TouchPhase.PENDING_DOWN) {
            beginContinuousDrag(downX, downY, downX, downY)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        resetGestureState()
        Log.i(TAG, "Accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        resetGestureState()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        resetGestureState()
    }

    fun injectTouch(action: Byte, normX: Float, normY: Float) {
        mainHandler.post {
            val (screenW, screenH) = getScreenDimensions()
            if (screenW <= 0 || screenH <= 0) return@post

            val px = (normX.coerceIn(0f, 1f) * screenW).coerceIn(0f, (screenW - 1).toFloat())
            val py = (normY.coerceIn(0f, 1f) * screenH).coerceIn(0f, (screenH - 1).toFloat())

            when (action) {
                Protocol.TOUCH_DOWN -> handleDown(px, py)
                Protocol.TOUCH_MOVE -> handleMove(px, py)
                Protocol.TOUCH_UP -> handleUp(px, py)
            }
        }
    }

    fun performNavAction(action: Byte) {
        mainHandler.post {
            val globalAction = when (action) {
                Protocol.NAV_BACK -> GLOBAL_ACTION_BACK
                Protocol.NAV_HOME -> GLOBAL_ACTION_HOME
                Protocol.NAV_RECENTS -> GLOBAL_ACTION_RECENTS
                else -> return@post
            }
            performGlobalAction(globalAction)
        }
    }

    private fun handleDown(px: Float, py: Float) {
        resetGestureState()
        downX = px
        downY = py
        lastX = px
        lastY = py
        pendingX = px
        pendingY = py
        downTimeMs = SystemClock.uptimeMillis()
        phase = TouchPhase.PENDING_DOWN
        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_THRESHOLD_MS)
    }

    private fun handleMove(px: Float, py: Float) {
        when (phase) {
            TouchPhase.IDLE -> Unit
            TouchPhase.PENDING_DOWN -> {
                val dist = hypot(px - downX, py - downY)
                if (dist >= TOUCH_SLOP_PX) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    beginContinuousDrag(downX, downY, px, py)
                }
            }

            TouchPhase.CONTINUOUS_DRAG -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (activeStroke == null) return
                    pendingX = px
                    pendingY = py
                    hasPendingMove = true
                    if (!gestureInFlight) {
                        continueActiveStroke(willContinue = true)
                    }
                } else {
                    legacyPath?.lineTo(px, py)
                }
            }
        }
    }

    private fun handleUp(px: Float, py: Float) {
        mainHandler.removeCallbacks(longPressRunnable)
        when (phase) {
            TouchPhase.IDLE -> Unit
            TouchPhase.PENDING_DOWN -> {
                val tapX = downX
                val tapY = downY
                resetGestureState()
                dispatchQuickTap(tapX, tapY)
            }

            TouchPhase.CONTINUOUS_DRAG -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (activeStroke == null) {
                        resetGestureState()
                        return
                    }
                    pendingX = px
                    pendingY = py
                    pendingUp = true
                    if (!gestureInFlight) {
                        continueActiveStroke(willContinue = false)
                    }
                } else {
                    val path = legacyPath
                    resetGestureState()
                    if (path != null) {
                        path.lineTo(px, py)
                        val duration = (SystemClock.uptimeMillis() - downTimeMs).coerceIn(40L, 600L)
                        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                        dispatchGesture(
                            GestureDescription.Builder().addStroke(stroke).build(),
                            null,
                            mainHandler
                        )
                    }
                }
            }
        }
    }

    private fun dispatchQuickTap(px: Float, py: Float) {
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, mainHandler)
    }

    private fun beginContinuousDrag(startX: Float, startY: Float, currentX: Float, currentY: Float) {
        phase = TouchPhase.CONTINUOUS_DRAG
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val path = Path().apply {
                moveTo(startX, startY)
                if (abs(currentX - startX) > 0.1f || abs(currentY - startY) > 0.1f) {
                    lineTo(currentX, currentY)
                }
            }
            lastX = currentX
            lastY = currentY
            pendingX = currentX
            pendingY = currentY
            val stroke = GestureDescription.StrokeDescription(path, 0L, STROKE_STEP_MS, true)
            activeStroke = stroke
            dispatchSegment(stroke)
        } else {
            legacyPath = Path().apply {
                moveTo(startX, startY)
                if (abs(currentX - startX) > 0.1f || abs(currentY - startY) > 0.1f) {
                    lineTo(currentX, currentY)
                }
            }
        }
    }

    private fun continueActiveStroke(willContinue: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val current = activeStroke ?: return

        val path = Path().apply {
            moveTo(lastX, lastY)
            if (abs(pendingX - lastX) > 0.1f || abs(pendingY - lastY) > 0.1f) {
                lineTo(pendingX, pendingY)
            }
        }
        lastX = pendingX
        lastY = pendingY
        hasPendingMove = false

        val nextStroke = try {
            current.continueStroke(path, 0L, STROKE_STEP_MS, willContinue)
        } catch (e: Exception) {
            Log.w(TAG, "continueStroke failed", e)
            resetGestureState()
            return
        }

        if (willContinue) {
            activeStroke = nextStroke
            dispatchSegment(nextStroke)
        } else {
            activeStroke = null
            pendingUp = false
            phase = TouchPhase.IDLE
            dispatchSegment(nextStroke)
        }
    }

    private fun dispatchSegment(stroke: GestureDescription.StrokeDescription) {
        gestureInFlight = true
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                gestureInFlight = false
                if (activeStroke == null) return
                when {
                    pendingUp -> continueActiveStroke(willContinue = false)
                    hasPendingMove -> continueActiveStroke(willContinue = true)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                resetGestureState()
            }
        }, mainHandler)

        if (!dispatched) {
            resetGestureState()
        }
    }

    private fun resetGestureState() {
        mainHandler.removeCallbacks(longPressRunnable)
        phase = TouchPhase.IDLE
        activeStroke = null
        gestureInFlight = false
        hasPendingMove = false
        pendingUp = false
        legacyPath = null
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }
}
