package com.pixeleye.silenteye.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.pixeleye.silenteye.R
import com.pixeleye.silenteye.model.ServerStatus
import com.pixeleye.silenteye.model.SilentEyeState
import com.pixeleye.silenteye.model.SilentEyeStateStore
import com.pixeleye.silenteye.service.NetworkUtils
import com.pixeleye.silenteye.service.SilentEyeService
import kotlinx.coroutines.launch

/**
 * Minimal phone UI displaying only a color indicator dot, the local URL, and a Start/Stop button.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: View
    private lateinit var statusDot: View
    private lateinit var addressText: TextView
    private lateinit var toggleServerButton: MaterialButton
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var askedWriteSettings = false
    private var askedDndPolicy = false
    private var pendingStartAfterSettings = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            hasPermission(Manifest.permission.CAMERA)

        if (cameraGranted) {
            checkSpecialPermissionsAndStart()
        } else {
            Toast.makeText(
                this,
                getString(R.string.permission_camera_required),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        statusDot = findViewById(R.id.statusDot)
        addressText = findViewById(R.id.addressText)
        toggleServerButton = findViewById(R.id.toggleServerButton)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        refreshWifiIp()
        networkCallback = NetworkUtils.registerWifiIpObserver(this) { ip ->
            runOnUiThread {
                SilentEyeStateStore.update {
                    it.copy(ipAddress = ip ?: "0.0.0.0", port = SilentEyeService.SERVER_PORT)
                }
            }
        }

        toggleServerButton.setOnClickListener {
            val running = SilentEyeStateStore.state.value.serverRunning
            if (!running) {
                requestPermissionsAndStart()
            } else {
                stopSilentEyeService()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SilentEyeStateStore.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshWifiIp()
        if (pendingStartAfterSettings) {
            pendingStartAfterSettings = false
            checkSpecialPermissionsAndStart()
        }
    }

    override fun onDestroy() {
        NetworkUtils.unregisterNetworkObserver(this, networkCallback)
        networkCallback = null
        super.onDestroy()
    }

    private fun refreshWifiIp() {
        val ip = NetworkUtils.getLocalWifiIpAddress(this) ?: "0.0.0.0"
        SilentEyeStateStore.update {
            it.copy(ipAddress = ip, port = SilentEyeService.SERVER_PORT)
        }
    }

    private fun requestPermissionsAndStart() {
        val requiredPermissions = buildList {
            if (!hasPermission(Manifest.permission.CAMERA)) {
                add(Manifest.permission.CAMERA)
            }
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }

        if (requiredPermissions.isEmpty()) {
            checkSpecialPermissionsAndStart()
            return
        }

        val askedBefore = getPreferences(MODE_PRIVATE).getBoolean(KEY_ASKED_PERMS, false)
        if (hasPermission(Manifest.permission.CAMERA) && askedBefore) {
            checkSpecialPermissionsAndStart()
            return
        }

        getPreferences(MODE_PRIVATE).edit().putBoolean(KEY_ASKED_PERMS, true).apply()
        permissionLauncher.launch(requiredPermissions.toTypedArray())
    }

    private fun checkSpecialPermissionsAndStart() {
        if (!Settings.System.canWrite(this) && !askedWriteSettings) {
            askedWriteSettings = true
            pendingStartAfterSettings = true
            Toast.makeText(
                this,
                "Allow 'Modify system settings' for phone-wide brightness control",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
            return
        }

        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && !nm.isNotificationPolicyAccessGranted && !askedDndPolicy) {
            askedDndPolicy = true
            pendingStartAfterSettings = true
            Toast.makeText(
                this,
                "Allow Do Not Disturb access to keep screen off when notifications arrive",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return
        }

        startSilentEyeService()
    }

    private fun startSilentEyeService() {
        val intent = Intent(this, SilentEyeService::class.java).apply {
            action = SilentEyeService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopSilentEyeService() {
        val intent = Intent(this, SilentEyeService::class.java).apply {
            action = SilentEyeService.ACTION_STOP
        }
        startService(intent)
    }

    private fun renderState(state: SilentEyeState) {
        val isRunning = state.serverRunning

        val dotColorRes = when (state.status) {
            ServerStatus.IDLE -> R.color.status_idle
            ServerStatus.STREAMING -> R.color.status_streaming
            ServerStatus.RECORDING -> R.color.status_recording
        }

        statusDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, dotColorRes)
        )

        val hasViewer = isRunning && state.activeViewers > 0
        addressText.visibility = if (hasViewer) View.GONE else View.VISIBLE
        addressText.text = if (state.ipAddress != "0.0.0.0") {
            "http://${state.ipAddress}:${state.port}"
        } else {
            getString(R.string.wifi_unavailable)
        }

        toggleServerButton.setText(
            if (!isRunning) R.string.action_start else R.string.action_stop
        )
        toggleServerButton.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (!isRunning) R.color.accent_start else R.color.accent_stop
            )
        )
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val KEY_ASKED_PERMS = "asked_perms"
    }
}
