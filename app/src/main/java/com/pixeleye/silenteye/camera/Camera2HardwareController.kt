package com.pixeleye.silenteye.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import com.pixeleye.silenteye.model.CameraFacing
import com.pixeleye.silenteye.model.CommandResult
import com.pixeleye.silenteye.model.PreviewQuality
import com.pixeleye.silenteye.model.ServerStatus
import com.pixeleye.silenteye.model.SilentEyeStateStore
import com.pixeleye.silenteye.model.StreamResolution
import com.pixeleye.silenteye.server.RustServerBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Zero-lag hardware Camera2 + MediaCodec H.264 + MediaMuxer controller.
 *
 * - Default mode uses a SINGLE hardware H.264 encoder feeding both MP4 recording (when active)
 *   and the Rust fMP4/WebSocket stream simultaneously (0% CPU pixel processing).
 * - Optional independent laptop preview quality (`480p`, `360p`, or Rust `Eco Keyframes`).
 * - Supports up to 60 FPS (when supported by sensor), live zoom, front/back switch, and tap-to-focus.
 */
class Camera2HardwareController(context: Context) {

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mutex = Mutex()

    private val cameraThread = HandlerThread("SilentEyeCamera2").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var repeatingBuilder: CaptureRequest.Builder? = null
    private var activeCameraId: String? = null
    private var activeCharacteristics: CameraCharacteristics? = null

    private var mainEncoder: EncoderPipeline? = null
    private var previewEncoder: EncoderPipeline? = null
    private var currentMainSize: Size = Size(1280, 720)
    private var currentFpsRange: Range<Int> = Range(30, 30)
    private var currentActualFps: Int = 30
    private var currentSingleEncode: Boolean = true

    private var currentFacing: CameraFacing = CameraFacing.BACK
    private var currentRecordResolution: StreamResolution = StreamResolution.MEDIUM
    private var currentRecordFps: Int = 30
    private var currentPreviewQuality: PreviewQuality = PreviewQuality.DIRECT
    private var currentZoomRatio: Float = 1.0f
    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 1.0f
    private var nightModeEnabled: Boolean = false
    private var currentIso: Int = 0
    private var minIso: Int = 50
    private var maxIso: Int = 6400
    private var evCompensation: Float = 0.0f
    private var autoFocusEnabled: Boolean = true
    private var stabilizationEnabled: Boolean = true
    @Volatile
    private var audioDesired: Boolean = true
    @Volatile
    private var liveAudioDesired: Boolean = false
    @Volatile
    private var lastExposureTimeNs: Long = 16_666_666L
    @Volatile
    private var lastFocusDistance: Float = 0.0f
    private var sensorOrientation: Int = 90
    private var supportedFpsList: List<Int> = listOf(15, 24, 30)
    private var supportsHighSpeed60: Boolean = false

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exp ->
                if (exp > 0L) lastExposureTimeNs = exp
            }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { dist ->
                if (dist >= 0f) lastFocusDistance = dist
            }
        }
    }

    // Active MP4 recording state
    private val muxerLock = Any()
    private var isRecordingActive = AtomicBoolean(false)
    private var mediaMuxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var waitingForFirstKeyframe = true
    private var firstVideoPtsUs = -1L
    private var lastWrittenVideoPtsUs = -1L
    private var recordingUri: Uri? = null
    private var recordingPfd: ParcelFileDescriptor? = null
    private var recordingFileName: String? = null
    private var audioRecorderPipeline: AudioRecorderPipeline? = null

    suspend fun start(): CommandResult = mutex.withLock {
        restartCameraPipelineLocked()
    }

    suspend fun stop() = mutex.withLock {
        liveAudioDesired = false
        stopRecordingLocked()
        audioRecorderPipeline?.stop()
        audioRecorderPipeline = null
        closeCameraAndEncodersLocked()
        RustServerBridge.configureStream(1280, 720, 30, ecoKeyframesOnly = false, resetStream = true)
    }

    suspend fun setCameraPower(enabled: Boolean): CommandResult = mutex.withLock {
        if (enabled) {
            if (cameraDevice != null) {
                return@withLock CommandResult(true, "Camera is already ON")
            }
            restartCameraPipelineLocked()
        } else {
            liveAudioDesired = false
            stopRecordingLocked()
            audioRecorderPipeline?.stop()
            audioRecorderPipeline = null
            closeCameraAndEncodersLocked()
            RustServerBridge.configureStream(1280, 720, 30, ecoKeyframesOnly = false, resetStream = true)
            SilentEyeStateStore.update {
                it.copy(
                    status = ServerStatus.IDLE,
                    recordingStartedAtMs = null,
                    lastError = null
                )
            }
            CommandResult(true, "Camera turned OFF (server still active)")
        }
    }

    fun requestWebKeyFrame() {
        (previewEncoder ?: mainEncoder)?.requestKeyFrame()
    }

    fun release() {
        sessionExecutor.shutdown()
        cameraThread.quitSafely()
    }

    suspend fun startRecording(): CommandResult = mutex.withLock {
        if (isRecordingActive.get()) {
            return@withLock CommandResult(false, "Recording is already active")
        }
        if (cameraDevice == null) {
            return@withLock CommandResult(false, "Camera pipeline is not active")
        }

        // If user chose a separate 480p/360p preview quality while idle and record FPS <= 30,
        // upgrade pipeline to record-res main encoder + low-BW hardware preview encoder.
        val needsDualForRecording =
            (currentPreviewQuality == PreviewQuality.MEDIUM_480P || currentPreviewQuality == PreviewQuality.LOW_360P) &&
                currentRecordFps <= 30 &&
                currentSingleEncode &&
                (currentMainSize.width != currentRecordResolution.width ||
                    currentMainSize.height != currentRecordResolution.height)

        if (needsDualForRecording) {
            val rebind = restartCameraPipelineLocked(recordingIntent = true)
            if (!rebind.ok) {
                return@withLock rebind
            }
        }

        val mainPipe = mainEncoder
            ?: return@withLock CommandResult(false, "Main video encoder not initialized")

        // Ensure encoder output format (SPS/PPS) is available before starting muxer.
        val videoFormat = awaitVideoFormat(mainPipe, 2_000L)
            ?: return@withLock CommandResult(false, "Video encoder format not ready yet")

        val fileName = "SilentEye_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SilentEye")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = appContext.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@withLock CommandResult(false, "Failed to create MediaStore MP4 entry")

        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            return@withLock CommandResult(false, "Cannot open MP4 descriptor: ${e.message}")
        } ?: run {
            resolver.delete(uri, null, null)
            return@withLock CommandResult(false, "Null MP4 file descriptor")
        }

        val hasAudioPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        var audioPipe: AudioRecorderPipeline? = audioRecorderPipeline
        var audioFormat: MediaFormat? = audioPipe?.cachedOutputFormat()
        if (hasAudioPerm && audioDesired && audioPipe == null) {
            audioPipe = AudioRecorderPipeline(
                onAudioSample = ::onEncodedAudioSample,
                onPcmSample = { pcm, len ->
                    if (liveAudioDesired) {
                        RustServerBridge.pushAudioPcm(pcm, len)
                    }
                },
                shouldEncodeAac = { isRecordingActive.get() && audioDesired }
            )
            audioFormat = audioPipe.startAndAwaitFormat(500L)
            if (audioFormat == null) {
                audioPipe.stop()
                audioPipe = null
            }
        }

        synchronized(muxerLock) {
            try {
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer.setOrientationHint(sensorOrientation)
                videoTrackIndex = muxer.addTrack(videoFormat)
                audioTrackIndex = if (audioFormat != null) muxer.addTrack(audioFormat) else -1
                muxer.start()

                mediaMuxer = muxer
                muxerStarted = true
                waitingForFirstKeyframe = true
                firstVideoPtsUs = -1L
                lastWrittenVideoPtsUs = -1L
                recordingUri = uri
                recordingPfd = pfd
                recordingFileName = fileName
                audioRecorderPipeline = audioPipe
                isRecordingActive.set(true)
            } catch (e: Exception) {
                audioPipe?.stop()
                runCatching { pfd.close() }
                runCatching { resolver.delete(uri, null, null) }
                return@withLock CommandResult(false, "MediaMuxer failed to start: ${e.message}")
            }
        }

        // Request an immediate IDR keyframe so recording begins cleanly within milliseconds.
        mainPipe.requestKeyFrame()

        SilentEyeStateStore.update {
            it.copy(
                status = ServerStatus.RECORDING,
                audioEnabled = audioPipe != null,
                recordingStartedAtMs = System.currentTimeMillis(),
                lastError = null
            )
        }
        CommandResult(true, "Recording started: $fileName")
    }

    suspend fun stopRecording(): CommandResult = mutex.withLock {
        stopRecordingLocked()
    }

    suspend fun switchCamera(): CommandResult = mutex.withLock {
        val next = if (currentFacing == CameraFacing.BACK) CameraFacing.FRONT else CameraFacing.BACK
        setCameraLocked(next)
    }

    suspend fun setCamera(facing: CameraFacing): CommandResult = mutex.withLock {
        setCameraLocked(facing)
    }

    suspend fun setZoom(zoom: Float): CommandResult = mutex.withLock {
        val session = captureSession ?: return@withLock CommandResult(false, "Camera not active")
        val builder = repeatingBuilder ?: return@withLock CommandResult(false, "Camera builder missing")
        val chars = activeCharacteristics ?: return@withLock CommandResult(false, "Camera info missing")

        val clamped = zoom.coerceIn(minZoomRatio, maxZoomRatio)
        currentZoomRatio = clamped
        applyZoomToBuilder(builder, chars, clamped)

        try {
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(zoomRatio = clamped, lastError = null) }
            CommandResult(true, "Zoom set to ${"%.2f".format(Locale.US, clamped)}x")
        } catch (e: Exception) {
            CommandResult(false, "Zoom failed: ${e.message}")
        }
    }

    suspend fun setNightMode(enabled: Boolean): CommandResult = mutex.withLock {
        nightModeEnabled = enabled
        val session = captureSession
        val builder = repeatingBuilder
        val chars = activeCharacteristics
        if (session == null || builder == null || chars == null) {
            SilentEyeStateStore.update { it.copy(nightModeEnabled = enabled) }
            return@withLock CommandResult(true, "Night mode ${if (enabled) "enabled" else "disabled"}")
        }
        try {
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(nightModeEnabled = enabled, lastError = null) }
            CommandResult(true, "Night mode ${if (enabled) "ON" else "OFF"}")
        } catch (e: Exception) {
            CommandResult(false, "Night mode update failed: ${e.message}")
        }
    }

    suspend fun setIso(iso: Int): CommandResult = mutex.withLock {
        val targetIso = if (iso <= 0) 0 else iso.coerceIn(minIso, maxIso)
        currentIso = targetIso
        val session = captureSession
        val builder = repeatingBuilder
        val chars = activeCharacteristics
        if (session == null || builder == null || chars == null) {
            SilentEyeStateStore.update { it.copy(iso = targetIso) }
            return@withLock CommandResult(true, if (targetIso == 0) "ISO: Auto" else "ISO: $targetIso")
        }
        try {
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(iso = targetIso, lastError = null) }
            CommandResult(true, if (targetIso == 0) "ISO set to Auto" else "ISO set to $targetIso")
        } catch (e: Exception) {
            CommandResult(false, "ISO update failed: ${e.message}")
        }
    }

    suspend fun setAutoFocus(enabled: Boolean): CommandResult = mutex.withLock {
        autoFocusEnabled = enabled
        val session = captureSession
        val builder = repeatingBuilder
        val chars = activeCharacteristics
        if (session == null || builder == null || chars == null) {
            SilentEyeStateStore.update { it.copy(autoFocusEnabled = enabled) }
            return@withLock CommandResult(true, "Auto Focus ${if (enabled) "ON" else "OFF"}")
        }
        try {
            if (enabled) {
                // Clear any previous corner tap-to-focus region so continuous AF focuses the full frame sharply.
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(autoFocusEnabled = enabled, lastError = null) }
            CommandResult(true, "Auto Focus ${if (enabled) "ON" else "OFF (locked)"}")
        } catch (e: Exception) {
            CommandResult(false, "Auto Focus toggle failed: ${e.message}")
        }
    }

    suspend fun setAudioEnabled(enabled: Boolean): CommandResult = mutex.withLock {
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (enabled && !hasAudioPerm) {
            audioDesired = false
            liveAudioDesired = false
            SilentEyeStateStore.update { it.copy(audioEnabled = false, liveAudioEnabled = false) }
            return@withLock CommandResult(false, "Microphone permission not granted on phone")
        }
        audioDesired = enabled
        if (!enabled) {
            liveAudioDesired = false
            if (!isRecordingActive.get()) {
                audioRecorderPipeline?.stop()
                audioRecorderPipeline = null
            }
        }
        SilentEyeStateStore.update {
            it.copy(
                audioEnabled = enabled,
                liveAudioEnabled = if (enabled) it.liveAudioEnabled else false,
                lastError = null
            )
        }
        CommandResult(true, if (enabled) "Recording mic enabled" else "All mic audio muted")
    }

    suspend fun setLiveAudioEnabled(enabled: Boolean): CommandResult = mutex.withLock {
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (enabled && !hasAudioPerm) {
            liveAudioDesired = false
            SilentEyeStateStore.update { it.copy(liveAudioEnabled = false) }
            return@withLock CommandResult(false, "Microphone permission not granted on phone")
        }
        if (enabled) {
            audioDesired = true
            liveAudioDesired = true
            if (audioRecorderPipeline == null) {
                val pipe = AudioRecorderPipeline(
                    onAudioSample = ::onEncodedAudioSample,
                    onPcmSample = { pcm, len ->
                        if (liveAudioDesired) {
                            RustServerBridge.pushAudioPcm(pcm, len)
                        }
                    },
                    shouldEncodeAac = { isRecordingActive.get() && audioDesired }
                )
                val fmt = pipe.startAndAwaitFormat(500L)
                if (fmt != null) {
                    audioRecorderPipeline = pipe
                } else {
                    pipe.stop()
                    liveAudioDesired = false
                    SilentEyeStateStore.update { it.copy(liveAudioEnabled = false) }
                    return@withLock CommandResult(false, "Failed to start phone microphone")
                }
            }
            SilentEyeStateStore.update { it.copy(audioEnabled = true, liveAudioEnabled = true, lastError = null) }
            CommandResult(true, "Live web voice enabled")
        } else {
            liveAudioDesired = false
            if (!isRecordingActive.get()) {
                audioRecorderPipeline?.stop()
                audioRecorderPipeline = null
            }
            SilentEyeStateStore.update { it.copy(liveAudioEnabled = false, lastError = null) }
            CommandResult(true, "Live web voice muted")
        }
    }

    suspend fun setEv(ev: Float): CommandResult = mutex.withLock {
        val clamped = ev.coerceIn(-4.0f, 4.0f)
        evCompensation = clamped
        val session = captureSession
        val builder = repeatingBuilder
        val chars = activeCharacteristics
        if (session == null || builder == null || chars == null) {
            SilentEyeStateStore.update { it.copy(evCompensation = clamped) }
            return@withLock CommandResult(true, "Exposure ${"%.1f".format(Locale.US, clamped)} EV")
        }
        try {
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(evCompensation = clamped, lastError = null) }
            CommandResult(true, "Exposure ${"%.1f".format(Locale.US, clamped)} EV")
        } catch (e: Exception) {
            CommandResult(false, "Exposure update failed: ${e.message}")
        }
    }

    suspend fun setStabilization(enabled: Boolean): CommandResult = mutex.withLock {
        stabilizationEnabled = enabled
        val session = captureSession
        val builder = repeatingBuilder
        val chars = activeCharacteristics
        if (session == null || builder == null || chars == null) {
            SilentEyeStateStore.update { it.copy(stabilizationEnabled = enabled) }
            return@withLock CommandResult(true, "Stabilization ${if (enabled) "ON" else "OFF"}")
        }
        try {
            applyRepeatingRequestLocked(session, builder, chars)
            SilentEyeStateStore.update { it.copy(stabilizationEnabled = enabled, lastError = null) }
            CommandResult(true, "Stabilization ${if (enabled) "ON" else "OFF"}")
        } catch (e: Exception) {
            CommandResult(false, "Stabilization toggle failed: ${e.message}")
        }
    }

    suspend fun setRecordConfig(resolution: StreamResolution, fps: Int): CommandResult = mutex.withLock {
        if (isRecordingActive.get()) {
            return@withLock CommandResult(false, "Stop active recording before changing resolution/FPS")
        }
        currentRecordResolution = resolution
        currentRecordFps = fps.coerceIn(1, 60)
        restartCameraPipelineLocked()
    }

    suspend fun setPreviewQuality(quality: PreviewQuality): CommandResult = mutex.withLock {
        currentPreviewQuality = quality
        val eco = quality == PreviewQuality.ECO_KEYFRAMES

        // If recording is active, live-toggle between full H.264 stream and Rust Eco Keyframes
        // without touching Camera2 or disrupting the MP4 recording.
        if (isRecordingActive.get()) {
            if (quality == PreviewQuality.DIRECT || quality == PreviewQuality.ECO_KEYFRAMES) {
                RustServerBridge.configureStream(
                    width = currentMainSize.width,
                    height = currentMainSize.height,
                    fps = currentActualFps,
                    ecoKeyframesOnly = eco,
                    resetStream = false
                )
                SilentEyeStateStore.update { it.copy(previewQuality = quality, lastError = null) }
                return@withLock CommandResult(true, "Preview mode: ${quality.label}")
            }
            return@withLock CommandResult(
                false,
                "Switch to Eco Keyframes while recording, or stop recording to change preview resolution"
            )
        }

        restartCameraPipelineLocked()
    }

    suspend fun focusAt(normX: Float, normY: Float): CommandResult = mutex.withLock {
        val session = captureSession ?: return@withLock CommandResult(false, "Camera not active")
        val builder = repeatingBuilder ?: return@withLock CommandResult(false, "Camera builder missing")
        val chars = activeCharacteristics ?: return@withLock CommandResult(false, "Camera info missing")

        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        if (maxAfRegions <= 0) {
            return@withLock CommandResult(false, "Tap-to-focus not supported on this lens")
        }

        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: return@withLock CommandResult(false, "Missing sensor active array")

        val meteringRect = computeMeteringRectangle(
            normX = normX.coerceIn(0f, 1f),
            normY = normY.coerceIn(0f, 1f),
            activeArray = activeArray,
            outputSize = currentMainSize,
            isFront = currentFacing == CameraFacing.FRONT,
            zoomRatio = currentZoomRatio
        )

        val regions = arrayOf(meteringRect)
        builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
        val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxAeRegions > 0) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
        }
        applyCameraControlsToBuilder(builder, chars)

        return@withLock try {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            applyRepeatingRequestLocked(session, builder, chars)

            val triggerBuilder = cameraDevice?.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            if (triggerBuilder != null) {
                mainEncoder?.surface?.let { triggerBuilder.addTarget(it) }
                previewEncoder?.surface?.let { triggerBuilder.addTarget(it) }
                applyCameraControlsToBuilder(triggerBuilder, chars)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
                if (maxAeRegions > 0) {
                    triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
                }
                triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(triggerBuilder.build(), captureCallback, cameraHandler)
            }
            CommandResult(true, "Focus triggered at (${(normX * 100).roundToInt()}%, ${(normY * 100).roundToInt()}%)")
        } catch (e: Exception) {
            CommandResult(false, "Focus failed: ${e.message}")
        }
    }

    private suspend fun setCameraLocked(facing: CameraFacing): CommandResult {
        if (isRecordingActive.get()) {
            stopRecordingLocked()
        }
        currentFacing = facing
        currentZoomRatio = 1.0f
        return restartCameraPipelineLocked()
    }

    private suspend fun stopRecordingLocked(): CommandResult {
        if (!isRecordingActive.getAndSet(false)) {
            return CommandResult(false, "No active recording")
        }

        if (!liveAudioDesired) {
            audioRecorderPipeline?.stop()
            audioRecorderPipeline = null
        }

        val savedName = recordingFileName ?: "SilentEye.mp4"
        val savedUri = recordingUri

        synchronized(muxerLock) {
            runCatching {
                if (muxerStarted) {
                    mediaMuxer?.stop()
                }
            }.onFailure {
                Log.w(TAG, "MediaMuxer stop error", it)
            }
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
            waitingForFirstKeyframe = true
            firstVideoPtsUs = -1L
            lastWrittenVideoPtsUs = -1L

            runCatching { recordingPfd?.close() }
            recordingPfd = null
            recordingUri = null
            recordingFileName = null
        }

        if (savedUri != null) {
            val doneValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { appContext.contentResolver.update(savedUri, doneValues, null, null) }
        }

        SilentEyeStateStore.update {
            it.copy(
                status = if (cameraDevice != null) ServerStatus.STREAMING else ServerStatus.IDLE,
                recordingStartedAtMs = null,
                lastSavedFile = savedName,
                lastError = null
            )
        }

        // If we had spun up a dual-encoder for low-BW preview during recording, restore single-encode idle preview.
        if (!currentSingleEncode && cameraDevice != null) {
            restartCameraPipelineLocked(recordingIntent = false)
        }

        return CommandResult(true, "Saved $savedName")
    }

    @SuppressLint("MissingPermission")
    private suspend fun restartCameraPipelineLocked(recordingIntent: Boolean = false): CommandResult {
        closeCameraAndEncodersLocked()

        val hasCamPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamPerm) {
            return CommandResult(false, "CAMERA permission missing")
        }

        val camId = chooseCameraId(currentFacing)
            ?: return CommandResult(false, "No ${currentFacing.name} camera found")
        val chars = cameraManager.getCameraCharacteristics(camId)
        activeCameraId = camId
        activeCharacteristics = chars

        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        updateZoomBounds(chars)
        updateIsoBounds(chars)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return CommandResult(false, "Camera stream configuration unavailable")

        val useDualEncode = recordingIntent &&
            (currentPreviewQuality == PreviewQuality.MEDIUM_480P || currentPreviewQuality == PreviewQuality.LOW_360P) &&
            currentRecordFps <= 30

        val mainRequestedRes = if (!recordingIntent && !useDualEncode &&
            (currentPreviewQuality == PreviewQuality.MEDIUM_480P || currentPreviewQuality == PreviewQuality.LOW_360P)
        ) {
            Size(currentPreviewQuality.width, currentPreviewQuality.height)
        } else {
            Size(currentRecordResolution.width, currentRecordResolution.height)
        }

        val mainRequestedBitrate = if (!recordingIntent && !useDualEncode &&
            (currentPreviewQuality == PreviewQuality.MEDIUM_480P || currentPreviewQuality == PreviewQuality.LOW_360P)
        ) {
            currentPreviewQuality.bitrateBps
        } else {
            val base = currentRecordResolution.bitrateBps
            if (currentRecordFps > 30) (base * 1.45f).roundToInt() else base
        }

        val mainRequestedFps = if (!recordingIntent && !useDualEncode &&
            (currentPreviewQuality == PreviewQuality.MEDIUM_480P || currentPreviewQuality == PreviewQuality.LOW_360P)
        ) {
            currentPreviewQuality.maxFps.coerceAtMost(currentRecordFps)
        } else {
            currentRecordFps
        }

        val mainSize = pickSupportedVideoSize(map, mainRequestedRes.width, mainRequestedRes.height)
        currentMainSize = mainSize

        val fpsSelection = pickFpsRange(chars, map, mainSize, mainRequestedFps)
        currentFpsRange = fpsSelection.range
        currentActualFps = fpsSelection.actualFps
        supportedFpsList = fpsSelection.supportedOptions
        supportsHighSpeed60 = fpsSelection.isHighSpeed

        // Configure Rust stream dimensions BEFORE starting hardware MediaCodec.
        val webSize = if (useDualEncode) {
            pickSupportedVideoSize(map, currentPreviewQuality.width, currentPreviewQuality.height)
        } else {
            mainSize
        }
        val webFps = if (useDualEncode) currentPreviewQuality.maxFps else currentActualFps
        RustServerBridge.configureStream(
            width = webSize.width,
            height = webSize.height,
            fps = webFps,
            ecoKeyframesOnly = currentPreviewQuality == PreviewQuality.ECO_KEYFRAMES,
            resetStream = true
        )

        val mainPipe = EncoderPipeline(
            name = "SilentEyeMainEnc",
            width = mainSize.width,
            height = mainSize.height,
            fps = currentActualFps,
            bitrateBps = mainRequestedBitrate,
            onPacket = { buffer, info, isConfig, isKey ->
                // Write MP4 recording sample FIRST so disk muxing never waits behind network broadcast.
                if (isRecordingActive.get() && !isConfig) {
                    onEncodedVideoSampleForMuxer(buffer, info, isKey)
                }
                if (!useDualEncode) {
                    RustServerBridge.pushVideoBuffer(
                        buffer = buffer,
                        offset = info.offset,
                        size = info.size,
                        ptsUs = info.presentationTimeUs,
                        isConfig = isConfig,
                        isKeyframe = isKey
                    )
                }
            }
        )
        if (!mainPipe.start()) {
            return CommandResult(false, "Failed to start hardware H.264 encoder")
        }
        mainEncoder = mainPipe

        var previewPipe: EncoderPipeline? = null
        if (useDualEncode) {
            previewPipe = EncoderPipeline(
                name = "SilentEyePreviewEnc",
                width = webSize.width,
                height = webSize.height,
                fps = webFps,
                bitrateBps = currentPreviewQuality.bitrateBps,
                onPacket = { buffer, info, isConfig, isKey ->
                    RustServerBridge.pushVideoBuffer(
                        buffer = buffer,
                        offset = info.offset,
                        size = info.size,
                        ptsUs = info.presentationTimeUs,
                        isConfig = isConfig,
                        isKeyframe = isKey
                    )
                }
            )
            if (!previewPipe.start()) {
                previewPipe = null
            }
        }
        previewEncoder = previewPipe
        currentSingleEncode = previewPipe == null

        val device = openCameraDevice(camId) ?: run {
            closeCameraAndEncodersLocked()
            return CommandResult(false, "Unable to open camera $camId")
        }
        cameraDevice = device

        val targets = buildList {
            add(mainPipe.surface)
            previewPipe?.surface?.let { add(it) }
        }

        val session = createCaptureSession(device, chars, targets, fpsSelection.isHighSpeed) ?: run {
            closeCameraAndEncodersLocked()
            return CommandResult(false, "Failed to configure Camera2 capture session")
        }
        captureSession = session

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            targets.forEach { addTarget(it) }
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            applyCameraControlsToBuilder(this, chars)
        }
        repeatingBuilder = builder

        try {
            applyRepeatingRequestLocked(session, builder, chars)
        } catch (e: Exception) {
            closeCameraAndEncodersLocked()
            return CommandResult(false, "Failed to start repeating capture: ${e.message}")
        }

        val note = if (currentRecordFps > currentActualFps && (currentPreviewQuality == PreviewQuality.DIRECT || currentPreviewQuality == PreviewQuality.ECO_KEYFRAMES)) {
            "${currentRecordFps} FPS unsupported at ${mainSize.height}p; using ${currentActualFps} FPS"
        } else {
            "Hardware stream ready (${mainSize.width}x${mainSize.height} @ ${currentActualFps} FPS)"
        }

        val hasAudioPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        SilentEyeStateStore.update {
            it.copy(
                status = if (isRecordingActive.get()) ServerStatus.RECORDING else ServerStatus.STREAMING,
                lensFacing = currentFacing,
                zoomRatio = currentZoomRatio,
                minZoomRatio = minZoomRatio,
                maxZoomRatio = maxZoomRatio,
                recordResolution = currentRecordResolution,
                recordFps = currentRecordFps,
                actualFps = currentActualFps,
                previewQuality = currentPreviewQuality,
                nightModeEnabled = nightModeEnabled,
                iso = currentIso,
                minIso = minIso,
                maxIso = maxIso,
                evCompensation = evCompensation,
                autoFocusEnabled = autoFocusEnabled,
                stabilizationEnabled = stabilizationEnabled,
                supportedFps = supportedFpsList,
                sensorOrientation = sensorOrientation,
                audioEnabled = hasAudioPerm && audioDesired,
                singleHardwareEncodeActive = currentSingleEncode,
                lastError = null
            )
        }

        return CommandResult(true, note)
    }

    private fun closeCameraAndEncodersLocked() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        repeatingBuilder = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        mainEncoder?.stop()
        mainEncoder = null
        previewEncoder?.stop()
        previewEncoder = null
    }

    private fun onEncodedVideoSampleForMuxer(
        buffer: java.nio.ByteBuffer,
        info: MediaCodec.BufferInfo,
        isKey: Boolean
    ) {
        synchronized(muxerLock) {
            if (!isRecordingActive.get() || !muxerStarted || videoTrackIndex < 0) return
            if (waitingForFirstKeyframe) {
                if (!isKey) return
                waitingForFirstKeyframe = false
                firstVideoPtsUs = info.presentationTimeUs
                lastWrittenVideoPtsUs = -1L
            }
            var pts = info.presentationTimeUs - firstVideoPtsUs
            if (pts <= lastWrittenVideoPtsUs) {
                pts = lastWrittenVideoPtsUs + 1_000L
            }
            lastWrittenVideoPtsUs = pts

            val muxInfo = MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, pts, info.flags)
            }
            val savedPos = buffer.position()
            val savedLimit = buffer.limit()
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            runCatching {
                mediaMuxer?.writeSampleData(videoTrackIndex, buffer, muxInfo)
            }
            buffer.limit(savedLimit)
            buffer.position(savedPos)
        }
    }

    private fun onEncodedAudioSample(buffer: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            if (!isRecordingActive.get() || !muxerStarted || audioTrackIndex < 0) return
            // Keep audio synchronized with the first video IDR keyframe.
            if (waitingForFirstKeyframe) return
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return
            runCatching {
                mediaMuxer?.writeSampleData(audioTrackIndex, buffer, info)
            }
        }
    }

    private suspend fun awaitVideoFormat(pipe: EncoderPipeline, timeoutMs: Long): MediaFormat? {
        return withTimeoutOrNull(timeoutMs) {
            pipe.formatDeferred.await()
        } ?: pipe.currentFormat
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraDevice(cameraId: String): CameraDevice? {
        val deferred = CompletableDeferred<CameraDevice?>()
        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!deferred.isCompleted) deferred.complete(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (!deferred.isCompleted) deferred.complete(null)
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "CameraDevice onError: $error")
                        camera.close()
                        if (!deferred.isCompleted) deferred.complete(null)
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed", e)
            return null
        }
        return withTimeoutOrNull(4_000L) { deferred.await() }
    }

    private suspend fun createCaptureSession(
        device: CameraDevice,
        chars: CameraCharacteristics,
        surfaces: List<Surface>,
        highSpeed: Boolean
    ): CameraCaptureSession? {
        val deferred = CompletableDeferred<CameraCaptureSession?>()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!deferred.isCompleted) deferred.complete(session)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "CameraCaptureSession onConfigureFailed")
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        try {
            val sessionType = if (highSpeed) {
                SessionConfiguration.SESSION_HIGH_SPEED
            } else {
                SessionConfiguration.SESSION_REGULAR
            }
            val useVideoRecordCase = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !highSpeed &&
                (chars.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
                    ?.contains(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()) == true)

            val outputs = surfaces.map { surface ->
                OutputConfiguration(surface).apply {
                    if (useVideoRecordCase && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()
                    }
                }
            }
            val config = SessionConfiguration(sessionType, outputs, sessionExecutor, callback)
            device.createCaptureSession(config)
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
            return null
        }
        return withTimeoutOrNull(4_000L) { deferred.await() }
    }

    private fun chooseCameraId(facing: CameraFacing): String? {
        val targetLens = if (facing == CameraFacing.BACK) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        return cameraManager.cameraIdList.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == targetLens
        }
    }

    private fun updateIsoBounds(chars: CameraCharacteristics) {
        val range = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        if (range != null) {
            minIso = range.lower.coerceAtLeast(25)
            maxIso = range.upper.coerceAtLeast(minIso)
            if (currentIso > 0) {
                currentIso = currentIso.coerceIn(minIso, maxIso)
            }
        }
    }

    private fun applyRepeatingRequestLocked(
        session: CameraCaptureSession,
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics
    ) {
        applyCameraControlsToBuilder(builder, chars)
        if (supportsHighSpeed60 && session is android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession) {
            val burst = session.createHighSpeedRequestList(builder.build())
            session.setRepeatingBurst(burst, captureCallback, cameraHandler)
        } else {
            session.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        }
    }

    private fun applyCameraControlsToBuilder(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics
    ) {
        applyZoomToBuilder(builder, chars, currentZoomRatio)

        // Optical + Video stabilization for razor-sharp footage
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()
        if (oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (stabilizationEnabled) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList().orEmpty()
        if (eisModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (stabilizationEnabled) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // Crisp edge sharpness enhancement
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
        when {
            edgeModes.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY) ->
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) ->
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }

        // Auto Focus ON (continuous video) vs OFF (locked at last focus distance)
        if (autoFocusEnabled) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, lastFocusDistance.coerceAtLeast(0f))
        }

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        val supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        if (currentIso > 0 && supportsManualSensor) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, currentIso.coerceIn(minIso, maxIso))

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minExp = expRange?.lower ?: 100_000L
            val maxFpsCapNs = if (nightModeEnabled) {
                41_666_666L // cap at 1/24s to prevent motion smear
            } else {
                (1_000_000_000L / currentActualFps.coerceAtLeast(1)).coerceAtLeast(16_666_666L)
            }
            val maxExp = minOf(expRange?.upper ?: 100_000_000L, maxFpsCapNs).coerceAtLeast(minExp)
            val desiredExp = if (nightModeEnabled) maxOf(lastExposureTimeNs, 33_333_333L) else lastExposureTimeNs
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, desiredExp.coerceIn(minExp, maxExp))
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, currentFpsRange)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)

            val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 6f)
            val userEvSteps = (evCompensation / aeStep).roundToInt()

            if (nightModeEnabled) {
                val baseNightSteps = if (aeRange != null) (1.5f / aeStep).roundToInt() else 0
                val totalSteps = if (aeRange != null) {
                    (baseNightSteps + userEvSteps).coerceIn(aeRange.lower, aeRange.upper)
                } else {
                    0
                }
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, totalSteps)

                // Keep min FPS >= 24 (when available) so Night Mode boosts light WITHOUT motion blur!
                val allRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
                val nightFpsRange = allRanges
                    .filter { it.upper == currentActualFps && it.lower >= 20 }
                    .minByOrNull { it.lower }
                    ?: allRanges.filter { it.upper == currentActualFps && it.lower >= 14 }.minByOrNull { it.lower }
                    ?: currentFpsRange
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, nightFpsRange)

                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
                // MINIMAL NR avoids smearing textures/details in low-light video!
                when {
                    nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                    nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                }
            } else {
                val clampedSteps = if (aeRange != null) userEvSteps.coerceIn(aeRange.lower, aeRange.upper) else 0
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedSteps)
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, currentFpsRange)

                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
                if (nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                }
            }
        }
    }

    private fun updateZoomBounds(chars: CameraCharacteristics) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                minZoomRatio = range.lower.coerceAtLeast(1.0f)
                maxZoomRatio = range.upper.coerceAtLeast(minZoomRatio)
                currentZoomRatio = currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
                return
            }
        }
        val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        minZoomRatio = 1.0f
        maxZoomRatio = maxDigital.coerceAtLeast(1.0f)
        currentZoomRatio = currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
    }

    private fun applyZoomToBuilder(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        zoom: Float
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(range.lower, range.upper))
                return
            }
        }
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cropW = (activeArray.width() / zoom).roundToInt().coerceAtLeast(2)
        val cropH = (activeArray.height() / zoom).roundToInt().coerceAtLeast(2)
        val left = (activeArray.width() - cropW) / 2
        val top = (activeArray.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
    }

    private fun computeMeteringRectangle(
        normX: Float,
        normY: Float,
        activeArray: Rect,
        outputSize: Size,
        isFront: Boolean,
        zoomRatio: Float
    ): MeteringRectangle {
        val xAdj = if (isFront) 1f - normX else normX

        // Determine visible active-array crop matching outputSize aspect ratio.
        val arrayW = activeArray.width().toFloat()
        val arrayH = activeArray.height().toFloat()
        val arrayAspect = arrayW / arrayH
        val outAspect = outputSize.width.toFloat() / outputSize.height.toFloat()

        var visW = arrayW
        var visH = arrayH
        if (outAspect > arrayAspect) {
            visH = arrayW / outAspect
        } else {
            visW = arrayH * outAspect
        }

        // On API < 30 SCALER_CROP_REGION zooms the coordinate space explicitly; on API 30+
        // CONTROL_ZOOM_RATIO automatically maps AF_REGIONS post-zoom across the active array.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && zoomRatio > 1.0f) {
            visW /= zoomRatio
            visH /= zoomRatio
        }

        val leftOffset = activeArray.left + (arrayW - visW) / 2f
        val topOffset = activeArray.top + (arrayH - visH) / 2f

        val cx = (leftOffset + xAdj * visW).roundToInt()
        val cy = (topOffset + normY * visH).roundToInt()

        val boxW = (visW * 0.14f).roundToInt().coerceAtLeast(80)
        val boxH = (visH * 0.14f).roundToInt().coerceAtLeast(80)

        val rectLeft = (cx - boxW / 2).coerceIn(activeArray.left, (activeArray.right - boxW).coerceAtLeast(activeArray.left))
        val rectTop = (cy - boxH / 2).coerceIn(activeArray.top, (activeArray.bottom - boxH).coerceAtLeast(activeArray.top))
        return MeteringRectangle(
            rectLeft,
            rectTop,
            boxW,
            boxH,
            MeteringRectangle.METERING_WEIGHT_MAX
        )
    }

    private fun pickSupportedVideoSize(
        map: StreamConfigurationMap,
        targetW: Int,
        targetH: Int
    ): Size {
        val sizes = map.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)

        val aligned = sizes.filter { it.width % 16 == 0 && it.height % 8 == 0 }
        val usable = aligned.ifEmpty { sizes }

        usable.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }

        val targetPixels = targetW * targetH
        val targetAspect = targetW.toFloat() / targetH.toFloat()

        val candidates = usable.filter {
            it.width * it.height <= targetPixels && it.width <= 1920 && it.height <= 1088
        }
        val pool = candidates.ifEmpty { usable }

        return pool.minByOrNull { size ->
            val aspectDiff = abs((size.width.toFloat() / size.height.toFloat()) - targetAspect)
            val areaDiff = abs((size.width * size.height) - targetPixels) / targetPixels.toFloat()
            aspectDiff * 6.0f + areaDiff
        } ?: Size(1280, 720)
    }

    private data class FpsSelection(
        val range: Range<Int>,
        val actualFps: Int,
        val isHighSpeed: Boolean,
        val supportedOptions: List<Int>
    )

    private fun pickFpsRange(
        chars: CameraCharacteristics,
        map: StreamConfigurationMap,
        size: Size,
        requestedFps: Int
    ): FpsSelection {
        val normalRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val hsRanges = runCatching {
            map.getHighSpeedVideoFpsRangesFor(size)?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val supports60Normal = normalRanges.any { it.upper >= 60 }
        val supports60Hs = hsRanges.any { it.lower <= 60 && it.upper >= 60 && it.upper <= 60 }

        val supported = buildList {
            if (normalRanges.any { it.upper >= 15 }) add(15)
            if (normalRanges.any { it.upper >= 24 }) add(24)
            if (normalRanges.any { it.upper >= 30 }) add(30)
            if (supports60Normal || supports60Hs) add(60)
        }.ifEmpty { listOf(30) }

        if (requestedFps >= 60) {
            normalRanges.firstOrNull { it.lower == 60 && it.upper == 60 }?.let {
                return FpsSelection(it, 60, false, supported)
            }
            normalRanges.filter { it.upper >= 60 }.maxByOrNull { it.lower }?.let {
                return FpsSelection(it, 60, false, supported)
            }
            hsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }?.let {
                return FpsSelection(it, 60, true, supported)
            }
        }

        // Exact match [fps, fps]
        normalRanges.firstOrNull { it.lower == requestedFps && it.upper == requestedFps }?.let {
            return FpsSelection(it, requestedFps, false, supported)
        }
        // Range with upper == requestedFps (e.g. [15, 30])
        normalRanges.filter { it.upper == requestedFps }.maxByOrNull { it.lower }?.let {
            return FpsSelection(it, requestedFps, false, supported)
        }
        // Closest range <= requestedFps
        normalRanges.filter { it.upper <= requestedFps }.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })?.let {
            return FpsSelection(it, it.upper, false, supported)
        }
        // Highest normal range available
        val fallback = normalRanges.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            ?: Range(30, 30)
        return FpsSelection(fallback, fallback.upper, false, supported)
    }

    /**
     * Wraps a single hardware `video/avc` `MediaCodec` configured with an input `Surface`
     * and drains encoded Annex-B packets on a dedicated background thread.
     */
    private class EncoderPipeline(
        private val name: String,
        private val width: Int,
        private val height: Int,
        private val fps: Int,
        private val bitrateBps: Int,
        private val onPacket: (java.nio.ByteBuffer, MediaCodec.BufferInfo, Boolean, Boolean) -> Unit
    ) {
        private var codec: MediaCodec? = null
        lateinit var surface: Surface
            private set

        val formatDeferred = CompletableDeferred<MediaFormat>()
        @Volatile
        var currentFormat: MediaFormat? = null
            private set

        private val running = AtomicBoolean(false)
        private var drainThread: Thread? = null

        fun start(): Boolean {
            return try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = encoder.createInputSurface()
                encoder.start()

                codec = encoder
                running.set(true)
                drainThread = Thread(::drainLoop, name).apply { start() }
                true
            } catch (e: Exception) {
                Log.e(TAG, "EncoderPipeline($name) start failed", e)
                stop()
                false
            }
        }

        fun requestKeyFrame() {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            runCatching { codec?.setParameters(bundle) }
        }

        fun stop() {
            running.set(false)
            runCatching { codec?.signalEndOfInputStream() }
            runCatching { drainThread?.join(500) }
            drainThread = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            if (::surface.isInitialized) {
                runCatching { surface.release() }
            }
        }

        private fun drainLoop() {
            val info = MediaCodec.BufferInfo()
            val encoder = codec ?: return
            while (running.get()) {
                val idx = try {
                    encoder.dequeueOutputBuffer(info, 15_000L)
                } catch (_: Throwable) {
                    break
                }

                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = encoder.outputFormat
                        currentFormat = fmt
                        if (!formatDeferred.isCompleted) {
                            formatDeferred.complete(fmt)
                        }
                    }

                    idx >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(idx)
                        if (outBuf != null && info.size > 0) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            onPacket(outBuf, info, isConfig, isKey)
                        }
                        runCatching { encoder.releaseOutputBuffer(idx, false) }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        }
    }

    /**
     * Lightweight AAC audio capture + encoder active ONLY during MP4 recording.
     */
    private class AudioRecorderPipeline(
        private val onAudioSample: (java.nio.ByteBuffer, MediaCodec.BufferInfo) -> Unit,
        private val onPcmSample: (ByteArray, Int) -> Unit,
        private val shouldEncodeAac: () -> Boolean
    ) {
        private var audioRecord: AudioRecord? = null
        private var audioCodec: MediaCodec? = null
        private val running = AtomicBoolean(false)
        private val formatDeferred = CompletableDeferred<MediaFormat?>()
        @Volatile
        private var cachedFormat: MediaFormat? = null
        private var workerThread: Thread? = null

        fun cachedOutputFormat(): MediaFormat? = cachedFormat

        @SuppressLint("MissingPermission")
        suspend fun startAndAwaitFormat(timeoutMs: Long): MediaFormat? {
            val sampleRate = 44_100
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioEncoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioEncoding)
            if (minBuf <= 0) return null

            val ok = try {
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    channelConfig,
                    audioEncoding,
                    minBuf * 2
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    return null
                }

                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                rec.startRecording()

                audioRecord = rec
                audioCodec = codec
                running.set(true)
                workerThread = Thread({ runAudioLoop(sampleRate, minBuf) }, "SilentEyeAudioEnc").apply {
                    start()
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Audio capture unavailable; recording video-only", e)
                false
            }

            if (!ok) return null
            return withContext(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) { formatDeferred.await() }
            }
        }

        fun stop() {
            running.set(false)
            runCatching { workerThread?.join(600) }
            workerThread = null
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { audioCodec?.stop() }
            runCatching { audioCodec?.release() }
            audioCodec = null
        }

        private fun runAudioLoop(sampleRate: Int, chunkSize: Int) {
            val rec = audioRecord ?: return
            val codec = audioCodec ?: return
            val pcm = ByteArray(chunkSize)
            val info = MediaCodec.BufferInfo()
            var totalSamples = 0L

            while (running.get()) {
                val read = rec.read(pcm, 0, pcm.size)
                if (read > 0) {
                    onPcmSample(pcm, read)
                    if (shouldEncodeAac()) {
                        val inIdx = runCatching { codec.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val toWrite = minOf(read, inBuf.remaining())
                                inBuf.put(pcm, 0, toWrite)
                                val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                                totalSamples += toWrite / 2 // 16-bit mono = 2 bytes/sample
                                codec.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                            }
                        }
                    }
                }

                while (true) {
                    val outIdx = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrDefault(-1)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = codec.outputFormat
                        cachedFormat = fmt
                        if (!formatDeferred.isCompleted) {
                            formatDeferred.complete(fmt)
                        }
                    } else if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && shouldEncodeAac()) {
                            onAudioSample(outBuf, info)
                        }
                        runCatching { codec.releaseOutputBuffer(outIdx, false) }
                    } else {
                        break
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "Camera2HwController"
    }
}
