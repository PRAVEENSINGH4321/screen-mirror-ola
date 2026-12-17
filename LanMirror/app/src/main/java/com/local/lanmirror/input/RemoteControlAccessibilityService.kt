package com.local.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.local.lanmirror.network.Protocol
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Optional AccessibilityService for injecting low-latency reverse touch gestures (0x04)
 * and global navigation actions (0x05) on the Host phone.
 *
 * Hardened against Android 14/15 non-display Context WindowManager issues, stale gesture
 * callbacks, and unhandled exceptions so the OS never marks the service malfunctioning.
 */
class RemoteControlAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteControlA11y"
        private const val TAP_DURATION_MS = 30L
        private const val LONG_PRESS_THRESHOLD_MS = 420L
        private const val STROKE_STEP_MS = 16L
        private const val TOUCH_SLOP_PX = 18f
        private const val GESTURE_TIMEOUT_MS = 1_500L

        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        fun isSettingEnabled(context: Context): Boolean {
            return try {
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val cn = ComponentName(context, RemoteControlAccessibilityService::class.java)
                val full = cn.flattenToString()
                val short = cn.flattenToShortString()
                enabledServices.split(':').any { entry ->
                    entry.equals(full, ignoreCase = true) || entry.equals(short, ignoreCase = true)
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    private enum class TouchPhase {
        IDLE,
        PENDING_DOWN,
        CONTINUOUS_DRAG
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var displayManager: DisplayManager? = null

    @Volatile
    private var cachedScreenW = 0

    @Volatile
    private var cachedScreenH = 0

    private var phase = TouchPhase.IDLE
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    // API 26+ continuous stroke state
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var gestureInFlight = false
    private var lastDispatchMs = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var pendingX = 0f
    private var pendingY = 0f
    private var hasPendingMove = false
    private var pendingUp = false

    // API 24-25 fallback stroke path state
    private var legacyPath: Path? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                refreshScreenDimensions()
            }
        }
    }

    private val longPressRunnable = Runnable {
        try {
            if (phase == TouchPhase.PENDING_DOWN) {
                beginContinuousDrag(downX, downY, downX, downY)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Long-press dispatch failed", t)
            resetGestureState()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        refreshScreenDimensions()
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            displayManager = dm
            dm?.registerDisplayListener(displayListener, mainHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed registering display listener", t)
        }
        Log.i(TAG, "Accessibility service connected (${cachedScreenW}x${cachedScreenH})")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupServiceRefs()
        Log.i(TAG, "Accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupServiceRefs()
        super.onDestroy()
    }

    private fun cleanupServiceRefs() {
        if (instance === this) {
            instance = null
        }
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        displayManager = null
        resetGestureState()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        resetGestureState()
    }

    fun injectTouch(action: Byte, normX: Float, normY: Float) {
        mainHandler.post {
            try {
                if (cachedScreenW <= 0 || cachedScreenH <= 0) {
                    refreshScreenDimensions()
                }
                val screenW = cachedScreenW
                val screenH = cachedScreenH
                if (screenW <= 0 || screenH <= 0) return@post

                val px = (normX.coerceIn(0f, 1f) * screenW).coerceIn(0f, (screenW - 1).toFloat())
                val py = (normY.coerceIn(0f, 1f) * screenH).coerceIn(0f, (screenH - 1).toFloat())

                when (action) {
                    Protocol.TOUCH_DOWN -> handleDown(px, py)
                    Protocol.TOUCH_MOVE -> handleMove(px, py)
                    Protocol.TOUCH_UP -> handleUp(px, py)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "injectTouch error", t)
                resetGestureState()
            }
        }
    }

    fun performNavAction(action: Byte) {
        mainHandler.post {
            try {
                if (action == Protocol.NAV_APP_DRAWER) {
                    dispatchAppDrawerSwipe()
                    return@post
                }
                val globalAction = when (action) {
                    Protocol.NAV_BACK -> GLOBAL_ACTION_BACK
                    Protocol.NAV_HOME -> GLOBAL_ACTION_HOME
                    Protocol.NAV_RECENTS -> GLOBAL_ACTION_RECENTS
                    Protocol.NAV_NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                    else -> return@post
                }
                performGlobalAction(globalAction)
            } catch (t: Throwable) {
                Log.w(TAG, "performNavAction error", t)
            }
        }
    }

    private fun dispatchAppDrawerSwipe() {
        if (cachedScreenW <= 0 || cachedScreenH <= 0) {
            refreshScreenDimensions()
        }
        val screenW = cachedScreenW
        val screenH = cachedScreenH
        if (screenW <= 0 || screenH <= 0) return

        resetGestureState()
        val cx = screenW * 0.5f
        val startY = screenH * 0.80f
        val endY = screenH * 0.22f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 220L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, mainHandler)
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
                    if (gestureInFlight && SystemClock.uptimeMillis() - lastDispatchMs > GESTURE_TIMEOUT_MS) {
                        resetGestureState()
                        return
                    }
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
                    if (gestureInFlight && SystemClock.uptimeMillis() - lastDispatchMs > GESTURE_TIMEOUT_MS) {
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
        try {
            val path = Path().apply { moveTo(px, py) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, mainHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchQuickTap failed", t)
        }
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
        } catch (t: Throwable) {
            Log.w(TAG, "continueStroke failed", t)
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
        try {
            gestureInFlight = true
            lastDispatchMs = SystemClock.uptimeMillis()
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
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchSegment failed", t)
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

    private fun refreshScreenDimensions() {
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val displayContext = createDisplayContext(display)
                val wm = displayContext.getSystemService(WindowManager::class.java)
                val bounds = wm?.currentWindowMetrics?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    cachedScreenW = bounds.width()
                    cachedScreenH = bounds.height()
                    return
                }
            }
            if (display != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    cachedScreenW = metrics.widthPixels
                    cachedScreenH = metrics.heightPixels
                    return
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Display metrics query fallback", t)
        }

        val fallback = resources.displayMetrics
        if (fallback.widthPixels > 0 && fallback.heightPixels > 0) {
            cachedScreenW = fallback.widthPixels
            cachedScreenH = fallback.heightPixels
        }
    }
}
