package com.local.lanmirror.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ViewerActivity : AppCompatActivity() {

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

    @Volatile
    private var clientSocket: Socket? = null
    @Volatile
    private var packetWriter: Protocol.PacketWriter? = null

    private var networkThread: Thread? = null
    private var sendExecutor: ExecutorService? = null

    private var lastMoveSendMs = 0L
    private var lastMoveX = -1f
    private var lastMoveY = -1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        lanDiscovery = LanDiscovery(this)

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
        if (!isConnected.get()) {
            startHostDiscovery()
        }
    }

    override fun onPause() {
        super.onPause()
        lanDiscovery.stopDiscovery()
    }

    override fun onDestroy() {
        disconnect(null)
        lanDiscovery.stopDiscovery()
        super.onDestroy()
    }

    private fun setupPreConnectUi() {
        binding.btnBack.setOnClickListener { finish() }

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
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStreamSurfaceAndToolbar() {
        binding.surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val cfg: Protocol.VideoConfig?
                synchronized(decoderConfigLock) {
                    currentSurface = holder.surface
                    cfg = pendingConfig
                }
                if (cfg != null) {
                    decoder.configure(cfg.width, cfg.height, cfg.csd, holder.surface)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                synchronized(decoderConfigLock) {
                    currentSurface = holder.surface
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                synchronized(decoderConfigLock) {
                    currentSurface = null
                }
                decoder.stop()
            }
        })

        binding.surfaceView.setOnTouchListener { view, event ->
            if (!isConnected.get() || view.width <= 0 || view.height <= 0) {
                return@setOnTouchListener false
            }

            val normX = (event.x / view.width.toFloat()).coerceIn(0f, 1f)
            val normY = (event.y / view.height.toFloat()).coerceIn(0f, 1f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastMoveX = normX
                    lastMoveY = normY
                    lastMoveSendMs = SystemClock.uptimeMillis()
                    sendTouchEvent(Protocol.TOUCH_DOWN, normX, normY)
                }

                MotionEvent.ACTION_MOVE -> {
                    val now = SystemClock.uptimeMillis()
                    val dist = abs(normX - lastMoveX) + abs(normY - lastMoveY)
                    if (now - lastMoveSendMs >= 16L || dist >= 0.015f) {
                        lastMoveX = normX
                        lastMoveY = normY
                        lastMoveSendMs = now
                        sendTouchEvent(Protocol.TOUCH_MOVE, normX, normY)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    sendTouchEvent(Protocol.TOUCH_UP, normX, normY)
                }
            }
            true
        }

        binding.btnToolbarToggle.setOnClickListener {
            val actions = binding.toolbarActions
            actions.visibility = if (actions.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.btnNavBack.setOnClickListener { sendGlobalAction(Protocol.NAV_BACK) }
        binding.btnNavHome.setOnClickListener { sendGlobalAction(Protocol.NAV_HOME) }
        binding.btnNavRecents.setOnClickListener { sendGlobalAction(Protocol.NAV_RECENTS) }
        binding.btnDisconnect.setOnClickListener { disconnect("Disconnected by user") }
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

        isConnecting.set(true)
        binding.btnConnect.isEnabled = false
        showStatus(getString(R.string.viewer_connecting, hostIp))

        sendExecutor?.shutdownNow()
        sendExecutor = Executors.newSingleThreadExecutor()

        networkThread = Thread({
            runClientSession(hostIp, port, pin)
        }, "LanMirror-ViewerNet").apply { start() }
    }

    private fun runClientSession(hostIp: String, port: Int, pin: String) {
        var disconnectReason: String? = null
        try {
            val socket = Socket()
            clientSocket = socket
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(hostIp, port), 5_000)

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
                return
            }

            // Auth passed -> enter full-screen mirroring
            isConnecting.set(false)
            isConnected.set(true)
            runOnUiThread {
                lanDiscovery.stopDiscovery()
                enterStreamingMode()
            }

            // Step 2: Receive video config & frames
            while (isConnected.get() && !socket.isClosed) {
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
                            binding.surfaceView.setAspectRatio(cfg.width, cfg.height)
                        }
                        if (surfaceToUse != null && surfaceToUse.isValid) {
                            decoder.configure(cfg.width, cfg.height, cfg.csd, surfaceToUse)
                        }
                    }

                    Protocol.TYPE_VIDEO_FRAME -> {
                        decoder.decodeFrame(packet.payload)
                    }
                }
            }
        } catch (e: IOException) {
            if (isConnected.get() || isConnecting.get()) {
                disconnectReason = getString(
                    R.string.viewer_err_disconnected,
                    e.message ?: "Connection lost"
                )
            }
        } catch (e: Exception) {
            if (isConnected.get() || isConnecting.get()) {
                disconnectReason = getString(
                    R.string.viewer_err_disconnected,
                    e.message ?: "Stream error"
                )
            }
        } finally {
            cleanupConnection(disconnectReason)
        }
    }

    private fun sendTouchEvent(action: Byte, normX: Float, normY: Float) {
        val writer = packetWriter ?: return
        val executor = sendExecutor ?: return
        val payload = Protocol.encodeTouchEvent(action, normX, normY)
        executor.execute {
            try {
                writer.writePacket(Protocol.TYPE_TOUCH_EVENT, payload)
            } catch (_: IOException) {
            }
        }
    }

    private fun sendGlobalAction(action: Byte) {
        val writer = packetWriter ?: return
        val executor = sendExecutor ?: return
        val payload = Protocol.encodeGlobalAction(action)
        executor.execute {
            try {
                writer.writePacket(Protocol.TYPE_GLOBAL_ACTION, payload)
            } catch (_: IOException) {
            }
        }
    }

    private fun disconnect(reason: String?) {
        isConnected.set(false)
        isConnecting.set(false)
        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        cleanupConnection(reason)
    }

    private fun cleanupConnection(reason: String?) {
        isConnected.set(false)
        isConnecting.set(false)
        packetWriter = null
        synchronized(decoderConfigLock) {
            pendingConfig = null
        }
        decoder.stop()

        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        clientSocket = null

        sendExecutor?.shutdownNow()
        sendExecutor = null

        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                exitStreamingMode()
                binding.btnConnect.isEnabled = true
                if (!reason.isNullOrBlank()) {
                    showStatus(reason)
                }
                startHostDiscovery()
            }
        }
    }

    private fun enterStreamingMode() {
        currentFocus?.let { focused ->
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(focused.windowToken, 0)
        }
        binding.setupContainer.visibility = View.GONE
        binding.streamContainer.visibility = View.VISIBLE
        binding.toolbarActions.visibility = View.GONE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitStreamingMode() {
        binding.streamContainer.visibility = View.GONE
        binding.setupContainer.visibility = View.VISIBLE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun showStatus(message: String) {
        binding.tvViewerStatus.visibility = View.VISIBLE
        binding.tvViewerStatus.text = message
    }
}
