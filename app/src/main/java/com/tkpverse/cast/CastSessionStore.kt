package com.tkpverse.cast

import android.net.Uri
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.RemoteVideoTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Credenciales efímeras de conexión mantenidas exclusivamente en RAM.
 * Nunca se persisten en SharedPreferences, archivos ni logs.
 *
 * Los campos [role], [mode] y [metadata] son opcionales y se populan solo
 * si el backend de TKPverse los incluye en la respuesta de cast-exchange.
 */
data class PendingCastSession(
    val token: String,
    val url: String,
    val roomName: String,
    val identity: String,
    val roomTitle: String,
    val selectedMode: CastMode = CastMode.PLAYER,
    val role: String? = null,
    val mode: String? = null,
    val metadata: String? = null,
)

data class GameFeedState(
    val track: RemoteVideoTrack? = null,
    val label: String? = null,
)

data class MicMeterState(
    val level: Float = 0f,
    val isSpeaking: Boolean = false,
)

enum class ScreenOrientationMode(val id: String) {
    AUTO("auto"),
    FORCE_LANDSCAPE("force_landscape");

    companion object {
        fun fromId(raw: String?): ScreenOrientationMode {
            return entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

sealed interface CastUiState {
    data class Idle(
        val statusMessage: String? = null,
        val isError: Boolean = false,
    ) : CastUiState

    data class Connecting(
        val roomTitle: String,
        val mode: CastMode = CastMode.PLAYER,
    ) : CastUiState

    data class Live(
        val roomTitle: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val mode: CastMode = CastMode.PLAYER,
        val isMicMuted: Boolean = false,
        val isCameraEnabled: Boolean = false,
        val isFrontCamera: Boolean = true,
        val backgroundMode: CasterBackgroundMode = CasterBackgroundMode.NONE,
        val hasCustomBackground: Boolean = false,
        val miniCameraEnabled: Boolean = false,
        val cameraFormat: CasterCameraFormat = CasterCameraFormat.LANDSCAPE_16_9,
        val noiseSuppressionEnabled: Boolean = true,
        val audioOutputPreference: CastAudioOutputPreference = CastAudioOutputPreference.SPEAKER,
        val audioRoute: AudioRouteInfo = AudioRouteInfo(),
    ) : CastUiState

    data class Stopping(
        val mode: CastMode = CastMode.PLAYER,
    ) : CastUiState
}

object CastSessionStore {
    @Volatile
    private var pendingSession: PendingCastSession? = null

    private val _uiState = MutableStateFlow<CastUiState>(CastUiState.Idle())
    val uiState: StateFlow<CastUiState> = _uiState.asStateFlow()

    private val _activeRoom = MutableStateFlow<Room?>(null)
    val activeRoom: StateFlow<Room?> = _activeRoom.asStateFlow()

    private val _localCameraTrack = MutableStateFlow<LocalVideoTrack?>(null)
    val localCameraTrack: StateFlow<LocalVideoTrack?> = _localCameraTrack.asStateFlow()

    private val _gameFeed = MutableStateFlow(GameFeedState())
    val gameFeed: StateFlow<GameFeedState> = _gameFeed.asStateFlow()

    private val _micMeter = MutableStateFlow(MicMeterState())
    val micMeter: StateFlow<MicMeterState> = _micMeter.asStateFlow()

    private val _gameVolume = MutableStateFlow(1.0f)
    val gameVolume: StateFlow<Float> = _gameVolume.asStateFlow()

    private val _backgroundMode = MutableStateFlow(CasterBackgroundMode.NONE)
    val backgroundMode: StateFlow<CasterBackgroundMode> = _backgroundMode.asStateFlow()

    private val _customBackgroundUri = MutableStateFlow<Uri?>(null)
    val customBackgroundUri: StateFlow<Uri?> = _customBackgroundUri.asStateFlow()

    private val _miniCameraEnabled = MutableStateFlow(false)
    val miniCameraEnabled: StateFlow<Boolean> = _miniCameraEnabled.asStateFlow()

    private val _cameraFormat = MutableStateFlow(CasterCameraFormat.LANDSCAPE_16_9)
    val cameraFormat: StateFlow<CasterCameraFormat> = _cameraFormat.asStateFlow()

    private val _noiseSuppressionEnabled = MutableStateFlow(true)
    val noiseSuppressionEnabled: StateFlow<Boolean> = _noiseSuppressionEnabled.asStateFlow()

    private val _audioOutputPreference = MutableStateFlow(CastAudioOutputPreference.SPEAKER)
    val audioOutputPreference: StateFlow<CastAudioOutputPreference> = _audioOutputPreference.asStateFlow()

    private val _screenOrientationMode = MutableStateFlow(ScreenOrientationMode.AUTO)
    val screenOrientationMode: StateFlow<ScreenOrientationMode> = _screenOrientationMode.asStateFlow()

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

    fun setActiveRoom(room: Room?) {
        _activeRoom.value = room
    }

    fun setLocalCameraTrack(track: LocalVideoTrack?) {
        _localCameraTrack.value = track
    }

    fun setGameFeed(track: RemoteVideoTrack?, label: String?) {
        _gameFeed.value = GameFeedState(track = track, label = label)
    }

    fun setMicMeter(level: Float, isSpeaking: Boolean) {
        val clamped = level.coerceIn(0f, 1f)
        _micMeter.value = MicMeterState(level = clamped, isSpeaking = isSpeaking)
    }

    fun setGameVolume(volume: Float) {
        _gameVolume.value = volume.coerceIn(0f, 1f)
    }

    fun setBackgroundMode(mode: CasterBackgroundMode) {
        _backgroundMode.value = mode
    }

    fun setCustomBackgroundUri(uri: Uri?) {
        _customBackgroundUri.value = uri
    }

    fun setMiniCameraEnabled(enabled: Boolean) {
        _miniCameraEnabled.value = enabled
    }

    fun setCameraFormat(format: CasterCameraFormat) {
        _cameraFormat.value = format
    }

    fun setNoiseSuppressionEnabled(enabled: Boolean) {
        _noiseSuppressionEnabled.value = enabled
    }

    fun setAudioOutputPreference(preference: CastAudioOutputPreference) {
        _audioOutputPreference.value = preference
    }

    fun setScreenOrientationMode(mode: ScreenOrientationMode) {
        _screenOrientationMode.value = mode
    }

    fun resetBoothMedia() {
        _gameFeed.value = GameFeedState()
        _micMeter.value = MicMeterState()
        _backgroundMode.value = CasterBackgroundMode.NONE
        _customBackgroundUri.value = null
        _miniCameraEnabled.value = false
        _cameraFormat.value = CasterCameraFormat.LANDSCAPE_16_9
        _noiseSuppressionEnabled.value = true
        _audioOutputPreference.value = CastAudioOutputPreference.SPEAKER
        _localCameraTrack.value = null
        _activeRoom.value = null
    }
}
