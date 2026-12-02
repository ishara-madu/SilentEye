package com.pixeleye.silenteye.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteProtocolTest {

    @Test
    fun parseCommand_parsesAllValidRemoteCommands() {
        assertEquals(
            RemoteCommand.StartRecord,
            RemoteProtocol.parseCommand("""{"command":"START_RECORD"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.StopRecord,
            RemoteProtocol.parseCommand("""{"command":"STOP_RECORD"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SwitchCamera,
            RemoteProtocol.parseCommand("""{"command":"SWITCH_CAMERA"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetCamera(CameraFacing.FRONT),
            RemoteProtocol.parseCommand("""{"command":"SET_CAMERA","facing":"front"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetZoom(2.5f),
            RemoteProtocol.parseCommand("""{"command":"SET_ZOOM","zoom":2.5}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetRecordConfig(StreamResolution.HIGH, 60),
            RemoteProtocol.parseCommand("""{"command":"SET_RECORD_CONFIG","resolution":"HIGH","fps":60}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetPreviewQuality(PreviewQuality.ECO_KEYFRAMES),
            RemoteProtocol.parseCommand("""{"command":"SET_PREVIEW_QUALITY","quality":"ECO_KEYFRAMES"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetPreviewQuality(PreviewQuality.MEDIUM_480P),
            RemoteProtocol.parseCommand("""{"command":"SET_PREVIEW_QUALITY","quality":"MEDIUM_480P"}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetNightMode(true),
            RemoteProtocol.parseCommand("""{"command":"SET_NIGHT_MODE","enabled":true}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetIso(800),
            RemoteProtocol.parseCommand("""{"command":"SET_ISO","iso":800}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetAutoFocus(false),
            RemoteProtocol.parseCommand("""{"command":"SET_AUTO_FOCUS","enabled":false}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetCameraPower(false),
            RemoteProtocol.parseCommand("""{"command":"SET_CAMERA_POWER","enabled":false}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetScreenBrightness(15),
            RemoteProtocol.parseCommand("""{"command":"SET_SCREEN_BRIGHTNESS","brightness":15}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetAudioEnabled(false),
            RemoteProtocol.parseCommand("""{"command":"SET_AUDIO_ENABLED","enabled":false}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetLiveAudioEnabled(true),
            RemoteProtocol.parseCommand("""{"command":"SET_LIVE_AUDIO_ENABLED","enabled":true}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetEv(1.5f),
            RemoteProtocol.parseCommand("""{"command":"SET_EV","ev":1.5}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.SetStabilization(true),
            RemoteProtocol.parseCommand("""{"command":"SET_STABILIZATION","enabled":true}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.FocusAt(0.25f, 0.75f),
            RemoteProtocol.parseCommand("""{"command":"FOCUS_AT","x":0.25,"y":0.75}""").getOrThrow()
        )
        assertEquals(
            RemoteCommand.Ping,
            RemoteProtocol.parseCommand("""{"command":"PING"}""").getOrThrow()
        )
    }

    @Test
    fun parseCommand_rejectsInvalidPayloads() {
        assertTrue(RemoteProtocol.parseCommand("""{}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"EXPLODE"}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"SET_ZOOM","zoom":0}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"SET_CAMERA","facing":"LEFT"}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"SET_RECORD_CONFIG","resolution":"4K","fps":60}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"SET_RECORD_CONFIG","resolution":"HIGH","fps":120}""").isFailure)
        assertTrue(RemoteProtocol.parseCommand("""{"command":"FOCUS_AT","x":1.5,"y":0.5}""").isFailure)
    }

    @Test
    fun encodeState_includesExpectedFields() {
        val state = SilentEyeState(
            status = ServerStatus.RECORDING,
            ipAddress = "192.168.1.42",
            port = 8080,
            lensFacing = CameraFacing.BACK,
            zoomRatio = 1.75f,
            minZoomRatio = 1.0f,
            maxZoomRatio = 8.0f,
            recordResolution = StreamResolution.HIGH,
            recordFps = 60,
            actualFps = 60,
            previewQuality = PreviewQuality.DIRECT,
            supportedFps = listOf(15, 24, 30, 60),
            sensorOrientation = 90,
            audioEnabled = true,
            activeViewers = 2,
            singleHardwareEncodeActive = true,
            recordingStartedAtMs = 123456L,
            lastSavedFile = "SilentEye_20261202_040000.mp4",
            lastError = null
        )

        val json = JSONObject(RemoteProtocol.encodeState(state, event = "Recording started"))
        assertEquals("STATE", json.getString("type"))
        assertEquals("Recording started", json.getString("event"))
        assertEquals("RECORDING", json.getString("status"))
        assertTrue(json.getBoolean("recording"))
        assertEquals("BACK", json.getString("lensFacing"))
        assertEquals(1.75, json.getDouble("zoomRatio"), 0.001)
        assertEquals("HIGH", json.getString("recordResolution"))
        assertEquals("1080p", json.getString("recordResolutionLabel"))
        assertEquals(60, json.getInt("recordFps"))
        assertEquals(60, json.getInt("actualFps"))
        assertEquals("DIRECT", json.getString("previewQuality"))
        assertTrue(json.getBoolean("singleHardwareEncodeActive"))
        assertEquals(2, json.getInt("activeViewers"))
        assertEquals("SilentEye_20261202_040000.mp4", json.getString("lastSavedFile"))
        assertFalse(json.isNull("recordingStartedAtMs"))
    }
}
