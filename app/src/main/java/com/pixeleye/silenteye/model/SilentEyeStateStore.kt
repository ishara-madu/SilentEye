package com.pixeleye.silenteye.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide reactive state holder shared between [com.pixeleye.silenteye.service.SilentEyeService],
 * [com.pixeleye.silenteye.server.LocalCameraServer], and [com.pixeleye.silenteye.ui.MainActivity].
 */
object SilentEyeStateStore {
    private val _state = MutableStateFlow(SilentEyeState())
    val state: StateFlow<SilentEyeState> = _state.asStateFlow()

    fun update(transform: (SilentEyeState) -> SilentEyeState) {
        _state.update(transform)
    }

    fun resetToIdle(ipAddress: String, port: Int) {
        _state.update {
            SilentEyeState(
                status = ServerStatus.IDLE,
                ipAddress = ipAddress,
                port = port,
                lastSavedFile = it.lastSavedFile
            )
        }
    }
}
