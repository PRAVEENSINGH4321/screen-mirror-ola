package com.local.lanmirror.host

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.local.lanmirror.R
import com.local.lanmirror.databinding.ActivityHostBinding
import com.local.lanmirror.input.RemoteControlAccessibilityService
import com.local.lanmirror.network.LanDiscovery
import kotlinx.coroutines.launch
import java.security.SecureRandom

class HostActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHostBinding
    private var generatedPin: String = generatePin()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        launchScreenCapturePrompt()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenShareService.EXTRA_PIN, generatedPin)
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

        binding.btnBack.setOnClickListener { finish() }

        binding.btnStartShare.setOnClickListener {
            generatedPin = generatePin()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                launchScreenCapturePrompt()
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
        refreshTouchStatus()
        renderSessionState(ScreenShareService.state.value)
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

        val activePin = if (session.isRunning && session.pin.isNotEmpty()) {
            session.pin
        } else {
            generatedPin
        }
        binding.tvSessionPin.text = activePin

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
        val enabled = RemoteControlAccessibilityService.isEnabled()
        binding.tvTouchStatus.text = getString(
            if (enabled) R.string.host_touch_enabled else R.string.host_touch_disabled
        )
        binding.tvTouchStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (enabled) R.color.accent_host else R.color.text_secondary
            )
        )
    }

    private fun generatePin(): String {
        val num = 1000 + SecureRandom().nextInt(9000)
        return num.toString()
    }
}
