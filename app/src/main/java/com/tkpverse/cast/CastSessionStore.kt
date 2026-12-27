package com.tkpverse.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Credenciales efímeras de conexión mantenidas exclusivamente en RAM.
 * Nunca se persisten en SharedPreferences, archivos ni logs.
 */
data class PendingCastSession(
    val token: String,
    val url: String,
    val roomName: String,
    val identity: String,
    val roomTitle: String,
)

sealed interface CastUiState {
    data class Idle(
        val statusMessage: String? = null,
        val isError: Boolean = false,
    ) : CastUiState

    data class Connecting(
        val roomTitle: String,
    ) : CastUiState

    data class Live(
        val roomTitle: String,
        val width: Int,
        val height: Int,
        val fps: Int,
    ) : CastUiState

    data object Stopping : CastUiState
}

object CastSessionStore {
    @Volatile
    private var pendingSession: PendingCastSession? = null

    private val _uiState = MutableStateFlow<CastUiState>(CastUiState.Idle())
    val uiState: StateFlow<CastUiState> = _uiState.asStateFlow()

    fun setPending(session: PendingCastSession) {
        pendingSession = session
    }

    fun consumePending(): PendingCastSession? {
        val current = pendingSession
        pendingSession = null
        return current
    }

    fun clearPending() {
        pendingSession = null
    }

    fun setState(state: CastUiState) {
        _uiState.value = state
    }
}
