package com.pixeleye.silenteye.model

import org.json.JSONArray
import org.json.JSONObject

enum class ServerStatus {
    IDLE,
    STREAMING,
    RECORDING
}

enum class CameraFacing {
    BACK,
    FRONT
}

enum class StreamResolution(
    val label: String,
    val width: Int,
    val height: Int,
    val bitrateBps: Int
) {
    LOW("480p", 864, 480, 3_500_000),
    MEDIUM("720p", 1280, 720, 8_000_000),
    HIGH("1080p", 1920, 1080, 16_000_000);

    companion object {
        fun fromNameOrNull(value: String?): StreamResolution? {
            val normalized = value?.trim()?.uppercase() ?: return null
            return entries.firstOrNull {
                it.name == normalized || it.label.equals(normalized, ignoreCase = true)
            }
        }
    }
}

enum class PreviewQuality(
    val label: String,
    val width: Int,
    val height: Int,
    val bitrateBps: Int,
    val maxFps: Int
) {
    DIRECT("Match Recording (Single Encode)", 0, 0, 0, 60),
    MEDIUM_480P("480p Stream (Smooth 30 FPS)", 864, 480, 1_800_000, 30),
    LOW_360P("360p Stream (Low BW 30 FPS)", 640, 360, 950_000, 30),
    ECO_KEYFRAMES("Eco (Keyframes ~1 FPS)", 0, 0, 0, 60);

    companion object {
        fun fromNameOrNull(value: String?): PreviewQuality? {
            val normalized = value?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.name == normalized }
        }
    }
}

data class SilentEyeState(
    val serverRunning: Boolean = false,
    val status: ServerStatus = ServerStatus.IDLE,
    val ipAddress: String = "0.0.0.0",
    val port: Int = 8080,
    val lensFacing: CameraFacing = CameraFacing.BACK,
    val zoomRatio: Float = 1.0f,
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 1.0f,
    val recordResolution: StreamResolution = StreamResolution.MEDIUM,
    val recordFps: Int = 30,
    val actualFps: Int = 30,
    val previewQuality: PreviewQuality = PreviewQuality.DIRECT,
    val nightModeEnabled: Boolean = false,
    val iso: Int = 0,
    val minIso: Int = 50,
    val maxIso: Int = 6400,
    val evCompensation: Float = 0.0f,
    val autoFocusEnabled: Boolean = true,
    val stabilizationEnabled: Boolean = true,
    val supportedFps: List<Int> = listOf(15, 24, 30),
    val sensorOrientation: Int = 90,
    val audioEnabled: Boolean = true,
    val liveAudioEnabled: Boolean = false,
    val screenBrightness: Int = 40,
    val batteryPercent: Int = -1,
    val isCharging: Boolean = false,
    val temperatureC: Float = 0.0f,
    val freeStorageGb: Float = 0.0f,
    val wifiRssiDbm: Int = 0,
    val activeViewers: Int = 0,
    val singleHardwareEncodeActive: Boolean = true,
    val recordingStartedAtMs: Long? = null,
    val lastSavedFile: String? = null,
    val lastError: String? = null
)

sealed interface RemoteCommand {
    data object StartRecord : RemoteCommand
    data object StopRecord : RemoteCommand
    data object SwitchCamera : RemoteCommand
    data class SetCamera(val facing: CameraFacing) : RemoteCommand
    data class SetZoom(val zoomRatio: Float) : RemoteCommand
    data class SetRecordConfig(val resolution: StreamResolution, val fps: Int) : RemoteCommand
    data class SetPreviewQuality(val quality: PreviewQuality) : RemoteCommand
    data class SetNightMode(val enabled: Boolean) : RemoteCommand
    data class SetIso(val iso: Int) : RemoteCommand
    data class SetAutoFocus(val enabled: Boolean) : RemoteCommand
    data class SetCameraPower(val enabled: Boolean) : RemoteCommand
    data class SetScreenBrightness(val brightness: Int) : RemoteCommand
    data class SetAudioEnabled(val enabled: Boolean) : RemoteCommand
    data class SetLiveAudioEnabled(val enabled: Boolean) : RemoteCommand
    data class SetEv(val ev: Float) : RemoteCommand
    data class SetStabilization(val enabled: Boolean) : RemoteCommand
    data class FocusAt(val x: Float, val y: Float) : RemoteCommand
    data object Ping : RemoteCommand
}

data class CommandResult(
    val ok: Boolean,
    val message: String? = null
)

object RemoteProtocol {

    fun parseCommand(rawJson: String): Result<RemoteCommand> {
        return runCatching {
            val json = JSONObject(rawJson)
            val command = json.optString("command", "").trim().uppercase()
            if (command.isEmpty()) {
                throw IllegalArgumentException("Missing 'command' field")
            }

            when (command) {
                "START_RECORD" -> RemoteCommand.StartRecord
                "STOP_RECORD" -> RemoteCommand.StopRecord
                "SWITCH_CAMERA" -> RemoteCommand.SwitchCamera
                "SET_CAMERA" -> {
                    val facingRaw = json.optString("facing", "").trim().uppercase()
                    val facing = when (facingRaw) {
                        "BACK" -> CameraFacing.BACK
                        "FRONT" -> CameraFacing.FRONT
                        else -> throw IllegalArgumentException("Invalid facing '$facingRaw'")
                    }
                    RemoteCommand.SetCamera(facing)
                }
                "SET_ZOOM" -> {
                    if (!json.has("zoom")) {
                        throw IllegalArgumentException("SET_ZOOM requires numeric 'zoom'")
                    }
                    val zoom = json.getDouble("zoom").toFloat()
                    if (!zoom.isFinite() || zoom <= 0f) {
                        throw IllegalArgumentException("Zoom must be a positive number")
                    }
                    RemoteCommand.SetZoom(zoom)
                }
                "SET_RECORD_CONFIG" -> {
                    val resRaw = json.optString("resolution", "")
                    val res = StreamResolution.fromNameOrNull(resRaw)
                        ?: throw IllegalArgumentException("Invalid resolution '$resRaw'")
                    if (!json.has("fps")) {
                        throw IllegalArgumentException("SET_RECORD_CONFIG requires 'fps'")
                    }
                    val fps = json.getInt("fps")
                    if (fps !in 1..60) {
                        throw IllegalArgumentException("FPS must be between 1 and 60")
                    }
                    RemoteCommand.SetRecordConfig(res, fps)
                }
                "SET_PREVIEW_QUALITY" -> {
                    val qualityRaw = json.optString("quality", "")
                    val quality = PreviewQuality.fromNameOrNull(qualityRaw)
                        ?: throw IllegalArgumentException("Invalid preview quality '$qualityRaw'")
                    RemoteCommand.SetPreviewQuality(quality)
                }
                "SET_NIGHT_MODE" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_NIGHT_MODE requires boolean 'enabled'")
                    }
                    RemoteCommand.SetNightMode(json.getBoolean("enabled"))
                }
                "SET_ISO" -> {
                    if (!json.has("iso")) {
                        throw IllegalArgumentException("SET_ISO requires integer 'iso'")
                    }
                    val iso = json.getInt("iso")
                    if (iso != 0 && iso !in 25..25600) {
                        throw IllegalArgumentException("ISO must be 0 (Auto) or 25..25600")
                    }
                    RemoteCommand.SetIso(iso)
                }
                "SET_AUTO_FOCUS", "SET_AUTOFOCUS" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_AUTO_FOCUS requires boolean 'enabled'")
                    }
                    RemoteCommand.SetAutoFocus(json.getBoolean("enabled"))
                }
                "SET_CAMERA_POWER" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_CAMERA_POWER requires boolean 'enabled'")
                    }
                    RemoteCommand.SetCameraPower(json.getBoolean("enabled"))
                }
                "SET_SCREEN_BRIGHTNESS" -> {
                    if (!json.has("brightness")) {
                        throw IllegalArgumentException("SET_SCREEN_BRIGHTNESS requires integer 'brightness'")
                    }
                    val b = json.getInt("brightness")
                    if (b !in 0..100) {
                        throw IllegalArgumentException("Brightness must be 0..100")
                    }
                    RemoteCommand.SetScreenBrightness(b)
                }
                "SET_AUDIO_ENABLED" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_AUDIO_ENABLED requires boolean 'enabled'")
                    }
                    RemoteCommand.SetAudioEnabled(json.getBoolean("enabled"))
                }
                "SET_LIVE_AUDIO_ENABLED" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_LIVE_AUDIO_ENABLED requires boolean 'enabled'")
                    }
                    RemoteCommand.SetLiveAudioEnabled(json.getBoolean("enabled"))
                }
                "SET_EV" -> {
                    if (!json.has("ev")) {
                        throw IllegalArgumentException("SET_EV requires numeric 'ev'")
                    }
                    val ev = json.getDouble("ev").toFloat()
                    if (!ev.isFinite() || ev !in -4.0f..4.0f) {
                        throw IllegalArgumentException("EV must be in [-4.0, +4.0]")
                    }
                    RemoteCommand.SetEv(ev)
                }
                "SET_STABILIZATION" -> {
                    if (!json.has("enabled")) {
                        throw IllegalArgumentException("SET_STABILIZATION requires boolean 'enabled'")
                    }
                    RemoteCommand.SetStabilization(json.getBoolean("enabled"))
                }
                "FOCUS_AT" -> {
                    if (!json.has("x") || !json.has("y")) {
                        throw IllegalArgumentException("FOCUS_AT requires 'x' and 'y'")
                    }
                    val x = json.getDouble("x").toFloat()
                    val y = json.getDouble("y").toFloat()
                    if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) {
                        throw IllegalArgumentException("Focus coordinates must be in [0.0, 1.0]")
                    }
                    RemoteCommand.FocusAt(x, y)
                }
                "PING" -> RemoteCommand.Ping
                else -> throw IllegalArgumentException("Unknown command '$command'")
            }
        }
    }

    fun encodeState(state: SilentEyeState, event: String? = null): String {
        return JSONObject().apply {
            put("type", "STATE")
            if (event != null) {
                put("event", event)
            }
            put("serverRunning", state.serverRunning)
            put("status", state.status.name)
            put("cameraActive", state.status != ServerStatus.IDLE)
            put("recording", state.status == ServerStatus.RECORDING)
            put("ipAddress", state.ipAddress)
            put("port", state.port)
            put("lensFacing", state.lensFacing.name)
            put("zoomRatio", state.zoomRatio.toDouble())
            put("minZoomRatio", state.minZoomRatio.toDouble())
            put("maxZoomRatio", state.maxZoomRatio.toDouble())
            put("recordResolution", state.recordResolution.name)
            put("recordResolutionLabel", state.recordResolution.label)
            put("recordFps", state.recordFps)
            put("actualFps", state.actualFps)
            put("previewQuality", state.previewQuality.name)
            put("previewQualityLabel", state.previewQuality.label)
            put("nightModeEnabled", state.nightModeEnabled)
            put("iso", state.iso)
            put("minIso", state.minIso)
            put("maxIso", state.maxIso)
            put("evCompensation", state.evCompensation.toDouble())
            put("autoFocusEnabled", state.autoFocusEnabled)
            put("stabilizationEnabled", state.stabilizationEnabled)
            put("supportedFps", JSONArray(state.supportedFps))
            put("sensorOrientation", state.sensorOrientation)
            put("audioEnabled", state.audioEnabled)
            put("liveAudioEnabled", state.liveAudioEnabled)
            put("screenBrightness", state.screenBrightness)
            put("batteryPercent", state.batteryPercent)
            put("isCharging", state.isCharging)
            put("temperatureC", state.temperatureC.toDouble())
            put("freeStorageGb", state.freeStorageGb.toDouble())
            put("wifiRssiDbm", state.wifiRssiDbm)
            put("activeViewers", state.activeViewers)
            put("singleHardwareEncodeActive", state.singleHardwareEncodeActive)
            if (state.recordingStartedAtMs != null) {
                put("recordingStartedAtMs", state.recordingStartedAtMs)
            } else {
                put("recordingStartedAtMs", JSONObject.NULL)
            }
            put("lastSavedFile", state.lastSavedFile ?: JSONObject.NULL)
            put("lastError", state.lastError ?: JSONObject.NULL)
        }.toString()
    }

    fun encodeCommandResponse(
        ok: Boolean,
        command: String,
        message: String? = null
    ): String {
        return JSONObject().apply {
            put("type", if (ok) "ACK" else "ERROR")
            put("ok", ok)
            put("command", command)
            if (message != null) {
                put("message", message)
            }
        }.toString()
    }
}
