package com.local.lanmirror.host

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.local.lanmirror.R
import com.local.lanmirror.input.InputBridgeProvider
import com.local.lanmirror.input.RemoteControlAccessibilityService
import com.local.lanmirror.network.LanDiscovery
import com.local.lanmirror.network.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

data class HostSessionState(
    val isRunning: Boolean = false,
    val localIps: List<String> = emptyList(),
    val pin: String = "",
    val connectedViewerIp: String? = null,
    val errorMessage: String? = null
)

/**
 * Foreground service managing MediaProjection -> VirtualDisplay -> H264Encoder -> TCP Server (port 8888),
 * plus an optional Orientation Manager overlay and wake/Wi-Fi locks for uninterrupted streaming.
 */
class ScreenShareService : Service() {

    companion object {
        private const val TAG = "ScreenShareService"
        private const val CHANNEL_ID = "lanmirror_share_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_QUEUED_PACKETS = 60
        private const val MAX_QUEUED_AUDIO = 24
        private const val HEARTBEAT_INTERVAL_MS = 3_000L

        const val ACTION_START = "com.local.lanmirror.action.START_SHARE"
        const val ACTION_STOP = "com.local.lanmirror.action.STOP_SHARE"
        const val ACTION_SET_ORIENTATION = "com.local.lanmirror.action.SET_ORIENTATION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_PIN = "extra_pin"
        const val EXTRA_FORCE_LANDSCAPE = "extra_force_landscape"
        const val EXTRA_DIM_SCREEN = "extra_dim_screen"
        const val EXTRA_SHOW_FLOATING_BUBBLE = "extra_show_floating_bubble"
        const val EXTRA_SHOW_REMOTE_TOUCHES = "extra_show_remote_touches"
        const val EXTRA_SHARE_AUDIO = "extra_share_audio"
        const val EXTRA_QUALITY_SHORT_EDGE = "extra_quality_short_edge"
        const val EXTRA_QUALITY_BITRATE = "extra_quality_bitrate"

        private val _state = MutableStateFlow(HostSessionState())
        val state: StateFlow<HostSessionState> = _state.asStateFlow()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isRunning = AtomicBoolean(false)
    private val encoderLock = Any()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var encoder: H264Encoder? = null
    private var lanDiscovery: LanDiscovery? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var orientationOverlayView: View? = null
    private var overlayWindowManager: WindowManager? = null
    private var floatingBubbleView: View? = null
    private var bubbleWindowManager: WindowManager? = null
    private var bubbleLayoutParams: WindowManager.LayoutParams? = null
    private var bubbleSnappedRight = true
    private var bubbleVerticalFraction = 0.35f

    @Volatile
    private var showRemoteTouchesEnabled = false
    private var remoteTouchPointerView: View? = null
    private var pointerWindowManager: WindowManager? = null
    private var pointerLayoutParams: WindowManager.LayoutParams? = null
    private var pointerSizePx = 0

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    private val clientLock = Any()

    @Volatile
    private var activeClientSocket: Socket? = null

    @Volatile
    private var activeClientWriter: Protocol.PacketWriter? = null
    private var clientSendThread: Thread? = null
    private val sendQueue = LinkedBlockingQueue<Pair<Byte, ByteArray>>(MAX_QUEUED_PACKETS)
    private val audioQueue = LinkedBlockingQueue<ByteArray>(MAX_QUEUED_AUDIO)
    private val pendingRideAlert = AtomicBoolean(false)

    private var sessionPin: String = "0000"
    private var currentDisplayWidth = 0
    private var currentDisplayHeight = 0
    private var currentDisplayDpi = DisplayMetrics.DENSITY_HIGH
    private var configuredShortEdge = 720
    private var configuredBitrate = H264Encoder.DEFAULT_BITRATE
    private var encoderRecoveryCount = 0

    @Volatile
    private var audioRecord: AudioRecord? = null
    private var audioCaptureThread: Thread? = null
    private var rideAlertReceiverRegistered = false

    private val rideAlertReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RemoteControlAccessibilityService.ACTION_RIDE_ALERT &&
                isRunning.get() && activeClientWriter != null
            ) {
                pendingRideAlert.set(true)
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system or user")
            stopSharing()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && isRunning.get()) {
                handleDisplayMetricsChanged()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharing()
                return START_NOT_STICKY
            }

            ACTION_SET_ORIENTATION -> {
                if (isRunning.get()) {
                    val forceLandscape = intent.getBooleanExtra(EXTRA_FORCE_LANDSCAPE, false)
                    val dimScreen = intent.getBooleanExtra(EXTRA_DIM_SCREEN, false)
                    val showBubble = intent.getBooleanExtra(EXTRA_SHOW_FLOATING_BUBBLE, true)
                    val showRemoteTouches = intent.getBooleanExtra(EXTRA_SHOW_REMOTE_TOUCHES, false)
                    applyOverlayOptions(forceLandscape, dimScreen)
                    applyFloatingBubble(showBubble)
                    applyRemoteTouchPointer(showRemoteTouches)
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val pin = intent.getStringExtra(EXTRA_PIN) ?: "0000"
                val forceLandscape = intent.getBooleanExtra(EXTRA_FORCE_LANDSCAPE, false)
                val dimScreen = intent.getBooleanExtra(EXTRA_DIM_SCREEN, false)
                val showBubble = intent.getBooleanExtra(EXTRA_SHOW_FLOATING_BUBBLE, true)
                val showRemoteTouches = intent.getBooleanExtra(EXTRA_SHOW_REMOTE_TOUCHES, false)
                val shareAudio = intent.getBooleanExtra(EXTRA_SHARE_AUDIO, false)
                val shortEdge = intent.getIntExtra(EXTRA_QUALITY_SHORT_EDGE, 720)
                val bitrate = intent.getIntExtra(EXTRA_QUALITY_BITRATE, H264Encoder.DEFAULT_BITRATE)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.e(TAG, "Invalid MediaProjection result")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startSharing(
                    resultCode,
                    resultData,
                    pin,
                    forceLandscape,
                    dimScreen,
                    showBubble,
                    showRemoteTouches,
                    shareAudio,
                    shortEdge,
                    bitrate
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun startSharing(
        resultCode: Int,
        resultData: Intent,
        pin: String,
        forceLandscape: Boolean,
        dimScreen: Boolean,
        showBubble: Boolean,
        showRemoteTouches: Boolean,
        shareAudio: Boolean,
        shortEdge: Int,
        bitrate: Int
    ) {
        if (isRunning.get()) {
            stopSharingInternal()
        }

        sessionPin = pin
        configuredShortEdge = shortEdge.coerceIn(360, 1080)
        configuredBitrate = bitrate.coerceIn(500_000, 8_000_000)

        // Android 14/15 requirement: startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // MUST be called BEFORE mediaProjectionManager.getMediaProjection().
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireWakeAndWifiLocks()
        applyOverlayOptions(forceLandscape, dimScreen)
        applyFloatingBubble(showBubble)
        applyRemoteTouchPointer(showRemoteTouches)

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            releaseWakeAndWifiLocks()
            applyOverlayOptions(false, false)
            applyFloatingBubble(false)
            applyRemoteTouchPointer(false)
            _state.value = HostSessionState(
                isRunning = false,
                errorMessage = "Screen capture permission failed: ${e.message}"
            )
            stopSelf()
            return
        }

        if (projection == null) {
            releaseWakeAndWifiLocks()
            applyOverlayOptions(false, false)
            applyFloatingBubble(false)
            applyRemoteTouchPointer(false)
            _state.value = HostSessionState(
                isRunning = false,
                errorMessage = "MediaProjection returned null"
            )
            stopSelf()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val (rawW, rawH, dpi) = readDisplayMetrics()
        currentDisplayWidth = rawW
        currentDisplayHeight = rawH
        currentDisplayDpi = dpi
        encoderRecoveryCount = 0

        val newEncoder = try {
            createEncoderWithFallback(rawW, rawH)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting H264Encoder", t)
            releaseWakeAndWifiLocks()
            applyOverlayOptions(false, false)
            applyFloatingBubble(false)
            applyRemoteTouchPointer(false)
            try {
                projection.unregisterCallback(projectionCallback)
                projection.stop()
            } catch (_: Exception) {
            }
            mediaProjection = null
            _state.value = HostSessionState(
                isRunning = false,
                errorMessage = "Video encoder failed: ${t.message}"
            )
            stopSelf()
            return
        }
        synchronized(encoderLock) {
            encoder = newEncoder
        }

        virtualDisplay = projection.createVirtualDisplay(
            "LanMirrorDisplay",
            newEncoder.width,
            newEncoder.height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            newEncoder.inputSurface,
            null,
            mainHandler
        )

        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, mainHandler)

        isRunning.set(true)

        val ips = LanDiscovery.getLocalIpAddresses()
        _state.value = HostSessionState(
            isRunning = true,
            localIps = ips,
            pin = sessionPin,
            connectedViewerIp = null,
            errorMessage = null
        )

        lanDiscovery = LanDiscovery(this).apply {
            registerHost("LanMirror-${Build.MODEL}", Protocol.DEFAULT_PORT)
        }

        registerRideAlertReceiver()
        if (shareAudio) {
            startAudioCapture(projection)
        }
        startTcpServer()
    }

    private fun createEncoderWithFallback(rawW: Int, rawH: Int): H264Encoder {
        val targets = intArrayOf(configuredShortEdge, 540, 480).distinct()
        var lastError: Throwable? = null
        for (target in targets) {
            val (encW, encH) = H264Encoder.calculateScaledSize(rawW, rawH, target)
            try {
                return createAndStartEncoder(encW, encH, configuredBitrate)
            } catch (t: Throwable) {
                Log.w(TAG, "Encoder failed for ${encW}x${encH}, trying lower resolution", t)
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Unable to configure H.264 encoder")
    }

    private fun createAndStartEncoder(width: Int, height: Int, bitrate: Int): H264Encoder {
        return H264Encoder(
            width = width,
            height = height,
            bitrate = bitrate,
            onCodecConfig = { w, h, csd ->
                val payload = Protocol.encodeVideoConfig(w, h, csd)
                enqueueForActiveViewer(Protocol.TYPE_VIDEO_CONFIG, payload, isConfig = true)
            },
            onEncodedFrame = { frameBytes ->
                encoderRecoveryCount = 0
                enqueueForActiveViewer(Protocol.TYPE_VIDEO_FRAME, frameBytes, isConfig = false)
            },
            onEncoderError = { err ->
                Log.w(TAG, "Scheduling encoder recovery after error", err)
                mainHandler.post { recoverEncoderIfRunning() }
            }
        ).apply { start() }
    }

    private fun recoverEncoderIfRunning() {
        if (!isRunning.get()) return
        if (encoderRecoveryCount >= 3) {
            Log.e(TAG, "Exceeded max encoder recovery attempts, stopping share")
            _state.value = _state.value.copy(errorMessage = "Video encoder stopped by system")
            stopSharing()
            return
        }
        encoderRecoveryCount++
        val (rawW, rawH, dpi) = readDisplayMetrics()
        synchronized(encoderLock) {
            if (!isRunning.get()) return
            val oldEnc = encoder
            var nextEnc: H264Encoder? = null
            try {
                nextEnc = createEncoderWithFallback(rawW, rawH)
                virtualDisplay?.resize(nextEnc.width, nextEnc.height, dpi)
                virtualDisplay?.surface = nextEnc.inputSurface
                encoder = nextEnc
                oldEnc?.stop()
                Log.i(TAG, "Recovered H.264 encoder (${nextEnc.width}x${nextEnc.height})")
            } catch (t: Throwable) {
                nextEnc?.stop()
                Log.e(TAG, "Encoder recovery failed", t)
            }
        }
    }

    private fun handleDisplayMetricsChanged() {
        val (newRawW, newRawH, newDpi) = readDisplayMetrics()
        if (newRawW == currentDisplayWidth && newRawH == currentDisplayHeight) return

        currentDisplayWidth = newRawW
        currentDisplayHeight = newRawH
        currentDisplayDpi = newDpi
        mainHandler.post { reclampFloatingBubble() }

        val (encW, encH) = H264Encoder.calculateScaledSize(newRawW, newRawH, configuredShortEdge)
        synchronized(encoderLock) {
            val currentEnc = encoder
            if (currentEnc != null && currentEnc.width == encW && currentEnc.height == encH) {
                return
            }
            Log.i(TAG, "Display rotated/resized -> reconfiguring encoder to ${encW}x${encH}")
            var nextEncoder: H264Encoder? = null
            try {
                nextEncoder = createEncoderWithFallback(newRawW, newRawH)
                virtualDisplay?.resize(nextEncoder.width, nextEncoder.height, newDpi)
                virtualDisplay?.surface = nextEncoder.inputSurface
                encoder = nextEncoder
                currentEnc?.stop()
            } catch (t: Throwable) {
                nextEncoder?.stop()
                Log.e(TAG, "Failed reconfiguring encoder on display change", t)
            }
        }
    }

    private fun startTcpServer() {
        serverThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(Protocol.DEFAULT_PORT))
                }
                serverSocket = ss
                Log.i(TAG, "TCP Server listening on port ${Protocol.DEFAULT_PORT}")

                while (isRunning.get()) {
                    val socket = try {
                        ss.accept()
                    } catch (e: IOException) {
                        if (isRunning.get()) {
                            Log.w(TAG, "ServerSocket accept error", e)
                        }
                        break
                    }
                    Thread({ handleClientConnection(socket) }, "LanMirror-HostClient").start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start TCP server", e)
                if (isRunning.get()) {
                    _state.value = _state.value.copy(
                        errorMessage = "TCP server error on port ${Protocol.DEFAULT_PORT}: ${e.message}"
                    )
                }
            }
        }, "LanMirror-HostServer").apply { start() }
    }

    private fun handleClientConnection(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        Log.i(TAG, "Incoming connection from $remoteIp")
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 10_000 // 10s timeout for PIN handshake

            val reader = Protocol.PacketReader(BufferedInputStream(socket.getInputStream()))
            val writer = Protocol.PacketWriter(BufferedOutputStream(socket.getOutputStream()))

            val authPacket = reader.readPacket()
            if (authPacket.type != Protocol.TYPE_AUTH) {
                Log.w(TAG, "Expected AUTH packet from $remoteIp, got ${authPacket.type}")
                socket.close()
                return
            }

            val receivedPin = Protocol.decodeAuth(authPacket.payload)
            if (receivedPin != sessionPin) {
                Log.w(TAG, "Invalid PIN attempt from $remoteIp")
                writer.writePacket(Protocol.TYPE_AUTH, Protocol.encodeAuth(Protocol.AUTH_DENIED))
                socket.close()
                return
            }

            // Auth succeeded
            socket.soTimeout = 0
            writer.writePacket(Protocol.TYPE_AUTH, Protocol.encodeAuth(Protocol.AUTH_OK))

            val initialConfigPayload = synchronized(encoderLock) {
                val enc = encoder
                val csd = enc?.latestCsd
                if (enc != null && csd != null) {
                    Protocol.encodeVideoConfig(enc.width, enc.height, csd)
                } else {
                    null
                }
            }

            replaceActiveClient(socket, writer, remoteIp, initialConfigPayload)
            synchronized(encoderLock) {
                encoder?.requestSyncFrame()
            }

            // Listen for reverse touch / navigation control packets from Viewer
            while (isRunning.get() && !socket.isClosed) {
                val packet = reader.readPacket()
                when (packet.type) {
                    Protocol.TYPE_TOUCH_EVENT -> {
                        val touch = Protocol.decodeTouchEvent(packet.payload)
                        showRemoteTouchPointer(touch.action, touch.normX, touch.normY)
                        InputBridgeProvider.sendTouch(this, touch.action, touch.normX, touch.normY)
                    }

                    Protocol.TYPE_GLOBAL_ACTION -> {
                        val navAction = Protocol.decodeGlobalAction(packet.payload)
                        InputBridgeProvider.sendNavAction(this, navAction)
                    }
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "Client $remoteIp disconnected: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Client $remoteIp handler error", e)
        } finally {
            clearActiveClientIfMatches(socket)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun replaceActiveClient(
        socket: Socket,
        writer: Protocol.PacketWriter,
        remoteIp: String,
        initialConfigPayload: ByteArray?
    ) {
        synchronized(clientLock) {
            val previous = activeClientSocket
            activeClientSocket = socket
            activeClientWriter = writer
            sendQueue.clear()
            audioQueue.clear()
            pendingRideAlert.set(false)
            if (initialConfigPayload != null) {
                sendQueue.offer(Protocol.TYPE_VIDEO_CONFIG to initialConfigPayload)
            }
            clientSendThread?.interrupt()
            if (previous != null && previous !== socket) {
                try {
                    previous.close()
                } catch (_: Exception) {
                }
            }
            clientSendThread = Thread({
                runSenderLoop(socket, writer)
            }, "LanMirror-HostSend").apply { start() }
        }
        _state.value = _state.value.copy(connectedViewerIp = remoteIp)
        updateBubbleStatusDot(isStreaming = true)
    }

    private fun runSenderLoop(socket: Socket, writer: Protocol.PacketWriter) {
        var lastSendMs = SystemClock.uptimeMillis()
        try {
            while (isRunning.get() && activeClientSocket === socket && !socket.isClosed) {
                if (pendingRideAlert.getAndSet(false)) {
                    writer.writePacket(Protocol.TYPE_RIDE_ALERT, ByteArray(0))
                    lastSendMs = SystemClock.uptimeMillis()
                    continue
                }

                val videoItem = sendQueue.poll()
                if (videoItem != null) {
                    writer.writePacket(videoItem.first, videoItem.second)
                    lastSendMs = SystemClock.uptimeMillis()
                    continue
                }

                val audioItem = audioQueue.poll()
                if (audioItem != null) {
                    writer.writePacket(Protocol.TYPE_AUDIO_FRAME, audioItem)
                    lastSendMs = SystemClock.uptimeMillis()
                    continue
                }

                val waitMs = if (audioRecord != null) 25L else HEARTBEAT_INTERVAL_MS
                val nextVideo = sendQueue.poll(waitMs, TimeUnit.MILLISECONDS)
                if (nextVideo != null) {
                    writer.writePacket(nextVideo.first, nextVideo.second)
                    lastSendMs = SystemClock.uptimeMillis()
                } else if (SystemClock.uptimeMillis() - lastSendMs >= HEARTBEAT_INTERVAL_MS) {
                    writer.writePacket(Protocol.TYPE_PING, ByteArray(0))
                    lastSendMs = SystemClock.uptimeMillis()
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            Log.w(TAG, "Sender write error, closing viewer socket", e)
            clearActiveClientIfMatches(socket)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun clearActiveClientIfMatches(socket: Socket) {
        var cleared = false
        synchronized(clientLock) {
            if (activeClientSocket === socket) {
                activeClientSocket = null
                activeClientWriter = null
                sendQueue.clear()
                audioQueue.clear()
                pendingRideAlert.set(false)
                clientSendThread?.interrupt()
                clientSendThread = null
                cleared = true
            }
        }
        if (cleared && isRunning.get()) {
            _state.value = _state.value.copy(connectedViewerIp = null)
            updateBubbleStatusDot(isStreaming = false)
        }
    }

    private fun enqueueForActiveViewer(type: Byte, payload: ByteArray, isConfig: Boolean) {
        if (activeClientWriter == null) return
        if (isConfig) {
            sendQueue.clear()
            sendQueue.offer(type to payload)
            return
        }
        if (!sendQueue.offer(type to payload)) {
            // Drop stale queued frames on temporary Wi-Fi stall so latency stays low
            sendQueue.clear()
            sendQueue.offer(type to payload)
            encoder?.requestSyncFrame()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun applyOverlayOptions(forceLandscape: Boolean, dimScreen: Boolean) {
        runOnMain {
            val needsOverlay = (forceLandscape || dimScreen) && Settings.canDrawOverlays(this)
            if (!needsOverlay) {
                val existing = orientationOverlayView
                val existingWm = overlayWindowManager
                    ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                if (existing != null && existingWm != null) {
                    try {
                        existingWm.removeViewImmediate(existing)
                    } catch (_: Throwable) {
                    }
                }
                orientationOverlayView = null
                overlayWindowManager = null
                return@runOnMain
            }

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                1,
                1,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                screenOrientation = if (forceLandscape) {
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                screenBrightness = if (dimScreen) {
                    0.01f
                } else {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }

            val existingView = orientationOverlayView
            val existingWm = overlayWindowManager
            if (existingView != null && existingWm != null) {
                try {
                    existingWm.updateViewLayout(existingView, params)
                    Log.i(TAG, "Updated Host overlay (landscape=$forceLandscape, dim=$dimScreen)")
                    return@runOnMain
                } catch (_: Throwable) {
                    orientationOverlayView = null
                    overlayWindowManager = null
                }
            }

            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val overlayContext: Context = if (display != null) {
                createDisplayContext(display)
            } else {
                this
            }
            val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@runOnMain

            try {
                val view = View(overlayContext).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                }
                wm.addView(view, params)
                orientationOverlayView = view
                overlayWindowManager = wm
                Log.i(TAG, "Applied Host overlay (landscape=$forceLandscape, dim=$dimScreen)")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed adding display overlay", t)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun applyFloatingBubble(show: Boolean) {
        runOnMain {
            if (!show || !Settings.canDrawOverlays(this)) {
                removeFloatingBubbleOnMain()
                return@runOnMain
            }

            if (floatingBubbleView != null) {
                updateBubbleStatusDot(_state.value.connectedViewerIp != null)
                return@runOnMain
            }

            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val overlayContext: Context = if (display != null) {
                createDisplayContext(display)
            } else {
                this
            }
            val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@runOnMain

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val density = overlayContext.resources.displayMetrics.density
            val bubbleSizePx = (54f * density).roundToInt()
            val edgePadPx = (6f * density).roundToInt()
            val (screenW, screenH, _) = readDisplayMetrics()

            val initialX = if (bubbleSnappedRight) {
                (screenW - bubbleSizePx - edgePadPx).coerceAtLeast(edgePadPx)
            } else {
                edgePadPx
            }
            val initialY = (screenH * bubbleVerticalFraction).roundToInt()
                .coerceIn((28f * density).roundToInt(), (screenH - bubbleSizePx - (28f * density).roundToInt()).coerceAtLeast((28f * density).roundToInt()))

            val params = WindowManager.LayoutParams(
                bubbleSizePx,
                bubbleSizePx,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialX
                y = initialY
            }

            val bubbleView = try {
                LayoutInflater.from(overlayContext).inflate(R.layout.view_floating_bubble, null)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed inflating floating bubble", t)
                return@runOnMain
            }

            bubbleView.findViewById<View>(R.id.ivBubbleIcon)?.apply {
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                clipToOutline = true
            }

            val touchSlop = ViewConfiguration.get(overlayContext).scaledTouchSlop
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var isDragging = false

            bubbleView.setOnTouchListener { v, event ->
                val curParams = bubbleLayoutParams ?: return@setOnTouchListener false
                val curWm = bubbleWindowManager ?: return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = curParams.x
                        startY = curParams.y
                        isDragging = false
                        v.animate().scaleX(0.92f).scaleY(0.92f).alpha(0.85f).setDuration(80).start()
                        true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (sw, sh, _) = readDisplayMetrics()
                            val d = overlayContext.resources.displayMetrics.density
                            val pad = (6f * d).roundToInt()
                            val vPad = (24f * d).roundToInt()
                            val bw = v.width.takeIf { it > 0 } ?: bubbleSizePx
                            val bh = v.height.takeIf { it > 0 } ?: bubbleSizePx
                            curParams.x = (startX + dx).roundToInt()
                                .coerceIn(pad, (sw - bw - pad).coerceAtLeast(pad))
                            curParams.y = (startY + dy).roundToInt()
                                .coerceIn(vPad, (sh - bh - vPad).coerceAtLeast(vPad))
                            try {
                                curWm.updateViewLayout(v, curParams)
                            } catch (_: Throwable) {
                            }
                        }
                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(80).start()
                        if (!isDragging) {
                            v.performClick()
                            openHostActivity()
                        } else {
                            val (sw, sh, _) = readDisplayMetrics()
                            val d = overlayContext.resources.displayMetrics.density
                            val pad = (6f * d).roundToInt()
                            val bw = v.width.takeIf { it > 0 } ?: bubbleSizePx
                            bubbleSnappedRight = curParams.x + bw / 2 >= sw / 2
                            curParams.x = if (bubbleSnappedRight) {
                                (sw - bw - pad).coerceAtLeast(pad)
                            } else {
                                pad
                            }
                            bubbleVerticalFraction = (curParams.y.toFloat() / sh.coerceAtLeast(1))
                                .coerceIn(0.05f, 0.85f)
                            try {
                                curWm.updateViewLayout(v, curParams)
                            } catch (_: Throwable) {
                            }
                        }
                        isDragging = false
                        true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(80).start()
                        isDragging = false
                        true
                    }

                    else -> false
                }
            }

            try {
                wm.addView(bubbleView, params)
                floatingBubbleView = bubbleView
                bubbleWindowManager = wm
                bubbleLayoutParams = params
                updateBubbleStatusDot(_state.value.connectedViewerIp != null)
                Log.i(TAG, "Displayed Host floating bubble")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed adding floating bubble", t)
            }
        }
    }

    private fun reclampFloatingBubble() {
        val view = floatingBubbleView ?: return
        val wm = bubbleWindowManager ?: return
        val params = bubbleLayoutParams ?: return
        val density = view.resources.displayMetrics.density
        val bw = view.width.takeIf { it > 0 } ?: (54f * density).roundToInt()
        val bh = view.height.takeIf { it > 0 } ?: (54f * density).roundToInt()
        val pad = (6f * density).roundToInt()
        val vPad = (24f * density).roundToInt()
        val (sw, sh, _) = readDisplayMetrics()

        params.x = if (bubbleSnappedRight) {
            (sw - bw - pad).coerceAtLeast(pad)
        } else {
            pad
        }
        params.y = (sh * bubbleVerticalFraction).roundToInt()
            .coerceIn(vPad, (sh - bh - vPad).coerceAtLeast(vPad))
        try {
            wm.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private fun updateBubbleStatusDot(isStreaming: Boolean) {
        mainHandler.post {
            val dot = floatingBubbleView?.findViewById<View>(R.id.bubbleStatusDot) ?: return@post
            val bg = dot.background?.mutate() as? GradientDrawable ?: return@post
            val colorRes = if (isStreaming) R.color.accent_host else R.color.accent_warning
            bg.setColor(ContextCompat.getColor(this, colorRes))
        }
    }

    private fun removeFloatingBubbleOnMain() {
        val existing = floatingBubbleView
        val existingWm = bubbleWindowManager
            ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (existing != null && existingWm != null) {
            try {
                existingWm.removeViewImmediate(existing)
            } catch (_: Throwable) {
            }
        }
        floatingBubbleView = null
        bubbleWindowManager = null
        bubbleLayoutParams = null
    }

    private fun applyRemoteTouchPointer(show: Boolean) {
        showRemoteTouchesEnabled = show && Settings.canDrawOverlays(this)
        runOnMain {
            if (!showRemoteTouchesEnabled) {
                removeRemoteTouchPointerOnMain()
                return@runOnMain
            }
            if (remoteTouchPointerView != null) return@runOnMain

            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val overlayContext: Context = if (display != null) {
                createDisplayContext(display)
            } else {
                this
            }
            val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return@runOnMain

            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val density = overlayContext.resources.displayMetrics.density
            val sizePx = (36f * density).roundToInt()
            pointerSizePx = sizePx

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            val dotView = View(overlayContext).apply {
                setBackgroundResource(R.drawable.bg_remote_touch_dot)
                visibility = View.INVISIBLE
                alpha = 0f
            }

            try {
                wm.addView(dotView, params)
                remoteTouchPointerView = dotView
                pointerWindowManager = wm
                pointerLayoutParams = params
                Log.i(TAG, "Prepared Host remote touch pointer overlay")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed adding remote touch pointer overlay", t)
            }
        }
    }

    private fun showRemoteTouchPointer(action: Byte, normX: Float, normY: Float) {
        if (!showRemoteTouchesEnabled) return
        runOnMain {
            val view = remoteTouchPointerView ?: return@runOnMain
            val wm = pointerWindowManager ?: return@runOnMain
            val params = pointerLayoutParams ?: return@runOnMain
            val (screenW, screenH, _) = readDisplayMetrics()
            if (screenW <= 0 || screenH <= 0) return@runOnMain

            val half = pointerSizePx / 2
            params.x = (normX.coerceIn(0f, 1f) * screenW).roundToInt() - half
            params.y = (normY.coerceIn(0f, 1f) * screenH).roundToInt() - half
            try {
                wm.updateViewLayout(view, params)
            } catch (_: Throwable) {
                return@runOnMain
            }

            when (action) {
                Protocol.TOUCH_DOWN, Protocol.TOUCH_MOVE -> {
                    view.animate().cancel()
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.alpha = 1f
                    view.visibility = View.VISIBLE
                }

                Protocol.TOUCH_UP -> {
                    view.animate().cancel()
                    view.visibility = View.VISIBLE
                    view.animate()
                        .scaleX(1.35f)
                        .scaleY(1.35f)
                        .alpha(0f)
                        .setDuration(220L)
                        .withEndAction {
                            if (remoteTouchPointerView === view) {
                                view.visibility = View.INVISIBLE
                                view.scaleX = 1f
                                view.scaleY = 1f
                            }
                        }
                        .start()
                }
            }
        }
    }

    private fun removeRemoteTouchPointerOnMain() {
        val existing = remoteTouchPointerView
        val existingWm = pointerWindowManager
            ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        if (existing != null && existingWm != null) {
            try {
                existing.animate().cancel()
                existingWm.removeViewImmediate(existing)
            } catch (_: Throwable) {
            }
        }
        remoteTouchPointerView = null
        pointerWindowManager = null
        pointerLayoutParams = null
    }

    private fun openHostActivity() {
        val launchIntent = Intent(this, HostActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        try {
            startActivity(launchIntent)
        } catch (t: Throwable) {
            Log.w(TAG, "Direct startActivity failed, trying PendingIntent", t)
            try {
                val pi = PendingIntent.getActivity(
                    this,
                    2,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                pi.send()
            } catch (t2: Throwable) {
                Log.w(TAG, "PendingIntent launch failed", t2)
            }
        }
    }

    private fun acquireWakeAndWifiLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanMirror::HostWakeLock")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed acquiring wakeLock", t)
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "LanMirror::HostWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed acquiring wifiLock", t)
        }
    }

    private fun releaseWakeAndWifiLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wifiLock = null
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val densityDpi = resources.displayMetrics.densityDpi
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayContext = createDisplayContext(display)
            val wm = displayContext.getSystemService(WindowManager::class.java)
            val bounds = wm?.currentWindowMetrics?.bounds
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return Triple(bounds.width(), bounds.height(), densityDpi)
            }
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
    }

    private fun stopSharing() {
        stopSharingInternal()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun stopSharingInternal() {
        if (!isRunning.get() && mediaProjection == null && serverSocket == null) {
            applyOverlayOptions(false, false)
            applyFloatingBubble(false)
            applyRemoteTouchPointer(false)
            releaseWakeAndWifiLocks()
            return
        }
        isRunning.set(false)
        applyOverlayOptions(false, false)
        applyFloatingBubble(false)
        applyRemoteTouchPointer(false)

        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }

        lanDiscovery?.unregisterHost()
        lanDiscovery = null
        unregisterRideAlertReceiver()
        stopAudioCapture()

        synchronized(clientLock) {
            try {
                activeClientSocket?.close()
            } catch (_: Exception) {
            }
            activeClientSocket = null
            activeClientWriter = null
            sendQueue.clear()
            audioQueue.clear()
            pendingRideAlert.set(false)
            clientSendThread?.interrupt()
            clientSendThread = null
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            serverThread?.join(300)
        } catch (_: InterruptedException) {
        }
        serverThread = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        synchronized(encoderLock) {
            encoder?.stop()
            encoder = null
        }

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        InputBridgeProvider.releaseClient()
        releaseWakeAndWifiLocks()

        _state.value = HostSessionState(isRunning = false)
    }

    private fun registerRideAlertReceiver() {
        if (rideAlertReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                this,
                rideAlertReceiver,
                IntentFilter(RemoteControlAccessibilityService.ACTION_RIDE_ALERT),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            rideAlertReceiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterRideAlertReceiver() {
        if (!rideAlertReceiverRegistered) return
        rideAlertReceiverRegistered = false
        try {
            unregisterReceiver(rideAlertReceiver)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO not granted, skipping audio capture")
            return
        }

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                Protocol.AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = (minBuf * 2).coerceAtLeast(3840)
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Protocol.AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                Log.w(TAG, "AudioRecord failed to initialize")
                return
            }

            audioRecord = record
            record.startRecording()

            audioCaptureThread = Thread({
                val chunk = ByteArray(1920) // 40ms @ 24kHz 16-bit mono
                var silentChunks = 0
                while (isRunning.get() && audioRecord === record) {
                    val read = try {
                        record.read(chunk, 0, chunk.size)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (read > 0) {
                        if (activeClientWriter == null) continue
                        val isSilent = isPcmSilent(chunk, read)
                        if (isSilent) {
                            silentChunks++
                            if (silentChunks > 5) continue
                        } else {
                            silentChunks = 0
                        }
                        val payload = if (read == chunk.size) chunk.copyOf() else chunk.copyOf(read)
                        if (!audioQueue.offer(payload)) {
                            audioQueue.poll()
                            audioQueue.offer(payload)
                        }
                    } else if (read == 0) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                    } else {
                        break
                    }
                }
            }, "LanMirror-AudioCap").apply { start() }

            Log.i(TAG, "Started AudioPlaybackCapture at ${Protocol.AUDIO_SAMPLE_RATE} Hz")
        } catch (t: Throwable) {
            Log.w(TAG, "AudioPlaybackCapture failed to start", t)
            stopAudioCapture()
        }
    }

    private fun isPcmSilent(bytes: ByteArray, length: Int): Boolean {
        val sampleBytes = length and 1.inv()
        var i = 0
        while (i < sampleBytes) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            if (abs(sample) >= 12) return false
            i += 2
        }
        return true
    }

    private fun stopAudioCapture() {
        val record = audioRecord
        audioRecord = null
        try {
            record?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioCaptureThread?.join(250)
        } catch (_: InterruptedException) {
        }
        audioCaptureThread = null
        try {
            record?.release()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        stopSharingInternal()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HostActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenShareService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notification_action_stop), stopIntent)
            .setOngoing(true)
            .build()
    }
}
