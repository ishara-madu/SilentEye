package com.pixeleye.silenteye.server

import com.pixeleye.silenteye.model.SilentEyeState
import com.pixeleye.silenteye.model.SilentEyeStateStore
import java.nio.ByteBuffer

/**
 * JNI bridge into the Rust `silenteye_core` native library (`Axum` HTTP/WebSocket server +
 * `fMP4` packager).
 */
object RustServerBridge {

    init {
        System.loadLibrary("silenteye_core")
    }

    interface NativeCallback {
        fun onRemoteCommand(jsonCommand: String): String
        fun onViewerCountChanged(viewerCount: Int)
        fun onRequestKeyFrame()
    }

    fun startServer(port: Int, html: String, logoBytes: ByteArray, callback: NativeCallback): Boolean {
        return nativeStartServer(port, html, logoBytes, callback)
    }

    fun stopServer() {
        nativeStopServer()
    }

    fun updateState(state: SilentEyeState, encodeJson: (SilentEyeState) -> String) {
        nativeUpdateState(encodeJson(state))
    }

    fun pushAck(ackJson: String) {
        nativePushAck(ackJson)
    }

    fun configureStream(
        width: Int,
        height: Int,
        fps: Int,
        ecoKeyframesOnly: Boolean,
        resetStream: Boolean
    ) {
        nativeConfigureStream(width, height, fps, ecoKeyframesOnly, resetStream)
    }

    fun pushVideoBuffer(
        buffer: ByteBuffer,
        offset: Int,
        size: Int,
        ptsUs: Long,
        isConfig: Boolean,
        isKeyframe: Boolean
    ) {
        if (size <= 0) return
        if (buffer.isDirect) {
            nativePushDirectVideoBuffer(buffer, offset, size, ptsUs, isConfig, isKeyframe)
        } else {
            val copy = ByteArray(size)
            val savedPos = buffer.position()
            buffer.position(offset)
            buffer.get(copy, 0, size)
            buffer.position(savedPos)
            nativePushVideoBytes(copy, size, ptsUs, isConfig, isKeyframe)
        }
    }

    fun updateViewerCount(count: Int) {
        SilentEyeStateStore.update { it.copy(activeViewers = count) }
    }

    fun pushAudioPcm(data: ByteArray, size: Int) {
        if (size <= 0) return
        nativePushAudioPcm(data, size)
    }

    @JvmStatic
    private external fun nativeStartServer(
        port: Int,
        html: String,
        logoBytes: ByteArray,
        callback: NativeCallback
    ): Boolean

    @JvmStatic
    private external fun nativeStopServer()

    @JvmStatic
    private external fun nativeUpdateState(stateJson: String)

    @JvmStatic
    private external fun nativePushAck(ackJson: String)

    @JvmStatic
    private external fun nativeConfigureStream(
        width: Int,
        height: Int,
        fps: Int,
        ecoKeyframesOnly: Boolean,
        resetStream: Boolean
    )

    @JvmStatic
    private external fun nativePushDirectVideoBuffer(
        directBuf: ByteBuffer,
        offset: Int,
        size: Int,
        ptsUs: Long,
        isConfig: Boolean,
        isKeyframe: Boolean
    )

    @JvmStatic
    private external fun nativePushVideoBytes(
        data: ByteArray,
        size: Int,
        ptsUs: Long,
        isConfig: Boolean,
        isKeyframe: Boolean
    )

    @JvmStatic
    private external fun nativePushAudioPcm(
        data: ByteArray,
        size: Int
    )
}
