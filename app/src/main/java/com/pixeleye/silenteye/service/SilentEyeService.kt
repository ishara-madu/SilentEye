package com.pixeleye.silenteye.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.pixeleye.silenteye.R
import com.pixeleye.silenteye.camera.Camera2HardwareController
import com.pixeleye.silenteye.model.CommandResult
import com.pixeleye.silenteye.model.RemoteCommand
import com.pixeleye.silenteye.model.RemoteProtocol
import com.pixeleye.silenteye.model.SilentEyeState
import com.pixeleye.silenteye.model.SilentEyeStateStore
import com.pixeleye.silenteye.server.RustServerBridge
import com.pixeleye.silenteye.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Foreground service hosting the zero-lag Camera2 hardware H.264 pipeline and the
 * embedded Rust (Tokio + Axum) HTTP/WebSocket + fMP4 server.
 */
class SilentEyeService : LifecycleService() {

    private lateinit var cameraController: Camera2HardwareController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var stateSyncJob: Job? = null
    private var telemetryJob: Job? = null
    private var previousInterruptionFilter: Int? = null
    private var isStarted = false
    private var isStopping = false

    private val rustCallback = object : RustServerBridge.NativeCallback {
        override fun onRemoteCommand(jsonCommand: String): String {
            val parsed = RemoteProtocol.parseCommand(jsonCommand)
            if (parsed.isFailure) {
                val err = parsed.exceptionOrNull()?.message ?: "Invalid command"
                return RemoteProtocol.encodeCommandResponse(false, "UNKNOWN", err)
            }
            val cmd = parsed.getOrThrow()
            val result = runBlocking { handleRemoteCommand(cmd) }
            return RemoteProtocol.encodeCommandResponse(
                ok = result.ok,
                command = cmd::class.simpleName.orEmpty(),
                message = result.message
            )
        }

        override fun onViewerCountChanged(viewerCount: Int) {
            RustServerBridge.updateViewerCount(viewerCount)
        }

        override fun onRequestKeyFrame() {
            cameraController.requestWebKeyFrame()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        cameraController = Camera2HardwareController(this)

        updateLocalIpAddress(NetworkUtils.getLocalWifiIpAddress(this))
        networkCallback = NetworkUtils.registerWifiIpObserver(this) { ip ->
            updateLocalIpAddress(ip)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        if (intent?.action == ACTION_STOP) {
            stopServiceGracefully()
            return START_NOT_STICKY
        }

        val hasCameraPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasCameraPermission) {
            Log.e(TAG, "Cannot start SilentEyeService without CAMERA permission")
            SilentEyeStateStore.update { it.copy(lastError = "Camera permission is required") }
            stopSelf()
            return START_NOT_STICKY
        }

        promoteToForeground()

        if (!isStarted) {
            isStarted = true
            isStopping = false
            acquirePowerAndWifiLocks()
            enableDndIfPermitted()
            updateLocalIpAddress(NetworkUtils.getLocalWifiIpAddress(this))
            startRustServerAndCamera()
            observeStateChanges()
            startTelemetryLoop()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        stateSyncJob?.cancel()
        telemetryJob?.cancel()
        NetworkUtils.unregisterNetworkObserver(this, networkCallback)
        networkCallback = null

        RustServerBridge.stopServer()
        cameraController.release()
        restoreDndIfChanged()
        releasePowerAndWifiLocks()

        val currentIp = NetworkUtils.getLocalWifiIpAddress(this) ?: "0.0.0.0"
        SilentEyeStateStore.resetToIdle(ipAddress = currentIp, port = SERVER_PORT)
        isStarted = false
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        var serviceType = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasMicPermission) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }

        val notification = buildNotification(SilentEyeStateStore.state.value)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun startRustServerAndCamera() {
        lifecycleScope.launch {
            val (html, logoBytes) = withContext(Dispatchers.IO) {
                val htmlText = assets.open("web/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val logo = runCatching { assets.open("web/logo.png").use { it.readBytes() } }
                    .getOrDefault(ByteArray(0))
                htmlText to logo
            }
            val started = withContext(Dispatchers.IO) {
                RustServerBridge.startServer(SERVER_PORT, html, logoBytes, rustCallback)
            }
            if (!started) {
                Log.e(TAG, "Failed to start Rust HTTP/WebSocket server")
            } else {
                SilentEyeStateStore.update { it.copy(serverRunning = true) }
            }

            val result = withContext(Dispatchers.Default) {
                cameraController.start()
            }
            if (!result.ok) {
                Log.e(TAG, "Camera startup failed: ${result.message}")
            }
        }
    }

    private suspend fun handleRemoteCommand(command: RemoteCommand): CommandResult {
        return when (command) {
            is RemoteCommand.StartRecord -> cameraController.startRecording()
            is RemoteCommand.StopRecord -> cameraController.stopRecording()
            is RemoteCommand.SwitchCamera -> cameraController.switchCamera()
            is RemoteCommand.SetCamera -> cameraController.setCamera(command.facing)
            is RemoteCommand.SetZoom -> cameraController.setZoom(command.zoomRatio)
            is RemoteCommand.SetRecordConfig -> cameraController.setRecordConfig(command.resolution, command.fps)
            is RemoteCommand.SetPreviewQuality -> cameraController.setPreviewQuality(command.quality)
            is RemoteCommand.SetNightMode -> cameraController.setNightMode(command.enabled)
            is RemoteCommand.SetIso -> cameraController.setIso(command.iso)
            is RemoteCommand.SetAutoFocus -> cameraController.setAutoFocus(command.enabled)
            is RemoteCommand.SetCameraPower -> cameraController.setCameraPower(command.enabled)
            is RemoteCommand.SetScreenBrightness -> applySystemBrightness(command.brightness)
            is RemoteCommand.SetAudioEnabled -> cameraController.setAudioEnabled(command.enabled)
            is RemoteCommand.SetLiveAudioEnabled -> cameraController.setLiveAudioEnabled(command.enabled)
            is RemoteCommand.SetEv -> cameraController.setEv(command.ev)
            is RemoteCommand.SetStabilization -> cameraController.setStabilization(command.enabled)
            is RemoteCommand.FocusAt -> cameraController.focusAt(command.x, command.y)
            is RemoteCommand.Ping -> CommandResult(true, "PONG")
        }
    }

    private fun stopServiceGracefully() {
        if (isStopping) return
        isStopping = true
        telemetryJob?.cancel()
        lifecycleScope.launch {
            withContext(NonCancellable) {
                withContext(Dispatchers.Default) {
                    cameraController.stop()
                }
                withContext(Dispatchers.IO) {
                    RustServerBridge.stopServer()
                }
                restoreDndIfChanged()
                releasePowerAndWifiLocks()
                val ip = NetworkUtils.getLocalWifiIpAddress(this@SilentEyeService) ?: "0.0.0.0"
                SilentEyeStateStore.resetToIdle(ipAddress = ip, port = SERVER_PORT)
                ServiceCompat.stopForeground(this@SilentEyeService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun observeStateChanges() {
        stateSyncJob?.cancel()
        stateSyncJob = lifecycleScope.launch {
            SilentEyeStateStore.state.collect { state ->
                RustServerBridge.updateState(state, RemoteProtocol::encodeState)
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = lifecycleScope.launch(Dispatchers.IO) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            while (isActive) {
                val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
                val tempC = tempTenths / 10f

                val freeGb = runCatching {
                    val stat = StatFs(Environment.getDataDirectory().path)
                    stat.availableBytes / (1024f * 1024f * 1024f)
                }.getOrDefault(0f)

                @Suppress("DEPRECATION")
                val rssi = runCatching { wm?.connectionInfo?.rssi ?: 0 }.getOrDefault(0)

                val sysBrightness = runCatching {
                    val raw = Settings.System.getInt(
                        contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS,
                        102
                    )
                    ((raw.coerceIn(0, 255) * 100) / 255).coerceIn(0, 100)
                }.getOrDefault(40)

                SilentEyeStateStore.update {
                    it.copy(
                        batteryPercent = pct,
                        isCharging = charging,
                        temperatureC = (tempC * 10f).toInt() / 10f,
                        freeStorageGb = (freeGb * 10f).toInt() / 10f,
                        wifiRssiDbm = rssi,
                        screenBrightness = sysBrightness
                    )
                }
                delay(3_000L)
            }
        }
    }

    private fun applySystemBrightness(percent: Int): CommandResult {
        val clamped = percent.coerceIn(0, 100)
        if (!Settings.System.canWrite(this)) {
            return CommandResult(false, "Modify system settings permission required")
        }
        val sysValue = if (clamped == 0) 0 else ((clamped * 255) / 100).coerceIn(1, 255)
        return runCatching {
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                sysValue
            )
            SilentEyeStateStore.update { it.copy(screenBrightness = clamped, lastError = null) }
            CommandResult(true, "Phone system brightness: $clamped%")
        }.getOrElse { e ->
            Log.w(TAG, "Failed to update system brightness", e)
            CommandResult(false, "Failed to update system brightness")
        }
    }

    private fun enableDndIfPermitted() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.isNotificationPolicyAccessGranted) return
        runCatching {
            previousInterruptionFilter = nm.currentInterruptionFilter
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        }.onFailure { Log.w(TAG, "Failed to enable Do Not Disturb", it) }
    }

    private fun restoreDndIfChanged() {
        val prev = previousInterruptionFilter ?: return
        previousInterruptionFilter = null
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.isNotificationPolicyAccessGranted) return
        runCatching {
            nm.setInterruptionFilter(prev)
        }.onFailure { Log.w(TAG, "Failed to restore Do Not Disturb", it) }
    }

    private fun updateLocalIpAddress(ip: String?) {
        val resolved = ip ?: "0.0.0.0"
        SilentEyeStateStore.update { it.copy(ipAddress = resolved, port = SERVER_PORT) }
    }

    private fun acquirePowerAndWifiLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SilentEye::CameraServerWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                "SilentEye::WifiLock"
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releasePowerAndWifiLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null

        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun buildNotification(state: SilentEyeState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_battery_notification)
            .setContentTitle(getString(R.string.notification_decoy_title))
            .setContentText(getString(R.string.notification_decoy_text))
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val TAG = "SilentEyeService"
        const val ACTION_START = "com.pixeleye.silenteye.action.START"
        const val ACTION_STOP = "com.pixeleye.silenteye.action.STOP"
        const val SERVER_PORT = 8080
        private const val CHANNEL_ID = "silent_eye_camera_server"
        private const val NOTIFICATION_ID = 1001
    }
}
