package com.local.lanmirror.viewer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.local.lanmirror.R
import com.local.lanmirror.databinding.ActivityViewerBinding
import com.local.lanmirror.network.DiscoveredHost
import com.local.lanmirror.network.LanDiscovery
import com.local.lanmirror.network.Protocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

class ViewerActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "lanmirror_prefs"
        private const val KEY_LAST_PIN = "viewer_last_pin"
        private const val KEY_AUTO_CONNECT = "viewer_auto_connect"
        private const val KEY_VOLUME_RIDE_CONTROL = "viewer_volume_ride_control"
        private const val KEY_SHOW_TOUCHES = "viewer_show_touches"
        private const val KEY_PLAY_AUDIO = "viewer_play_audio"
        private const val KEY_RIDE_ALERT_CHIME = "viewer_ride_alert_chime"
        private const val KEY_SAVED_HOST_IPS = "viewer_saved_host_ips"
        private const val MAX_SAVED_HOSTS = 5
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val RIDE_KEY_DEBOUNCE_MS = 450L
        private const val KEY_EVENT_RECEIVER_SUPPRESS_MS = 600L
        private const val SELF_VOLUME_ADJUST_SUPPRESS_MS = 500L
        private const val RIDE_FEEDBACK_HIDE_MS = 1_300L
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 4.0f
        private const val SOCKET_READ_TIMEOUT_MS = 12_000
        private const val MAX_RECONNECT_ATTEMPTS = 20
        private const val RECONNECT_DELAY_MS = 1_500L
        private const val TOOLBAR_AUTO_HIDE_MS = 4_000L
    }

    private lateinit var binding: ActivityViewerBinding
    private lateinit var lanDiscovery: LanDiscovery

    private val decoder = H264Decoder()
    private val decoderConfigLock = Any()

    @Volatile
    private var currentSurface: Surface? = null

    @Volatile
    private var pendingConfig: Protocol.VideoConfig? = null

    private var hotspotGatewayIp: String? = null
    private val isConnected = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val userRequestedDisconnect = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var packetWriter: Protocol.PacketWriter? = null

    @Volatile
    private var pendingDisconnectReason: String? = null

    private var wifiLock: WifiManager.WifiLock? = null
    private var networkThread: Thread? = null
    private var sendExecutor: ExecutorService? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoConnectEnabled = false
    private var autoConnectAttemptedThisLaunch = false
    private var volumeRideControlEnabled = true
    private var showTouchesEnabled = true
    private var playAudioEnabled = true
    private var rideAlertChimeEnabled = true
    private val audioLock = Any()
    private var audioTrack: AudioTrack? = null
    private var toneGenerator: ToneGenerator? = null
    private var volumeReceiverRegistered = false
    private var lastRideKeyMs = 0L
    private var lastKeyEventHandledMs = 0L
    private var lastSelfVolumeAdjustMs = 0L
    private val autoCollapseRunnable = Runnable {
        if (!isDestroyed && !isFinishing) {
            binding.toolbarActionsScroll.visibility = View.GONE
        }
    }
    private val hideRideFeedbackRunnable = Runnable {
        if (!isDestroyed && !isFinishing) {
            binding.tvRideActionFeedback.visibility = View.GONE
        }
    }
    private val volumeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            if (!volumeRideControlEnabled || !isConnected.get()) return
            val now = SystemClock.uptimeMillis()
            if (now - lastKeyEventHandledMs <= KEY_EVENT_RECEIVER_SUPPRESS_MS) return
            if (now - lastSelfVolumeAdjustMs <= SELF_VOLUME_ADJUST_SUPPRESS_MS) return

            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (streamType != AudioManager.STREAM_MUSIC &&
                streamType != AudioManager.STREAM_RING &&
                streamType != AudioManager.STREAM_SYSTEM
            ) {
                return
            }
            val prevVal = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
            val newVal = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            if (prevVal < 0 || newVal < 0 || newVal == prevVal) return
            triggerRideVolumeAction(accept = newVal > prevVal)
            nudgeVolumeAwayFromEdge(streamType, newVal)
        }
    }

    // Zoom & pan state
    private var zoomScale = MIN_ZOOM
    private var panX = 0f
    private var panY = 0f
    private var panModeEnabled = false

    // Touch tracking state
    private lateinit var scaleDetector: ScaleGestureDetector
    private var activeRemoteTouch = false
    private var suppressSingleTouchUntilUp = false
    private var prevMultiMidX = 0f
    private var prevMultiMidY = 0f
    private var prevPointerCount = 0
    private var panDragLastX = 0f
    private var panDragLastY = 0f
    private var lastMoveSendMs = 0L
    private var lastMoveX = -1f
    private var lastMoveY = -1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        lanDiscovery = LanDiscovery(this)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_LAST_PIN, null)?.let { savedPin ->
            if (savedPin.length == 4) {
                binding.etPin.setText(savedPin)
            }
        }
        autoConnectEnabled = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        volumeRideControlEnabled = prefs.getBoolean(KEY_VOLUME_RIDE_CONTROL, true)
        showTouchesEnabled = prefs.getBoolean(KEY_SHOW_TOUCHES, true)
        playAudioEnabled = prefs.getBoolean(KEY_PLAY_AUDIO, true)
        rideAlertChimeEnabled = prefs.getBoolean(KEY_RIDE_ALERT_CHIME, true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isConnected.get() || isConnecting.get()) {
                    disconnect("Disconnected")
                } else {
                    finish()
                }
            }
        })

        setupPreConnectUi()
        setupStreamSurfaceAndToolbar()
    }

    override fun onResume() {
        super.onResume()
        refreshHotspotGateway()
        renderSavedHostChips()
        if (isConnected.get() || binding.streamContainer.visibility == View.VISIBLE) {
            nudgeVolumeAwayFromEdge(AudioManager.STREAM_MUSIC)
            registerVolumeReceiver()
        }
        if (!isConnected.get() && !isConnecting.get()) {
            val gw = hotspotGatewayIp
            val pin = binding.etPin.text?.toString()?.trim().orEmpty()
            if (autoConnectEnabled && !autoConnectAttemptedThisLaunch &&
                !gw.isNullOrBlank() && pin.length == 4
            ) {
                autoConnectAttemptedThisLaunch = true
                binding.etHostIp.setText(gw)
                attemptConnect(gw, Protocol.DEFAULT_PORT)
                return
            }
            startHostDiscovery()
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterVolumeReceiver()
        lanDiscovery.stopDiscovery()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.removeCallbacks(hideRideFeedbackRunnable)
        unregisterVolumeReceiver()
        disconnect(null)
        lanDiscovery.stopDiscovery()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (volumeRideControlEnabled && isConnected.get()) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                lastKeyEventHandledMs = SystemClock.uptimeMillis()
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    triggerRideVolumeAction(accept = code == KeyEvent.KEYCODE_VOLUME_UP)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun triggerRideVolumeAction(accept: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (now - lastRideKeyMs < RIDE_KEY_DEBOUNCE_MS) return
        lastRideKeyMs = now

        val action = if (accept) Protocol.NAV_RIDE_ACCEPT else Protocol.NAV_RIDE_REJECT
        sendGlobalAction(action)

        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            mainHandler.removeCallbacks(hideRideFeedbackRunnable)
            binding.tvRideActionFeedback.text = getString(
                if (accept) R.string.viewer_ride_accept_sent else R.string.viewer_ride_reject_sent
            )
            binding.tvRideActionFeedback.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (accept) R.color.accent_host else R.color.accent_warning
                )
            )
            binding.tvRideActionFeedback.visibility = View.VISIBLE
            mainHandler.postDelayed(hideRideFeedbackRunnable, RIDE_FEEDBACK_HIDE_MS)
        }
    }

    private fun registerVolumeReceiver() {
        if (volumeReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                volumeChangeReceiver,
                IntentFilter(ACTION_VOLUME_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
            volumeReceiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterVolumeReceiver() {
        if (!volumeReceiverRegistered) return
        volumeReceiverRegistered = false
        try {
            unregisterReceiver(volumeChangeReceiver)
        } catch (_: Throwable) {
        }
    }

    private fun nudgeVolumeAwayFromEdge(streamType: Int, currentVal: Int? = null) {
        if (!volumeRideControlEnabled) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            val maxVol = am.getStreamMaxVolume(streamType)
            if (maxVol < 2) return
            val cur = currentVal ?: am.getStreamVolume(streamType)
            val target = when {
                cur >= maxVol -> maxVol - 1
                cur <= 0 && streamType == AudioManager.STREAM_MUSIC -> 1
                else -> return
            }
            lastSelfVolumeAdjustMs = SystemClock.uptimeMillis()
            am.setStreamVolume(streamType, target, 0)
        } catch (_: Throwable) {
        }
    }

    private fun setupPreConnectUi() {
        binding.btnBack.setOnClickListener { finish() }

        binding.cbAutoConnect.isChecked = autoConnectEnabled
        binding.cbAutoConnect.setOnCheckedChangeListener { _, isChecked ->
            autoConnectEnabled = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_CONNECT, autoConnectEnabled)
                .apply()
        }

        binding.cbVolumeRideControl.isChecked = volumeRideControlEnabled
        binding.cbVolumeRideControl.setOnCheckedChangeListener { _, isChecked ->
            volumeRideControlEnabled = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_VOLUME_RIDE_CONTROL, volumeRideControlEnabled)
                .apply()
        }

        binding.cbShowTouches.isChecked = showTouchesEnabled
        binding.touchIndicatorView.indicatorEnabled = showTouchesEnabled
        binding.cbShowTouches.setOnCheckedChangeListener { _, isChecked ->
            showTouchesEnabled = isChecked
            binding.touchIndicatorView.indicatorEnabled = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SHOW_TOUCHES, showTouchesEnabled)
                .apply()
        }

        binding.cbPlayAudio.isChecked = playAudioEnabled
        binding.cbPlayAudio.setOnCheckedChangeListener { _, isChecked ->
            playAudioEnabled = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_PLAY_AUDIO, playAudioEnabled)
                .apply()
        }

        binding.cbRideAlertChime.isChecked = rideAlertChimeEnabled
        binding.cbRideAlertChime.setOnCheckedChangeListener { _, isChecked ->
            rideAlertChimeEnabled = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RIDE_ALERT_CHIME, rideAlertChimeEnabled)
                .apply()
        }

        binding.btnRefreshNetwork.setOnClickListener {
            refreshHotspotGateway()
            startHostDiscovery()
        }

        binding.btnHotspotConnect.setOnClickListener {
            val gw = hotspotGatewayIp
            if (gw.isNullOrBlank()) {
                showStatus(getString(R.string.viewer_hotspot_unavailable))
                return@setOnClickListener
            }
            binding.etHostIp.setText(gw)
            attemptConnect(gw, Protocol.DEFAULT_PORT)
        }

        binding.btnConnect.setOnClickListener {
            val ip = binding.etHostIp.text?.toString()?.trim().orEmpty()
            attemptConnect(ip, Protocol.DEFAULT_PORT)
        }

        binding.btnClearHistory.setOnClickListener {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_SAVED_HOST_IPS)
                .apply()
            renderSavedHostChips()
        }

        renderSavedHostChips()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStreamSurfaceAndToolbar() {
        binding.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                val surface = Surface(surfaceTexture)
                val cfg: Protocol.VideoConfig?
                synchronized(decoderConfigLock) {
                    currentSurface?.release()
                    currentSurface = surface
                    cfg = pendingConfig
                }
                if (cfg != null) {
                    decoder.configure(cfg.width, cfg.height, cfg.csd, surface)
                }
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                applyZoomAndPan()
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                decoder.stop()
                synchronized(decoderConfigLock) {
                    currentSurface?.release()
                    currentSurface = null
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }

        binding.streamContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyZoomAndPan()
        }

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prevScale = zoomScale
                    val nextScale = (zoomScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    if (nextScale != prevScale) {
                        val cw = binding.streamContainer.width.toFloat()
                        val ch = binding.streamContainer.height.toFloat()
                        if (cw > 0f && ch > 0f) {
                            val focusRelX = detector.focusX - cw / 2f
                            val focusRelY = detector.focusY - ch / 2f
                            val factor = nextScale / prevScale
                            panX = focusRelX - (focusRelX - panX) * factor
                            panY = focusRelY - (focusRelY - panY) * factor
                        }
                        zoomScale = nextScale
                        applyZoomAndPan()
                    }
                    return true
                }
            }
        )

        binding.touchOverlay.setOnTouchListener { _, event ->
            if (!isConnected.get()) return@setOnTouchListener false

            binding.touchIndicatorView.isPanMode = panModeEnabled || event.pointerCount >= 2
            binding.touchIndicatorView.onMirrorTouchEvent(event)

            scaleDetector.onTouchEvent(event)

            val pointerCount = event.pointerCount
            val action = event.actionMasked

            if (pointerCount >= 2) {
                if (activeRemoteTouch) {
                    val (nx, ny) = mapScreenToNormalized(event.x, event.y)
                    sendTouchEvent(Protocol.TOUCH_UP, nx, ny)
                    activeRemoteTouch = false
                }
                suppressSingleTouchUntilUp = true

                val (midX, midY) = computeMidpoint(event)
                if (prevPointerCount < 2 || action == MotionEvent.ACTION_POINTER_DOWN) {
                    prevMultiMidX = midX
                    prevMultiMidY = midY
                } else if (action == MotionEvent.ACTION_MOVE && !scaleDetector.isInProgress) {
                    panX += midX - prevMultiMidX
                    panY += midY - prevMultiMidY
                    prevMultiMidX = midX
                    prevMultiMidY = midY
                    applyZoomAndPan()
                } else {
                    prevMultiMidX = midX
                    prevMultiMidY = midY
                }
                prevPointerCount = pointerCount
                return@setOnTouchListener true
            }

            if (action == MotionEvent.ACTION_POINTER_UP) {
                prevPointerCount = pointerCount - 1
                suppressSingleTouchUntilUp = true
                return@setOnTouchListener true
            }
            prevPointerCount = pointerCount

            if (suppressSingleTouchUntilUp) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    suppressSingleTouchUntilUp = false
                }
                return@setOnTouchListener true
            }

            if (panModeEnabled) {
                when (action) {
                    MotionEvent.ACTION_DOWN -> {
                        panDragLastX = event.x
                        panDragLastY = event.y
                    }

                    MotionEvent.ACTION_MOVE -> {
                        panX += event.x - panDragLastX
                        panY += event.y - panDragLastY
                        panDragLastX = event.x
                        panDragLastY = event.y
                        applyZoomAndPan()
                    }
                }
                return@setOnTouchListener true
            }

            val (normX, normY) = mapScreenToNormalized(event.x, event.y)
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    activeRemoteTouch = true
                    lastMoveX = normX
                    lastMoveY = normY
                    lastMoveSendMs = SystemClock.uptimeMillis()
                    sendTouchEvent(Protocol.TOUCH_DOWN, normX, normY)
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!activeRemoteTouch) return@setOnTouchListener true
                    val now = SystemClock.uptimeMillis()
                    val dist = abs(normX - lastMoveX) + abs(normY - lastMoveY)
                    if (now - lastMoveSendMs >= 16L || dist >= 0.01f) {
                        lastMoveX = normX
                        lastMoveY = normY
                        lastMoveSendMs = now
                        sendTouchEvent(Protocol.TOUCH_MOVE, normX, normY)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (activeRemoteTouch) {
                        activeRemoteTouch = false
                        sendTouchEvent(Protocol.TOUCH_UP, normX, normY)
                    }
                }
            }
            true
        }

        binding.btnToolbarToggle.setOnClickListener {
            val scroll = binding.toolbarActionsScroll
            if (scroll.visibility == View.VISIBLE) {
                mainHandler.removeCallbacks(autoCollapseRunnable)
                scroll.visibility = View.GONE
            } else {
                scroll.visibility = View.VISIBLE
                scheduleToolbarAutoCollapse()
            }
        }

        binding.btnZoomIn.setOnClickListener {
            zoomScale = (zoomScale + 0.5f).coerceIn(MIN_ZOOM, MAX_ZOOM)
            applyZoomAndPan()
            scheduleToolbarAutoCollapse()
        }
        binding.btnZoomOut.setOnClickListener {
            zoomScale = (zoomScale - 0.5f).coerceIn(MIN_ZOOM, MAX_ZOOM)
            applyZoomAndPan()
            scheduleToolbarAutoCollapse()
        }
        binding.btnZoomReset.setOnClickListener {
            resetZoomAndPan()
            scheduleToolbarAutoCollapse()
        }
        binding.btnFillWidth.setOnClickListener {
            toggleFillWidth()
            scheduleToolbarAutoCollapse()
        }
        binding.btnPanMode.setOnClickListener {
            panModeEnabled = !panModeEnabled
            updateToolbarModeButtons()
            scheduleToolbarAutoCollapse()
        }

        binding.btnNavNotif.setOnClickListener {
            sendGlobalAction(Protocol.NAV_NOTIFICATIONS)
            scheduleToolbarAutoCollapse()
        }
        binding.btnNavApps.setOnClickListener {
            sendGlobalAction(Protocol.NAV_APP_DRAWER)
            scheduleToolbarAutoCollapse()
        }
        binding.btnNavBack.setOnClickListener {
            sendGlobalAction(Protocol.NAV_BACK)
            scheduleToolbarAutoCollapse()
        }
        binding.btnNavHome.setOnClickListener {
            sendGlobalAction(Protocol.NAV_HOME)
            scheduleToolbarAutoCollapse()
        }
        binding.btnNavRecents.setOnClickListener {
            sendGlobalAction(Protocol.NAV_RECENTS)
            scheduleToolbarAutoCollapse()
        }
        binding.btnDisconnect.setOnClickListener { disconnect("Disconnected by user") }

        updateToolbarModeButtons()
    }

    private fun scheduleToolbarAutoCollapse() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (binding.toolbarActionsScroll.visibility == View.VISIBLE) {
            mainHandler.postDelayed(autoCollapseRunnable, TOOLBAR_AUTO_HIDE_MS)
        }
    }

    private fun computeMidpoint(event: MotionEvent): Pair<Float, Float> {
        var sumX = 0f
        var sumY = 0f
        val count = event.pointerCount
        for (i in 0 until count) {
            sumX += event.getX(i)
            sumY += event.getY(i)
        }
        return (sumX / count) to (sumY / count)
    }

    private fun applyZoomAndPan() {
        val tv = binding.textureView
        val container = binding.streamContainer
        val cw = container.width.toFloat()
        val ch = container.height.toFloat()
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()

        if (zoomScale <= MIN_ZOOM + 0.01f) {
            zoomScale = MIN_ZOOM
            panX = 0f
            panY = 0f
            tv.setTransform(null)
        } else if (cw > 0f && ch > 0f && vw > 0f && vh > 0f) {
            val maxPanX = max(0f, (vw * zoomScale - cw) / 2f)
            val maxPanY = max(0f, (vh * zoomScale - ch) / 2f)
            panX = panX.coerceIn(-maxPanX, maxPanX)
            panY = panY.coerceIn(-maxPanY, maxPanY)
        }

        if (vw > 0f && vh > 0f) {
            tv.pivotX = vw / 2f
            tv.pivotY = vh / 2f
        }
        tv.scaleX = zoomScale
        tv.scaleY = zoomScale
        tv.translationX = panX
        tv.translationY = panY

        binding.btnZoomReset.text = String.format(Locale.US, "%.1fx", zoomScale)
    }

    private fun resetZoomAndPan() {
        zoomScale = MIN_ZOOM
        panX = 0f
        panY = 0f
        panModeEnabled = false
        applyZoomAndPan()
        updateToolbarModeButtons()
    }

    private fun toggleFillWidth() {
        val cw = binding.streamContainer.width.toFloat()
        val vw = binding.textureView.width.toFloat()
        if (cw <= 0f || vw <= 0f) return

        val fillScale = (cw / vw).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (abs(zoomScale - fillScale) < 0.05f || fillScale <= MIN_ZOOM + 0.05f) {
            resetZoomAndPan()
        } else {
            zoomScale = fillScale
            panX = 0f
            panY = 0f
            applyZoomAndPan()
            updateToolbarModeButtons()
        }
    }

    private fun mapScreenToNormalized(screenX: Float, screenY: Float): Pair<Float, Float> {
        val cw = binding.streamContainer.width.toFloat()
        val ch = binding.streamContainer.height.toFloat()
        val vw = binding.textureView.width.toFloat()
        val vh = binding.textureView.height.toFloat()
        if (cw <= 0f || ch <= 0f || vw <= 0f || vh <= 0f) {
            return 0.5f to 0.5f
        }

        val viewX = (screenX - cw / 2f - panX) / zoomScale + vw / 2f
        val viewY = (screenY - ch / 2f - panY) / zoomScale + vh / 2f
        val normX = (viewX / vw).coerceIn(0f, 1f)
        val normY = (viewY / vh).coerceIn(0f, 1f)
        return normX to normY
    }

    private fun updateToolbarModeButtons() {
        binding.btnPanMode.setBackgroundResource(
            if (panModeEnabled) R.drawable.bg_btn_viewer else R.drawable.bg_input
        )
    }

    private fun refreshHotspotGateway() {
        val gateway = LanDiscovery.getHotspotGatewayIp(this)
        hotspotGatewayIp = gateway
        if (!gateway.isNullOrBlank()) {
            binding.btnHotspotConnect.isEnabled = true
            binding.btnHotspotConnect.alpha = 1f
            binding.btnHotspotConnect.text = getString(R.string.viewer_hotspot_btn, gateway)
            if (binding.etHostIp.text.isNullOrBlank()) {
                binding.etHostIp.setText(gateway)
            }
        } else {
            binding.btnHotspotConnect.isEnabled = false
            binding.btnHotspotConnect.alpha = 0.55f
            binding.btnHotspotConnect.text = getString(R.string.viewer_hotspot_unavailable)
            if (binding.etHostIp.text.isNullOrBlank()) {
                getSavedHostIps().firstOrNull()?.let { recentIp ->
                    binding.etHostIp.setText(recentIp)
                }
            }
        }
    }

    private fun getSavedHostIps(): List<String> {
        val raw = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVED_HOST_IPS, "")
            .orEmpty()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_SAVED_HOSTS)
    }

    private fun saveHostIpHistory(ip: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return
        val updated = (listOf(cleanIp) + getSavedHostIps().filterNot { it == cleanIp })
            .take(MAX_SAVED_HOSTS)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_HOST_IPS, updated.joinToString(","))
            .apply()
    }

    private fun removeSavedHostIp(ip: String) {
        val updated = getSavedHostIps().filterNot { it == ip }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_HOST_IPS, updated.joinToString(","))
            .apply()
        renderSavedHostChips()
    }

    private fun renderSavedHostChips() {
        val saved = getSavedHostIps()
        val container = binding.recentHostsContainer
        container.removeAllViews()

        if (saved.isEmpty()) {
            binding.cardRecentHosts.visibility = View.GONE
            return
        }

        binding.cardRecentHosts.visibility = View.VISIBLE
        val marginEndPx = (8 * resources.displayMetrics.density).toInt()
        val padH = (14 * resources.displayMetrics.density).toInt()

        for (ip in saved) {
            val chip = Button(this).apply {
                text = ip
                isAllCaps = false
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundResource(R.drawable.bg_input)
                setPadding(padH, 0, padH, 0)
                minWidth = 0
                minimumWidth = 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (40 * resources.displayMetrics.density).toInt()
                ).apply {
                    marginEnd = marginEndPx
                }
                setOnClickListener {
                    binding.etHostIp.setText(ip)
                    val pin = binding.etPin.text?.toString()?.trim().orEmpty()
                    if (pin.length == 4) {
                        attemptConnect(ip, Protocol.DEFAULT_PORT)
                    } else {
                        showStatus(getString(R.string.viewer_err_invalid_pin))
                        binding.etPin.requestFocus()
                    }
                }
                setOnLongClickListener {
                    removeSavedHostIp(ip)
                    true
                }
            }
            container.addView(chip)
        }
    }

    private fun startHostDiscovery() {
        lanDiscovery.startDiscovery { hosts ->
            renderDiscoveredHosts(hosts)
        }
    }

    private fun renderDiscoveredHosts(hosts: List<DiscoveredHost>) {
        val container = binding.discoveredHostsContainer
        container.removeAllViews()

        if (hosts.isEmpty()) {
            binding.tvDiscoveredEmpty.visibility = View.VISIBLE
            return
        }

        binding.tvDiscoveredEmpty.visibility = View.GONE
        val marginBottom = (8 * resources.displayMetrics.density).toInt()

        for (host in hosts) {
            val btn = Button(this).apply {
                text = "${host.name}  (${host.hostAddress}:${host.port})"
                isAllCaps = false
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundResource(R.drawable.bg_input)
                setPadding(24, 18, 24, 18)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = marginBottom
                }
                setOnClickListener {
                    binding.etHostIp.setText(host.hostAddress)
                    val pin = binding.etPin.text?.toString()?.trim().orEmpty()
                    if (pin.length == 4) {
                        attemptConnect(host.hostAddress, host.port)
                    } else {
                        showStatus(getString(R.string.viewer_err_invalid_pin))
                        binding.etPin.requestFocus()
                    }
                }
            }
            container.addView(btn)
        }
    }

    private fun attemptConnect(hostIp: String, port: Int) {
        if (isConnecting.get() || isConnected.get()) return
        if (hostIp.isBlank()) {
            showStatus(getString(R.string.viewer_err_invalid_ip))
            binding.etHostIp.requestFocus()
            return
        }

        val pin = binding.etPin.text?.toString()?.trim().orEmpty()
        if (pin.length != 4) {
            showStatus(getString(R.string.viewer_err_invalid_pin))
            binding.etPin.requestFocus()
            return
        }

        val sessionId = sessionCounter.incrementAndGet()
        userRequestedDisconnect.set(false)
        pendingDisconnectReason = null
        isConnecting.set(true)
        binding.btnConnect.isEnabled = false
        binding.btnHotspotConnect.isEnabled = false
        showStatus(getString(R.string.viewer_connecting, hostIp))

        acquireWifiLock()
        sendExecutor?.shutdownNow()
        sendExecutor = Executors.newSingleThreadExecutor()

        networkThread = Thread({
            runClientSession(sessionId, hostIp, port, pin)
        }, "LanMirror-ViewerNet").apply { start() }
    }

    private fun runClientSession(sessionId: Long, hostIp: String, port: Int, pin: String) {
        var disconnectReason: String? = null
        var hasEverAuthenticated = false
        var reconnectAttempt = 0

        while (!userRequestedDisconnect.get() && sessionCounter.get() == sessionId) {
            var socket: Socket? = null
            try {
                socket = Socket()
                clientSocket = socket
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.connect(InetSocketAddress(hostIp, port), 5_000)
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS

                val reader = Protocol.PacketReader(BufferedInputStream(socket.getInputStream()))
                val writer = Protocol.PacketWriter(BufferedOutputStream(socket.getOutputStream()))
                packetWriter = writer

                // Step 1: Send 4-digit PIN auth packet
                writer.writePacket(Protocol.TYPE_AUTH, Protocol.encodeAuth(pin))

                val authResp = reader.readPacket()
                if (authResp.type != Protocol.TYPE_AUTH ||
                    Protocol.decodeAuth(authResp.payload) != Protocol.AUTH_OK
                ) {
                    disconnectReason = getString(R.string.viewer_err_auth)
                    break
                }

                // Auth passed -> save PIN & host IP history, then enter/stay in streaming mode
                if (!hasEverAuthenticated) {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_PIN, pin)
                        .apply()
                    saveHostIpHistory(hostIp)
                }
                hasEverAuthenticated = true
                reconnectAttempt = 0
                isConnecting.set(false)
                isConnected.set(true)

                runOnUiThread {
                    if (isDestroyed || isFinishing || sessionCounter.get() != sessionId) {
                        return@runOnUiThread
                    }
                    lanDiscovery.stopDiscovery()
                    binding.tvReconnectBanner.visibility = View.GONE
                    if (binding.streamContainer.visibility != View.VISIBLE) {
                        enterStreamingMode()
                    }
                }

                // Step 2: Receive video config, frames, & heartbeats
                while (!userRequestedDisconnect.get() && !socket.isClosed) {
                    val packet = reader.readPacket()
                    when (packet.type) {
                        Protocol.TYPE_VIDEO_CONFIG -> {
                            val cfg = Protocol.decodeVideoConfig(packet.payload)
                            val surfaceToUse: Surface?
                            synchronized(decoderConfigLock) {
                                pendingConfig = cfg
                                surfaceToUse = currentSurface
                            }
                            runOnUiThread {
                                if (isDestroyed || isFinishing) return@runOnUiThread
                                binding.textureView.setAspectRatio(cfg.width, cfg.height)
                                binding.textureView.post {
                                    if (!isDestroyed && !isFinishing) {
                                        applyZoomAndPan()
                                    }
                                }
                            }
                            if (surfaceToUse != null && surfaceToUse.isValid) {
                                decoder.configure(cfg.width, cfg.height, cfg.csd, surfaceToUse)
                            }
                        }

                        Protocol.TYPE_VIDEO_FRAME -> {
                            decoder.decodeFrame(packet.payload)
                        }

                        Protocol.TYPE_AUDIO_FRAME -> {
                            if (playAudioEnabled && packet.payload.isNotEmpty()) {
                                playAudioFrame(packet.payload)
                            }
                        }

                        Protocol.TYPE_RIDE_ALERT -> {
                            if (rideAlertChimeEnabled) {
                                playRideAlertChime()
                            }
                        }

                        Protocol.TYPE_PING -> Unit
                    }
                }
                break
            } catch (e: IOException) {
                packetWriter = null
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                clientSocket = null

                if (userRequestedDisconnect.get()) break

                if (hasEverAuthenticated && reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
                    reconnectAttempt++
                    isConnected.set(false)
                    isConnecting.set(true)
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            binding.tvReconnectBanner.visibility = View.VISIBLE
                        }
                    }
                    try {
                        Thread.sleep(RECONNECT_DELAY_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    disconnectReason = getString(
                        R.string.viewer_err_disconnected,
                        e.message ?: "Connection lost"
                    )
                    break
                }
            } catch (e: Exception) {
                if (!userRequestedDisconnect.get()) {
                    disconnectReason = getString(
                        R.string.viewer_err_disconnected,
                        e.message ?: "Stream error"
                    )
                }
                break
            }
        }

        val finalReason = if (userRequestedDisconnect.get()) pendingDisconnectReason else disconnectReason
        cleanupConnection(finalReason, sessionId)
    }

    private fun sendTouchEvent(action: Byte, normX: Float, normY: Float) {
        sendPacketAsync(Protocol.TYPE_TOUCH_EVENT, Protocol.encodeTouchEvent(action, normX, normY))
    }

    private fun sendGlobalAction(action: Byte) {
        sendPacketAsync(Protocol.TYPE_GLOBAL_ACTION, Protocol.encodeGlobalAction(action))
    }

    private fun sendPacketAsync(type: Byte, payload: ByteArray) {
        val writer = packetWriter ?: return
        val executor = sendExecutor ?: return
        if (executor.isShutdown) return
        try {
            executor.execute {
                try {
                    writer.writePacket(type, payload)
                } catch (_: IOException) {
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun disconnect(reason: String?) {
        val activeSession = sessionCounter.get()
        pendingDisconnectReason = reason
        userRequestedDisconnect.set(true)
        isConnected.set(false)
        isConnecting.set(false)
        val activeNet = networkThread
        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        activeNet?.interrupt()
        if (activeNet == null || !activeNet.isAlive) {
            cleanupConnection(reason, activeSession)
        }
    }

    private fun cleanupConnection(reason: String?, expectedSessionId: Long) {
        if (sessionCounter.get() != expectedSessionId) return

        isConnected.set(false)
        isConnecting.set(false)
        packetWriter = null
        synchronized(decoderConfigLock) {
            pendingConfig = null
        }
        decoder.stop()
        releaseAudioTrackAndTone()
        releaseWifiLock()

        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        clientSocket = null

        sendExecutor?.shutdownNow()
        sendExecutor = null

        runOnUiThread {
            if (!isDestroyed && !isFinishing && sessionCounter.get() == expectedSessionId) {
                binding.tvReconnectBanner.visibility = View.GONE
                resetZoomAndPan()
                exitStreamingMode()
                binding.btnConnect.isEnabled = true
                refreshHotspotGateway()
                renderSavedHostChips()
                if (!reason.isNullOrBlank()) {
                    showStatus(reason)
                }
                startHostDiscovery()
            }
        }
    }

    private fun acquireWifiLock() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "LanMirrorViewerWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let {
                if (it.isHeld) it.release()
            }
            wifiLock = null
        } catch (_: Exception) {
        }
    }

    private fun enterStreamingMode() {
        currentFocus?.let { focused ->
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(focused.windowToken, 0)
        }
        resetZoomAndPan()
        binding.setupContainer.visibility = View.GONE
        binding.streamContainer.visibility = View.VISIBLE
        binding.toolbarActionsScroll.visibility = View.GONE
        binding.tvRideActionFeedback.visibility = View.GONE
        binding.touchIndicatorView.clearTouches()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        nudgeVolumeAwayFromEdge(AudioManager.STREAM_MUSIC)
        registerVolumeReceiver()

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitStreamingMode() {
        unregisterVolumeReceiver()
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.removeCallbacks(hideRideFeedbackRunnable)
        binding.tvRideActionFeedback.visibility = View.GONE
        binding.touchIndicatorView.clearTouches()
        binding.streamContainer.visibility = View.GONE
        binding.setupContainer.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun playAudioFrame(pcmBytes: ByteArray) {
        synchronized(audioLock) {
            try {
                val track = audioTrack ?: createAudioTrack().also { audioTrack = it } ?: return
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    track.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_NON_BLOCKING)
                } else {
                    track.write(pcmBytes, 0, pcmBytes.size)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun createAudioTrack(): AudioTrack? {
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                Protocol.AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = (minBuf * 2).coerceAtLeast(3840)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    private fun playRideAlertChime() {
        synchronized(audioLock) {
            try {
                val tg = toneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, 95).also {
                    toneGenerator = it
                }
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 320)
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseAudioTrackAndTone() {
        synchronized(audioLock) {
            try {
                audioTrack?.stop()
            } catch (_: Throwable) {
            }
            try {
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null

            try {
                toneGenerator?.release()
            } catch (_: Throwable) {
            }
            toneGenerator = null
        }
    }

    private fun showStatus(message: String) {
        binding.tvViewerStatus.visibility = View.VISIBLE
        binding.tvViewerStatus.text = message
    }
}
