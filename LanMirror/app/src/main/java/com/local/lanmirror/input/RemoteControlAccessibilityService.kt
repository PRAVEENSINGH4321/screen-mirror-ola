package com.local.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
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

/**
 * Optional AccessibilityService for injecting reverse touch gestures (0x04) and
 * global navigation actions (0x05) on the Host phone.
 * If disabled, ScreenShareService ignores input packets gracefully.
 */
class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteControlA11y"

        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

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
    private var legacyDownTimeMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event monitoring required; service is solely used for gesture & global action injection.
    }

    override fun onInterrupt() {
        resetGestureState()
    }

    fun injectTouch(action: Byte, normX: Float, normY: Float) {
        mainHandler.post {
            val (screenW, screenH) = getScreenDimensions()
            if (screenW <= 0 || screenH <= 0) return@post

            val px = (normX.coerceIn(0f, 1f) * screenW).coerceIn(0f, (screenW - 1).toFloat())
            val py = (normY.coerceIn(0f, 1f) * screenH).coerceIn(0f, (screenH - 1).toFloat())

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                handleTouchApi26(action, px, py)
            } else {
                handleTouchLegacy(action, px, py)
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

    private fun handleTouchApi26(action: Byte, px: Float, py: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        when (action) {
            Protocol.TOUCH_DOWN -> {
                resetGestureState()
                lastX = px
                lastY = py
                pendingX = px
                pendingY = py

                val path = Path().apply { moveTo(px, py) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 16L, true)
                activeStroke = stroke
                dispatchSegment(stroke)
            }

            Protocol.TOUCH_MOVE -> {
                if (activeStroke == null) return
                pendingX = px
                pendingY = py
                hasPendingMove = true
                if (!gestureInFlight) {
                    continueActiveStroke(willContinue = true)
                }
            }

            Protocol.TOUCH_UP -> {
                if (activeStroke == null) return
                pendingX = px
                pendingY = py
                pendingUp = true
                if (!gestureInFlight) {
                    continueActiveStroke(willContinue = false)
                }
            }
        }
    }

    private fun continueActiveStroke(willContinue: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val current = activeStroke ?: return

        val path = Path().apply {
            moveTo(lastX, lastY)
            lineTo(pendingX, pendingY)
        }
        lastX = pendingX
        lastY = pendingY
        hasPendingMove = false

        val nextStroke = try {
            current.continueStroke(path, 0L, 16L, willContinue)
        } catch (e: Exception) {
            Log.w(TAG, "continueStroke failed", e)
            resetGestureState()
            return
        }

        if (willContinue) {
            activeStroke = nextStroke
        } else {
            activeStroke = null
            pendingUp = false
        }
        dispatchSegment(nextStroke)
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

    private fun handleTouchLegacy(action: Byte, px: Float, py: Float) {
        when (action) {
            Protocol.TOUCH_DOWN -> {
                legacyDownTimeMs = SystemClock.uptimeMillis()
                legacyPath = Path().apply { moveTo(px, py) }
            }

            Protocol.TOUCH_MOVE -> {
                legacyPath?.lineTo(px, py)
            }

            Protocol.TOUCH_UP -> {
                val path = legacyPath ?: return
                legacyPath = null
                path.lineTo(px, py)
                val duration = (SystemClock.uptimeMillis() - legacyDownTimeMs).coerceIn(40L, 600L)
                val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGesture(gesture, null, mainHandler)
            }
        }
    }

    private fun resetGestureState() {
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
