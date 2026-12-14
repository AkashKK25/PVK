package com.parakeet.voicekeyboard.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { IDLE, STARTING, DOWNLOADING, EXTRACTING, DONE, ERROR, CANCELLED }

/**
 * Snapshot of the one model operation that can run at a time. The service writes it, the setup
 * screen only renders it, so the panel is always correct after rotation or returning to the app.
 */
data class DownloadState(
    val modelId: String? = null,
    val phase: Phase = Phase.IDLE,
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val message: String = "",
) {
    val isBusy: Boolean
        get() = phase == Phase.STARTING || phase == Phase.DOWNLOADING || phase == Phase.EXTRACTING

    val percent: Int
        get() = if (totalBytes > 0L) ((doneBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

object DownloadStateHolder {
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    val current: DownloadState
        get() = _state.value

    fun set(newState: DownloadState) {
        _state.value = newState
    }

    fun update(block: (DownloadState) -> DownloadState) {
        _state.update(block)
    }
}
