package com.local.lanmirror.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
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
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.local.lanmirror.network.Protocol
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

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
        const val ACTION_RIDE_ALERT = "com.local.lanmirror.action.RIDE_ALERT"
        private const val RIDE_SCAN_INTERVAL_MS = 1_200L
        private const val RIDE_ALERT_COOLDOWN_MS = 4_000L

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
    private var lastRideScanMs = 0L
    private var lastRideAlertSentMs = 0L
    private var ridePopupWasVisible = false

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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName || pkg == "com.android.systemui") return

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastRideScanMs < RIDE_SCAN_INTERVAL_MS) return
        lastRideScanMs = now

        try {
            ensureScreenDimensions()
            val hasAccept = findTopmostAcceptCandidate() != null
            if (hasAccept && !ridePopupWasVisible && now - lastRideAlertSentMs >= RIDE_ALERT_COOLDOWN_MS) {
                lastRideAlertSentMs = now
                sendBroadcast(Intent(ACTION_RIDE_ALERT).setPackage(packageName))
            }
            ridePopupWasVisible = hasAccept
        } catch (_: Throwable) {
        }
    }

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
                when (action) {
                    Protocol.NAV_APP_DRAWER -> {
                        dispatchAppDrawerSwipe()
                        return@post
                    }

                    Protocol.NAV_RIDE_ACCEPT -> {
                        handleRideAccept()
                        return@post
                    }

                    Protocol.NAV_RIDE_REJECT -> {
                        handleRideReject()
                        return@post
                    }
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

    private data class NodeCandidate(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        val windowRoot: AccessibilityNodeInfo
    )

    private fun handleRideAccept() {
        ensureScreenDimensions()
        val topAccept = findTopmostAcceptCandidate()
        if (topAccept == null) {
            Log.i(TAG, "Ride accept: no visible Accept button found")
            return
        }
        Log.i(TAG, "Ride accept: clicking topmost Accept at ${topAccept.bounds}")
        clickNodeOrTap(topAccept.node, topAccept.bounds)
    }

    private fun handleRideReject() {
        ensureScreenDimensions()
        val topAccept = findTopmostAcceptCandidate()

        // Tier 1: Clickable button directly to the left of topmost Accept (Rapido circular "−")
        if (topAccept != null) {
            val sibling = findRejectSiblingLeftOfAccept(topAccept)
            if (sibling != null) {
                Log.i(TAG, "Ride reject (Tier 1 sibling): clicking at ${sibling.bounds}")
                clickNodeOrTap(sibling.node, sibling.bounds)
                return
            }
        }

        // Tier 2: Text / contentDescription match (same row when Accept exists; strong words only otherwise)
        val textReject = findRejectTextCandidate(topAccept)
        if (textReject != null) {
            Log.i(TAG, "Ride reject (Tier 2 text): clicking at ${textReject.bounds}")
            clickNodeOrTap(textReject.node, textReject.bounds)
            return
        }

        // Tier 3: Geometric tap fallback directly left of topmost Accept circle
        if (topAccept != null && cachedScreenW > 0 && cachedScreenH > 0) {
            val ab = topAccept.bounds
            val minX = cachedScreenW * 0.18f
            val maxX = (ab.left - 10f).coerceAtLeast(1f)
            val tapX = (ab.left - ab.height() * 0.75f).coerceIn(
                minX.coerceAtMost(maxX),
                maxX
            )
            val tapY = ab.centerY().toFloat().coerceIn(0f, (cachedScreenH - 1).toFloat())
            Log.i(TAG, "Ride reject (Tier 3 geometric tap): ($tapX, $tapY)")
            resetGestureState()
            dispatchQuickTap(tapX, tapY)
            return
        }

        Log.i(TAG, "Ride reject: no visible order cancel/skip button found")
    }

    private fun collectTargetWindowRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        val seenPkg = HashSet<String>()
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                // Sort highest layer first so floating overlays/popups are scanned too
                for (win in winList.sortedByDescending { it.layer }) {
                    val type = win.type
                    if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                    ) {
                        continue
                    }
                    val root = try {
                        win.root
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val pkg = root.packageName?.toString().orEmpty()
                    if (pkg == packageName || pkg == "com.android.systemui") continue
                    roots.add(root)
                    if (pkg.isNotEmpty()) seenPkg.add(pkg)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "windows query failed, falling back to rootInActiveWindow", t)
        }

        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString().orEmpty()
            if (pkg != packageName && pkg != "com.android.systemui" &&
                (roots.isEmpty() || !seenPkg.contains(pkg))
            ) {
                roots.add(activeRoot)
            }
        }
        return roots
    }

    private fun findTopmostAcceptCandidate(): NodeCandidate? {
        val roots = collectTargetWindowRoots()
        val candidates = ArrayList<NodeCandidate>()
        val maxBtnH = (cachedScreenH * 0.16f).toInt().coerceAtLeast(180)

        for (root in roots) {
            val matches = try {
                root.findAccessibilityNodeInfosByText("Accept")
            } catch (_: Throwable) {
                null
            } ?: continue

            for (raw in matches) {
                if (!raw.isVisibleToUser) continue
                val text = raw.text?.toString()?.trim().orEmpty()
                val desc = raw.contentDescription?.toString()?.trim().orEmpty()
                if (!isAcceptLabel(text) && !isAcceptLabel(desc)) continue

                val target = resolveClickableTarget(raw, maxLevels = 4)
                val rect = Rect()
                target.getBoundsInScreen(rect)
                if (!isValidButtonBounds(rect, maxBtnH)) {
                    raw.getBoundsInScreen(rect)
                    if (!isValidButtonBounds(rect, maxBtnH)) continue
                    addDedupCandidate(candidates, NodeCandidate(raw, rect, root))
                } else {
                    addDedupCandidate(candidates, NodeCandidate(target, rect, root))
                }
            }
        }

        // Also check contentDescription-only "Accept" buttons via bounded BFS if text lookup missed
        if (candidates.isEmpty()) {
            for (root in roots) {
                traverseNodes(root, maxNodes = 450) { node ->
                    if (!node.isVisibleToUser) return@traverseNodes
                    val text = node.text?.toString()?.trim().orEmpty()
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    if (!isAcceptLabel(text) && !isAcceptLabel(desc)) return@traverseNodes

                    val target = resolveClickableTarget(node, maxLevels = 4)
                    val rect = Rect()
                    target.getBoundsInScreen(rect)
                    if (isValidButtonBounds(rect, maxBtnH)) {
                        addDedupCandidate(candidates, NodeCandidate(target, rect, root))
                    }
                }
            }
        }

        // Smallest top coordinate = first order appearing on screen
        return candidates.minByOrNull { it.bounds.top }
    }

    private fun findRejectSiblingLeftOfAccept(accept: NodeCandidate): NodeCandidate? {
        val ab = accept.bounds
        val rowTolerance = max(ab.height(), 80)
        val minSize = 20
        val maxSize = (ab.height() * 2.5f).toInt().coerceAtLeast(180)
        val maxGapPx = (ab.height() * 1.4f).toInt().coerceAtLeast(100)

        var bestNode: AccessibilityNodeInfo? = null
        var bestRect: Rect? = null
        var bestHorizontalGap = Int.MAX_VALUE

        traverseNodes(accept.windowRoot, maxNodes = 450) { node ->
            if (!node.isVisibleToUser) return@traverseNodes
            if (!isNodeClickable(node)) return@traverseNodes

            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() !in minSize..maxSize || rect.height() !in minSize..maxSize) {
                return@traverseNodes
            }
            if (rect.centerX() >= ab.left) return@traverseNodes
            if (rect.right > ab.left + (ab.height() * 0.4f).toInt()) return@traverseNodes
            if (abs(rect.centerY() - ab.centerY()) > rowTolerance) return@traverseNodes

            val gap = (ab.left - rect.right).coerceAtLeast(0)
            if (gap > maxGapPx) return@traverseNodes

            if (gap < bestHorizontalGap) {
                bestHorizontalGap = gap
                bestNode = node
                bestRect = rect
            }
        }

        val chosen = bestNode ?: return null
        val chosenRect = bestRect ?: return null
        return NodeCandidate(chosen, chosenRect, accept.windowRoot)
    }

    private fun findRejectTextCandidate(topAccept: NodeCandidate?): NodeCandidate? {
        val roots = if (topAccept != null) listOf(topAccept.windowRoot) else collectTargetWindowRoots()
        val candidates = ArrayList<NodeCandidate>()
        val maxBtnH = (cachedScreenH * 0.16f).toInt().coerceAtLeast(180)
        val ab = topAccept?.bounds
        val rowTolerance = if (ab != null) max(ab.height(), 80) else 0
        val requireStrongWord = topAccept == null

        for (root in roots) {
            traverseNodes(root, maxNodes = 450) { node ->
                if (!node.isVisibleToUser) return@traverseNodes
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (!isRejectLabel(text, requireStrongWord) &&
                    !isRejectLabel(desc, requireStrongWord)
                ) {
                    return@traverseNodes
                }

                val target = resolveClickableTarget(node, maxLevels = 4)
                val rect = Rect()
                target.getBoundsInScreen(rect)
                if (!isValidButtonBounds(rect, maxBtnH)) return@traverseNodes

                if (ab != null) {
                    if (abs(rect.centerY() - ab.centerY()) > rowTolerance) return@traverseNodes
                    if (rect.centerX() >= ab.left) return@traverseNodes
                }
                addDedupCandidate(candidates, NodeCandidate(target, rect, root))
            }
        }

        return if (ab != null) {
            candidates.minByOrNull { abs(ab.left - it.bounds.right) }
        } else {
            candidates.minByOrNull { it.bounds.top }
        }
    }

    private fun isAcceptLabel(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (raw.equals("accept", ignoreCase = true)) return true
        return raw.startsWith("accept", ignoreCase = true) &&
            !raw.startsWith("accepted", ignoreCase = true) &&
            raw.length <= 16
    }

    private fun isRejectLabel(raw: String, requireStrongWord: Boolean): Boolean {
        if (raw.isEmpty()) return false
        val lower = raw.lowercase()
        val strongWords = listOf("reject", "decline", "skip")
        if (strongWords.any { w -> lower == w || (lower.startsWith(w) && lower.length <= 14) }) {
            return true
        }
        if (requireStrongWord) return false

        val symbols = setOf("-", "−", "–", "×", "✕", "x")
        if (lower in symbols) return true
        val softWords = listOf("cancel", "ignore", "dismiss")
        return softWords.any { w -> lower == w || (lower.startsWith(w) && lower.length <= 14) }
    }

    private fun isNodeClickable(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        return try {
            node.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveClickableTarget(
        start: AccessibilityNodeInfo,
        maxLevels: Int
    ): AccessibilityNodeInfo {
        if (isNodeClickable(start)) return start
        var current: AccessibilityNodeInfo? = start
        val maxW = (cachedScreenW * 0.85f).toInt().coerceAtLeast(600)
        val maxH = (cachedScreenH * 0.20f).toInt().coerceAtLeast(240)
        for (i in 0 until maxLevels) {
            val parent = try {
                current?.parent
            } catch (_: Throwable) {
                null
            } ?: break
            val rect = Rect()
            parent.getBoundsInScreen(rect)
            if (rect.width() > maxW && rect.height() > maxH) break
            if (isNodeClickable(parent)) return parent
            current = parent
        }
        return start
    }

    private fun isValidButtonBounds(rect: Rect, maxBtnH: Int): Boolean {
        if (rect.width() <= 16 || rect.height() <= 16) return false
        if (rect.height() > maxBtnH) return false
        if (cachedScreenH > 0 && (rect.bottom <= 0 || rect.top >= cachedScreenH)) return false
        if (cachedScreenW > 0 && (rect.right <= 0 || rect.left >= cachedScreenW)) return false
        return true
    }

    private fun addDedupCandidate(
        list: MutableList<NodeCandidate>,
        candidate: NodeCandidate
    ) {
        val dup = list.any {
            abs(it.bounds.centerY() - candidate.bounds.centerY()) <= 24 &&
                abs(it.bounds.centerX() - candidate.bounds.centerX()) <= 24
        }
        if (!dup) list.add(candidate)
    }

    private fun traverseNodes(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        visitor: (AccessibilityNodeInfo) -> Unit
    ) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            visitor(node)
            val count = try {
                node.childCount
            } catch (_: Throwable) {
                0
            }
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                queue.add(child)
            }
        }
    }

    private fun clickNodeOrTap(node: AccessibilityNodeInfo, bounds: Rect) {
        val clicked = try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (t: Throwable) {
            Log.w(TAG, "ACTION_CLICK failed, falling back to tap", t)
            false
        }
        if (!clicked) {
            val tx = bounds.centerX().toFloat().coerceIn(0f, max(0, cachedScreenW - 1).toFloat())
            val ty = bounds.centerY().toFloat().coerceIn(0f, max(0, cachedScreenH - 1).toFloat())
            resetGestureState()
            dispatchQuickTap(tx, ty)
        }
    }

    private fun ensureScreenDimensions() {
        if (cachedScreenW <= 0 || cachedScreenH <= 0) {
            refreshScreenDimensions()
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
