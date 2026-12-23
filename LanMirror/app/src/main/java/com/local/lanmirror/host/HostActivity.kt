package com.local.lanmirror.host

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.local.lanmirror.R
import com.local.lanmirror.databinding.ActivityHostBinding
import com.local.lanmirror.input.InputBridgeProvider
import com.local.lanmirror.input.RemoteControlAccessibilityService
import com.local.lanmirror.network.LanDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

class HostActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "lanmirror_prefs"
        private const val KEY_USE_FIXED_PIN = "host_use_fixed_pin"
        private const val KEY_FIXED_PIN = "host_fixed_pin"
        private const val KEY_FORCE_LANDSCAPE = "host_force_landscape"
        private const val KEY_DIM_SCREEN = "host_dim_screen"
        private const val KEY_SHOW_FLOATING_BUBBLE = "host_show_floating_bubble"
        private const val KEY_SHOW_REMOTE_TOUCHES = "host_show_remote_touches"
        private const val KEY_SHARE_AUDIO = "host_share_audio"
        private const val KEY_QUALITY_PRESET = "host_quality_preset"
        private const val QUALITY_SMOOTH = 0
        private const val QUALITY_BALANCED = 1
        private const val QUALITY_CRISP = 2
        private const val DEFAULT_FIXED_PIN = "1234"
    }

    private lateinit var binding: ActivityHostBinding
    private var useFixedPin = true
    private var fixedPin = DEFAULT_FIXED_PIN
    private var activeSessionPin = DEFAULT_FIXED_PIN
    private var forceLandscape = false
    private var dimScreen = false
    private var showFloatingBubble = true
    private var showRemoteTouches = false
    private var shareAudio = true
    private var qualityPreset = QUALITY_BALANCED

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        requestAudioPermissionThenCapture()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        launchScreenCapturePrompt()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val (shortEdge, bitrate) = resolveQualityParams()
            val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenShareService.EXTRA_PIN, activeSessionPin)
                putExtra(ScreenShareService.EXTRA_FORCE_LANDSCAPE, forceLandscape)
                putExtra(ScreenShareService.EXTRA_DIM_SCREEN, dimScreen)
                putExtra(ScreenShareService.EXTRA_SHOW_FLOATING_BUBBLE, showFloatingBubble)
                putExtra(ScreenShareService.EXTRA_SHOW_REMOTE_TOUCHES, showRemoteTouches)
                putExtra(ScreenShareService.EXTRA_SHARE_AUDIO, shareAudio)
                putExtra(ScreenShareService.EXTRA_QUALITY_SHORT_EDGE, shortEdge)
                putExtra(ScreenShareService.EXTRA_QUALITY_BITRATE, bitrate)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHostBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadPreferences()
        setupPinControls()
        setupQualityControls()
        setupDisplayControls()

        binding.btnBack.setOnClickListener { finish() }

        binding.btnStartShare.setOnClickListener {
            activeSessionPin = resolveSessionPinForStart()
            binding.tvSessionPin.text = activeSessionPin

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                requestAudioPermissionThenCapture()
            }
        }

        binding.btnStopShare.setOnClickListener {
            val stopIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_STOP
            }
            startService(stopIntent)
        }

        binding.btnEnableTouch.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnBatteryOptimization.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ScreenShareService.state.collect { session ->
                    renderSessionState(session)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshOverlayPermissionButton()
        refreshTouchStatus()
        refreshBatteryStatus()
        renderSessionState(ScreenShareService.state.value)
        if (ScreenShareService.state.value.isRunning &&
            (forceLandscape || dimScreen || showFloatingBubble || showRemoteTouches) &&
            Settings.canDrawOverlays(this)
        ) {
            sendLiveDisplayOptions()
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        useFixedPin = prefs.getBoolean(KEY_USE_FIXED_PIN, true)
        fixedPin = prefs.getString(KEY_FIXED_PIN, DEFAULT_FIXED_PIN)
            ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
            ?: DEFAULT_FIXED_PIN
        activeSessionPin = if (useFixedPin) fixedPin else generatePin()
        forceLandscape = prefs.getBoolean(KEY_FORCE_LANDSCAPE, false)
        dimScreen = prefs.getBoolean(KEY_DIM_SCREEN, false)
        showFloatingBubble = prefs.getBoolean(KEY_SHOW_FLOATING_BUBBLE, true)
        showRemoteTouches = prefs.getBoolean(KEY_SHOW_REMOTE_TOUCHES, false)
        shareAudio = prefs.getBoolean(KEY_SHARE_AUDIO, true)
        qualityPreset = prefs.getInt(KEY_QUALITY_PRESET, QUALITY_BALANCED)
            .coerceIn(QUALITY_SMOOTH, QUALITY_CRISP)
    }

    private fun setupQualityControls() {
        when (qualityPreset) {
            QUALITY_SMOOTH -> binding.rbQualitySmooth.isChecked = true
            QUALITY_CRISP -> binding.rbQualityCrisp.isChecked = true
            else -> binding.rbQualityBalanced.isChecked = true
        }
        binding.rgQualityPreset.setOnCheckedChangeListener { _, checkedId ->
            qualityPreset = when (checkedId) {
                R.id.rbQualitySmooth -> QUALITY_SMOOTH
                R.id.rbQualityCrisp -> QUALITY_CRISP
                else -> QUALITY_BALANCED
            }
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_QUALITY_PRESET, qualityPreset)
                .apply()
        }
    }

    private fun resolveQualityParams(): Pair<Int, Int> {
        return when (qualityPreset) {
            QUALITY_SMOOTH -> 540 to 1_500_000
            QUALITY_CRISP -> 720 to 5_000_000
            else -> 720 to 3_000_000
        }
    }

    private fun setupDisplayControls() {
        binding.cbForceLandscape.isChecked = forceLandscape
        binding.cbDimScreen.isChecked = dimScreen
        binding.cbFloatingBubble.isChecked = showFloatingBubble
        binding.cbShowRemoteTouches.isChecked = showRemoteTouches
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            binding.cbShareAudio.visibility = View.VISIBLE
            binding.cbShareAudio.isChecked = shareAudio
            binding.cbShareAudio.setOnCheckedChangeListener { _, isChecked ->
                shareAudio = isChecked
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SHARE_AUDIO, shareAudio)
                    .apply()
            }
        } else {
            shareAudio = false
            binding.cbShareAudio.visibility = View.GONE
        }
        refreshOverlayPermissionButton()

        binding.cbForceLandscape.setOnCheckedChangeListener { _, isChecked ->
            forceLandscape = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FORCE_LANDSCAPE, forceLandscape)
                .apply()

            refreshOverlayPermissionButton()
            if (isChecked && !Settings.canDrawOverlays(this)) {
                openOverlayPermissionSettings()
            } else if (ScreenShareService.state.value.isRunning) {
                sendLiveDisplayOptions()
            }
        }

        binding.cbDimScreen.setOnCheckedChangeListener { _, isChecked ->
            dimScreen = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DIM_SCREEN, dimScreen)
                .apply()

            refreshOverlayPermissionButton()
            if (isChecked && !Settings.canDrawOverlays(this)) {
                openOverlayPermissionSettings()
            } else if (ScreenShareService.state.value.isRunning) {
                sendLiveDisplayOptions()
            }
            applyLocalBrightnessFallback(ScreenShareService.state.value.isRunning && dimScreen)
        }

        binding.cbFloatingBubble.setOnCheckedChangeListener { _, isChecked ->
            showFloatingBubble = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SHOW_FLOATING_BUBBLE, showFloatingBubble)
                .apply()

            refreshOverlayPermissionButton()
            if (isChecked && !Settings.canDrawOverlays(this)) {
                openOverlayPermissionSettings()
            } else if (ScreenShareService.state.value.isRunning) {
                sendLiveDisplayOptions()
            }
        }

        binding.cbShowRemoteTouches.setOnCheckedChangeListener { _, isChecked ->
            showRemoteTouches = isChecked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SHOW_REMOTE_TOUCHES, showRemoteTouches)
                .apply()

            refreshOverlayPermissionButton()
            if (isChecked && !Settings.canDrawOverlays(this)) {
                openOverlayPermissionSettings()
            } else if (ScreenShareService.state.value.isRunning) {
                sendLiveDisplayOptions()
            }
        }

        binding.btnOverlayPermission.setOnClickListener {
            openOverlayPermissionSettings()
        }
    }

    private fun openOverlayPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun refreshOverlayPermissionButton() {
        val needsPermission = (forceLandscape || dimScreen || showFloatingBubble || showRemoteTouches) &&
            !Settings.canDrawOverlays(this)
        binding.btnOverlayPermission.visibility = if (needsPermission) View.VISIBLE else View.GONE
    }

    private fun sendLiveDisplayOptions() {
        val intent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_SET_ORIENTATION
            putExtra(ScreenShareService.EXTRA_FORCE_LANDSCAPE, forceLandscape)
            putExtra(ScreenShareService.EXTRA_DIM_SCREEN, dimScreen)
            putExtra(ScreenShareService.EXTRA_SHOW_FLOATING_BUBBLE, showFloatingBubble)
            putExtra(ScreenShareService.EXTRA_SHOW_REMOTE_TOUCHES, showRemoteTouches)
        }
        startService(intent)
    }

    private fun applyLocalBrightnessFallback(dim: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (dim) {
            0.01f
        } else {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = lp
    }

    private fun setupPinControls() {
        binding.etFixedPin.setText(fixedPin)
        if (useFixedPin) {
            binding.rbPinFixed.isChecked = true
            binding.layoutFixedPinEdit.visibility = View.VISIBLE
        } else {
            binding.rbPinRandom.isChecked = true
            binding.layoutFixedPinEdit.visibility = View.GONE
        }

        binding.rgPinMode.setOnCheckedChangeListener { _, checkedId ->
            useFixedPin = checkedId == R.id.rbPinFixed
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USE_FIXED_PIN, useFixedPin)
                .apply()

            binding.layoutFixedPinEdit.visibility = if (useFixedPin) View.VISIBLE else View.GONE
            if (!ScreenShareService.state.value.isRunning) {
                activeSessionPin = if (useFixedPin) fixedPin else generatePin()
                binding.tvSessionPin.text = activeSessionPin
            }
        }

        binding.btnSaveFixedPin.setOnClickListener {
            val entered = binding.etFixedPin.text?.toString()?.trim().orEmpty()
            if (entered.length != 4 || !entered.all(Char::isDigit)) {
                Toast.makeText(this, getString(R.string.host_pin_invalid), Toast.LENGTH_SHORT).show()
                binding.etFixedPin.requestFocus()
                return@setOnClickListener
            }
            fixedPin = entered
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_USE_FIXED_PIN, true)
                .putString(KEY_FIXED_PIN, fixedPin)
                .apply()
            useFixedPin = true
            binding.rbPinFixed.isChecked = true
            if (!ScreenShareService.state.value.isRunning) {
                activeSessionPin = fixedPin
                binding.tvSessionPin.text = activeSessionPin
            }
            Toast.makeText(this, getString(R.string.host_pin_saved), Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveSessionPinForStart(): String {
        if (useFixedPin) {
            val typed = binding.etFixedPin.text?.toString()?.trim().orEmpty()
            if (typed.length == 4 && typed.all(Char::isDigit)) {
                fixedPin = typed
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_FIXED_PIN, fixedPin)
                    .apply()
            }
            return fixedPin
        }
        return generatePin()
    }

    private fun requestAudioPermissionThenCapture() {
        if (shareAudio &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchScreenCapturePrompt()
        }
    }

    private fun launchScreenCapturePrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun renderSessionState(session: HostSessionState) {
        val ips = if (session.isRunning && session.localIps.isNotEmpty()) {
            session.localIps
        } else {
            LanDiscovery.getLocalIpAddresses()
        }
        binding.tvHostIp.text = if (ips.isNotEmpty()) {
            ips.joinToString("\n")
        } else {
            "Enable Wi-Fi or Hotspot"
        }

        val displayPin = if (session.isRunning && session.pin.isNotEmpty()) {
            session.pin
        } else {
            activeSessionPin
        }
        binding.tvSessionPin.text = displayPin

        binding.layoutPinOptions.visibility = if (session.isRunning) View.GONE else View.VISIBLE
        binding.cardQualityPreset.visibility = if (session.isRunning) View.GONE else View.VISIBLE
        applyLocalBrightnessFallback(session.isRunning && dimScreen)

        when {
            session.errorMessage != null -> {
                binding.tvStatus.text = session.errorMessage
            }
            session.isRunning && session.connectedViewerIp != null -> {
                binding.tvStatus.text = getString(
                    R.string.host_status_streaming,
                    session.connectedViewerIp
                )
            }
            session.isRunning -> {
                binding.tvStatus.text = getString(R.string.host_status_waiting)
            }
            else -> {
                binding.tvStatus.text = getString(R.string.host_status_idle)
            }
        }

        binding.btnStartShare.visibility = if (session.isRunning) View.GONE else View.VISIBLE
        binding.btnStopShare.visibility = if (session.isRunning) View.VISIBLE else View.GONE
    }

    private fun refreshTouchStatus() {
        lifecycleScope.launch {
            val (settingOn, active) = withContext(Dispatchers.IO) {
                val enabledInSettings = RemoteControlAccessibilityService.isSettingEnabled(this@HostActivity)
                val alive = if (enabledInSettings) {
                    InputBridgeProvider.isServiceActive(this@HostActivity)
                } else {
                    false
                }
                enabledInSettings to alive
            }

            when {
                active -> {
                    binding.tvTouchStatus.text = getString(R.string.host_touch_enabled)
                    binding.tvTouchStatus.setTextColor(
                        ContextCompat.getColor(this@HostActivity, R.color.accent_host)
                    )
                }
                settingOn -> {
                    binding.tvTouchStatus.text = getString(R.string.host_touch_malfunctioning)
                    binding.tvTouchStatus.setTextColor(
                        ContextCompat.getColor(this@HostActivity, R.color.accent_danger)
                    )
                }
                else -> {
                    binding.tvTouchStatus.text = getString(R.string.host_touch_disabled)
                    binding.tvTouchStatus.setTextColor(
                        ContextCompat.getColor(this@HostActivity, R.color.text_secondary)
                    )
                }
            }
        }
    }

    private fun refreshBatteryStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        binding.btnBatteryOptimization.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    private fun generatePin(): String {
        val num = 1000 + SecureRandom().nextInt(9000)
        return num.toString()
    }
}
