package com.aibyjohannes.alfred.notifications

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AlfredSessionStatus {
    IDLE,
    WORKING,
    WAITING_FOR_ANSWER
}

/**
 * In-process coordinator between the active Alfred UI/ViewModel session and
 * [AlfredSessionService], allowing background-safe notification status updates
 * and clean Termux-style session shutdown.
 */
object AlfredSessionController {
    private val _status = MutableStateFlow(AlfredSessionStatus.IDLE)
    val status: StateFlow<AlfredSessionStatus> = _status.asStateFlow()

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    private val _exitRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val exitRequests: SharedFlow<Unit> = _exitRequests.asSharedFlow()

    fun updateStatus(status: AlfredSessionStatus) {
        _status.value = status
    }

    internal fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    internal fun requestExit() {
        _status.value = AlfredSessionStatus.IDLE
        _exitRequests.tryEmit(Unit)
    }

    internal fun resetForTesting() {
        _status.value = AlfredSessionStatus.IDLE
        _isServiceRunning.value = false
    }
}
