package com.tkpverse.cast

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalScreencastVideoTrack
import io.livekit.android.room.track.LocalTrackPublication
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoCodec
import io.livekit.android.room.track.VideoEncoding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import livekit.org.webrtc.AudioTrackSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Foreground Service de TKP Cast compatible con Android 14+ (API 34+):
 * - [CastMode.PLAYER]: solo `mediaProjection`, captura de pantalla H.264 720p@30fps sin audio (flujo intacto).
 * - [CastMode.CASTER]: `camera|microphone`, cámara 720p@30fps H.264 + mic (AEC/NS/AGC) y suscripción al juego.
 * - [CastMode.CO_CASTER]: solo `microphone`, audio con AEC/NS/AGC y suscripción al juego.
 */
class ScreenShareService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stopping = AtomicBoolean(false)

    private var activeMode: CastMode = CastMode.PLAYER

    @Volatile
    private var screenOrientationMode: ScreenOrientationMode = ScreenOrientationMode.AUTO

    @Volatile
    private var lastCaptureWidth: Int = 0

    @Volatile
    private var lastCaptureHeight: Int = 0

    private var activePlayerRoomTitle: String = ""
    private var displayListenerRegistered: Boolean = false
    private var orientationUpdateJob: Job? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                scheduleScreenCaptureFormatUpdate()
            }
        }
    }

    private var room: Room? = null
    private var screencastTrack: LocalScreencastVideoTrack? = null
    private var cameraTrack: LocalVideoTrack? = null
    private var cameraPublication: LocalTrackPublication? = null
    private var casterBackgroundProcessor: CasterBackgroundProcessor? = null
    private var micTrack: LocalAudioTrack? = null
    private var micPublication: LocalTrackPublication? = null
    private var audioRouter: CastAudioRouter? = null

    private val remoteAudioTracks = ConcurrentHashMap<String, RemoteAudioTrack>()

    @Volatile
    private var isMicMuted: Boolean = false

    @Volatile
    private var isCameraEnabled: Boolean = false

    @Volatile
    private var isFrontCamera: Boolean = true

    @Volatile
    private var currentAudioRoute: AudioRouteInfo = AudioRouteInfo()

    @Volatile
    private var noiseSuppressionEnabled: Boolean = true

    @Volatile
    private var currentCameraFormat: CasterCameraFormat = CasterCameraFormat.LANDSCAPE_16_9

    @Volatile
    private var currentAudioOutputPreference: CastAudioOutputPreference = CastAudioOutputPreference.SPEAKER

    @Volatile
    private var miniCameraEnabled: Boolean = false

    @Volatile
    private var customBackgroundUri: Uri? = null

    private var customBgLoadJob: Job? = null

    @Volatile
    private var smoothedMicLevel: Float = 0f

    private val lastMicEmitMs = AtomicLong(0L)
    private val lastMicSinkMs = AtomicLong(0L)

    private var eventCollectorJob: Job? = null
    private var startJob: Job? = null

    private val localAudioSink = object : AudioTrackSink {
        override fun onData(
            audioData: ByteBuffer?,
            bitsPerSample: Int,
            sampleRate: Int,
            numberOfChannels: Int,
            numberOfFrames: Int,
            absoluteCaptureTimestampMs: Long,
        ) {
            if (audioData == null || bitsPerSample != 16 || isMicMuted || stopping.get()) return
            val now = SystemClock.elapsedRealtime()
            lastMicSinkMs.set(now)
            val prevEmit = lastMicEmitMs.get()
            if (now - prevEmit < MIC_LEVEL_THROTTLE_MS) return
            if (!lastMicEmitMs.compareAndSet(prevEmit, now)) return

            val duplicate = audioData.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val sampleCount = duplicate.remaining() / 2
            if (sampleCount <= 0) return

            var sumSquares = 0.0
            for (i in 0 until sampleCount) {
                val sample = duplicate.short.toDouble() / 32768.0
                sumSquares += sample * sample
            }
            val rms = sqrt(sumSquares / sampleCount)
            val normalized = (rms * MIC_RMS_GAIN).toFloat().coerceIn(0f, 1f)
            val smoothed = (smoothedMicLevel * 0.45f) + (normalized * 0.55f)
            smoothedMicLevel = smoothed
            CastSessionStore.setMicMeter(
                level = smoothed,
                isSpeaking = smoothed >= SPEAKING_THRESHOLD,
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                val stopMsg = if (activeMode.isBoothMode) {
                    getString(R.string.status_booth_stopped)
                } else {
                    getString(R.string.status_stopped)
                }
                stopSession(
                    message = stopMsg,
                    isError = false,
                    bringHome = false,
                )
                START_NOT_STICKY
            }

            ACTION_TOGGLE_MIC -> {
                handleToggleMic()
                START_NOT_STICKY
            }

            ACTION_TOGGLE_CAMERA -> {
                handleToggleCamera()
                START_NOT_STICKY
            }

            ACTION_SWITCH_CAMERA -> {
                handleSwitchCamera()
                START_NOT_STICKY
            }

            ACTION_SET_BACKGROUND_MODE -> {
                val bgMode = CasterBackgroundMode.fromId(intent.getStringExtra(EXTRA_BACKGROUND_MODE))
                handleSetBackgroundMode(bgMode)
                START_NOT_STICKY
            }

            ACTION_SET_CUSTOM_BACKGROUND -> {
                val rawUri = intent.getStringExtra(EXTRA_CUSTOM_BG_URI)
                handleSetCustomBackground(rawUri)
                START_NOT_STICKY
            }

            ACTION_SET_MINI_CAMERA -> {
                val enabled = intent.getBooleanExtra(EXTRA_MINI_CAMERA, false)
                handleSetMiniCamera(enabled)
                START_NOT_STICKY
            }

            ACTION_SET_CAMERA_FORMAT -> {
                val format = CasterCameraFormat.fromId(intent.getStringExtra(EXTRA_CAMERA_FORMAT))
                handleSetCameraFormat(format)
                START_NOT_STICKY
            }

            ACTION_SET_NOISE_SUPPRESSION -> {
                val enabled = intent.getBooleanExtra(EXTRA_NOISE_SUPPRESSION, true)
                handleSetNoiseSuppression(enabled)
                START_NOT_STICKY
            }

            ACTION_SET_AUDIO_OUTPUT -> {
                val pref = CastAudioOutputPreference.fromId(intent.getStringExtra(EXTRA_AUDIO_OUTPUT))
                handleSetAudioOutput(pref)
                START_NOT_STICKY
            }

            ACTION_SET_GAME_VOLUME -> {
                val volume = intent.getFloatExtra(EXTRA_VOLUME, 1.0f).coerceIn(0f, 1f)
                handleSetGameVolume(volume)
                START_NOT_STICKY
            }

            ACTION_START -> handleStartAction(intent)

            else -> {
                if (room == null && startJob?.isActive != true) {
                    stopSelf()
                }
                START_NOT_STICKY
            }
        }
    }

    private fun handleStartAction(intent: Intent): Int {
        val mode = CastMode.fromIntentValue(intent.getStringExtra(EXTRA_MODE))
        val session = CastSessionStore.consumePending()
        val initialTitle = session?.roomTitle ?: getString(R.string.app_name)

        if (
            !promoteToForeground(
                notification = buildNotification(
                    title = initialTitle,
                    text = getString(R.string.notif_connecting),
                    mode = mode,
                ),
                mode = mode,
            )
        ) {
            CastSessionStore.clearPending()
            CastSessionStore.setState(
                CastUiState.Idle(
                    statusMessage = getString(R.string.error_foreground_service),
                    isError = true,
                ),
            )
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(
            intent,
            EXTRA_RESULT_DATA,
            Intent::class.java,
        )

        if (session == null) {
            val missingMsg = if (mode.requiresMediaProjection) {
                getString(R.string.error_missing_projection)
            } else {
                getString(R.string.error_missing_session)
            }
            stopSession(
                message = missingMsg,
                isError = true,
                bringHome = true,
            )
            return START_NOT_STICKY
        }

        if (mode.requiresMediaProjection && (resultCode != Activity.RESULT_OK || resultData == null)) {
            stopSession(
                message = getString(R.string.error_missing_projection),
                isError = true,
                bringHome = true,
            )
            return START_NOT_STICKY
        }

        if (startJob?.isActive == true) {
            return START_NOT_STICKY
        }

        stopping.set(false)
        activeMode = mode
        val requestedOrientation = if (intent.hasExtra(EXTRA_SCREEN_ORIENTATION)) {
            ScreenOrientationMode.fromId(intent.getStringExtra(EXTRA_SCREEN_ORIENTATION))
        } else {
            CastSessionStore.screenOrientationMode.value
        }
        screenOrientationMode = requestedOrientation
        if (mode == CastMode.PLAYER) {
            CastSessionStore.setScreenOrientationMode(requestedOrientation)
        }
        activePlayerRoomTitle = session.roomTitle
        lastCaptureWidth = 0
        lastCaptureHeight = 0
        unregisterDisplayListener()
        isMicMuted = false
        isCameraEnabled = mode.usesCamera
        isFrontCamera = true
        noiseSuppressionEnabled = true
        currentCameraFormat = CasterCameraFormat.LANDSCAPE_16_9
        currentAudioOutputPreference = CastAudioOutputPreference.SPEAKER
        customBgLoadJob?.cancel()
        customBgLoadJob = null
        customBackgroundUri = null
        miniCameraEnabled = false
        CastSessionStore.setBackgroundMode(CasterBackgroundMode.NONE)
        CastSessionStore.setCustomBackgroundUri(null)
        CastSessionStore.setMiniCameraEnabled(false)
        CastSessionStore.setCameraFormat(CasterCameraFormat.LANDSCAPE_16_9)
        CastSessionStore.setNoiseSuppressionEnabled(true)
        CastSessionStore.setAudioOutputPreference(CastAudioOutputPreference.SPEAKER)
        smoothedMicLevel = 0f
        lastMicEmitMs.set(0L)
        lastMicSinkMs.set(0L)

        CastSessionStore.setState(
            CastUiState.Connecting(
                roomTitle = session.roomTitle,
                mode = mode,
            ),
        )

        startJob = serviceScope.launch {
            if (mode == CastMode.PLAYER) {
                startPlayerBroadcast(session, requireNotNull(resultData))
            } else {
                startBoothBroadcast(session, mode)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Flujo original de Modo Jugador (MediaProjection, solo video H.264, sin audio ni autoSubscribe).
     */
    private suspend fun startPlayerBroadcast(
        session: PendingCastSession,
        resultData: Intent,
    ) {
        try {
            val createdRoom = LiveKit.create(
                appContext = applicationContext,
                options = RoomOptions(
                    adaptiveStream = false,
                    dynacast = false,
                ),
            )
            room = createdRoom

            eventCollectorJob = serviceScope.launch {
                createdRoom.events.collect { event ->
                    when (event) {
                        is RoomEvent.Disconnected -> {
                            if (!stopping.get()) {
                                val (msg, isErr) = describeDisconnectReason(event.reason)
                                stopSession(
                                    message = msg,
                                    isError = isErr,
                                    bringHome = true,
                                )
                            }
                        }

                        else -> Unit
                    }
                }
            }

            // Sin autoSubscribe: el teléfono solo publica pantalla y ahorra red/CPU.
            createdRoom.connect(
                url = session.url,
                token = session.token,
                options = ConnectOptions(autoSubscribe = false),
            )

            if (stopping.get()) return

            // Calcular dimensiones justo antes de crear el capturador para reflejar la orientación real tras conectar.
            val captureParams = computeCaptureParams(screenOrientationMode)
            lastCaptureWidth = captureParams.width
            lastCaptureHeight = captureParams.height

            val trackOptions = LocalVideoTrackOptions(
                isScreencast = true,
                captureParams = captureParams,
            )

            val track = createdRoom.localParticipant.createScreencastTrack(
                name = SCREEN_TRACK_NAME,
                mediaProjectionPermissionResultData = resultData,
                options = trackOptions,
                onStop = {
                    if (!stopping.get()) {
                        stopSession(
                            message = getString(R.string.status_projection_revoked),
                            isError = false,
                            bringHome = true,
                        )
                    }
                },
            )
            screencastTrack = track
            track.startCapture()

            if (stopping.get()) return

            val publishOptions = VideoTrackPublishOptions(
                name = SCREEN_TRACK_NAME,
                videoCodec = VideoCodec.H264.codecName,
                simulcast = false,
                videoEncoding = VideoEncoding(
                    maxBitrate = MAX_BITRATE_BPS,
                    maxFps = MAX_FPS,
                ),
                source = Track.Source.SCREEN_SHARE,
            )

            val published = createdRoom.localParticipant.publishVideoTrack(
                track = track,
                options = publishOptions,
            )
            if (!published) {
                throw IllegalStateException("No se pudo publicar la pista de pantalla.")
            }

            if (stopping.get()) return

            CastSessionStore.setState(
                CastUiState.Live(
                    roomTitle = session.roomTitle,
                    width = captureParams.width,
                    height = captureParams.height,
                    fps = captureParams.maxFps,
                    mode = CastMode.PLAYER,
                ),
            )
            updateNotification(
                title = session.roomTitle,
                text = getString(
                    R.string.notif_live_format,
                    captureParams.width,
                    captureParams.height,
                    captureParams.maxFps,
                ),
                mode = CastMode.PLAYER,
            )

            // Solo escuchar rotación cuando el modo elegido es Auto; Forzar Horizontal queda fijo en 1280×720.
            if (screenOrientationMode == ScreenOrientationMode.AUTO) {
                registerDisplayListener()
            }
        } catch (_: SecurityException) {
            stopSession(
                message = getString(R.string.error_projection_denied),
                isError = true,
                bringHome = true,
            )
        } catch (_: Exception) {
            if (!stopping.get()) {
                stopSession(
                    message = getString(R.string.error_broadcast_failed),
                    isError = true,
                    bringHome = true,
                )
            }
        }
    }

    /**
     * Flujo de Cabina para Modo Caster (Cámara 720p@30fps H.264 + Mic) y Co-Caster (Solo Voz).
     */
    private suspend fun startBoothBroadcast(
        session: PendingCastSession,
        mode: CastMode,
    ) {
        try {
            val router = CastAudioRouter(applicationContext) { routeInfo ->
                currentAudioRoute = routeInfo
                currentAudioOutputPreference = routeInfo.effectivePreference
                CastSessionStore.setAudioOutputPreference(routeInfo.effectivePreference)
                publishBoothLiveStateIfActive()
            }
            audioRouter = router

            val audioCaptureDefaults = LocalAudioTrackOptions(
                echoCancellation = true,
                noiseSuppression = noiseSuppressionEnabled,
                autoGainControl = true,
            )

            val createdRoom = LiveKit.create(
                appContext = applicationContext,
                options = RoomOptions(
                    adaptiveStream = false,
                    dynacast = false,
                    audioTrackCaptureDefaults = audioCaptureDefaults,
                ),
                overrides = LiveKitOverrides(
                    audioOptions = AudioOptions(
                        audioHandler = router.createAudioSwitchHandler(),
                    ),
                ),
            )
            room = createdRoom

            eventCollectorJob = serviceScope.launch {
                createdRoom.events.collect { event ->
                    when (event) {
                        is RoomEvent.Disconnected -> {
                            if (!stopping.get()) {
                                val (msg, isErr) = describeDisconnectReason(event.reason)
                                stopSession(
                                    message = msg,
                                    isError = isErr,
                                    bringHome = true,
                                )
                            }
                        }

                        is RoomEvent.TrackSubscribed -> {
                            val track = event.track
                            if (track is RemoteAudioTrack) {
                                track.sid?.let { remoteAudioTracks[it] = track }
                                applyVolumeToTrack(track, CastSessionStore.gameVolume.value)
                            } else if (track is RemoteVideoTrack) {
                                refreshGameVideoFeed(createdRoom)
                            }
                        }

                        is RoomEvent.TrackUnsubscribed -> {
                            val track = event.track
                            if (track is RemoteAudioTrack) {
                                track.sid?.let { remoteAudioTracks.remove(it) }
                            } else if (track is RemoteVideoTrack) {
                                refreshGameVideoFeed(createdRoom)
                            }
                        }

                        is RoomEvent.TrackMuted,
                        is RoomEvent.TrackUnmuted,
                        is RoomEvent.ParticipantConnected,
                        is RoomEvent.ParticipantDisconnected,
                        -> refreshGameVideoFeed(createdRoom)

                        is RoomEvent.ActiveSpeakersChanged -> {
                            // Respaldo de indicador si algún dispositivo no reporta PCM local.
                            val now = SystemClock.elapsedRealtime()
                            if (!isMicMuted && now - lastMicSinkMs.get() > MIC_SINK_FALLBACK_MS) {
                                val localSid = createdRoom.localParticipant.sid
                                val localSpeaker = event.speakers.firstOrNull { it.sid == localSid }
                                if (localSpeaker != null) {
                                    CastSessionStore.setMicMeter(
                                        level = localSpeaker.audioLevel.coerceAtLeast(0.3f),
                                        isSpeaking = true,
                                    )
                                } else {
                                    CastSessionStore.setMicMeter(0f, false)
                                }
                            }
                        }

                        else -> Unit
                    }
                }
            }

            // autoSubscribe = true: el caster/co-caster recibe el video y audio del juego.
            createdRoom.connect(
                url = session.url,
                token = session.token,
                options = ConnectOptions(autoSubscribe = true),
            )

            if (stopping.get()) return

            router.start()
            CastSessionStore.setActiveRoom(createdRoom)
            syncExistingRemoteMedia(createdRoom)

            // Publicar pista de micrófono (Caster y Co-Caster).
            val micTrackName = mode.micTrackName ?: DEFAULT_MIC_TRACK_NAME
            val createdMic = createdRoom.localParticipant.createAudioTrack(
                name = micTrackName,
                options = audioCaptureDefaults,
            )
            micTrack = createdMic
            createdMic.addSink(localAudioSink)

            val audioPublishOptions = AudioTrackPublishOptions(
                name = micTrackName,
                audioBitrate = CASTER_AUDIO_BITRATE_BPS,
                dtx = true,
                red = true,
                source = Track.Source.MICROPHONE,
            )
            val audioPublished = createdRoom.localParticipant.publishAudioTrack(
                track = createdMic,
                options = audioPublishOptions,
            )
            if (!audioPublished) {
                throw IllegalStateException("No se pudo publicar la pista de micrófono.")
            }
            micPublication = createdRoom.localParticipant.getTrackPublication(Track.Source.MICROPHONE)

            if (stopping.get()) return

            // Publicar cámara 720p @ 30fps H.264 únicamente en Modo Caster.
            if (mode.usesCamera) {
                val cameraTrackName = mode.cameraTrackName ?: DEFAULT_CAMERA_TRACK_NAME
                val cameraCaptureParams = VideoCaptureParameter(
                    width = CASTER_VIDEO_WIDTH,
                    height = CASTER_VIDEO_HEIGHT,
                    maxFps = CASTER_VIDEO_FPS,
                )
                val cameraOptions = LocalVideoTrackOptions(
                    isScreencast = false,
                    position = CameraPosition.FRONT,
                    captureParams = cameraCaptureParams,
                )
                val backgroundProcessor = CasterBackgroundProcessor().apply {
                    setBackgroundMode(CastSessionStore.backgroundMode.value)
                    setCameraFormat(currentCameraFormat)
                }
                casterBackgroundProcessor = backgroundProcessor
                val createdCamera = createdRoom.localParticipant.createVideoTrack(
                    name = cameraTrackName,
                    options = cameraOptions,
                    videoProcessor = backgroundProcessor,
                )
                cameraTrack = createdCamera
                createdCamera.startCapture()

                if (stopping.get()) return

                val cameraPublishOptions = VideoTrackPublishOptions(
                    name = cameraTrackName,
                    videoCodec = VideoCodec.H264.codecName,
                    simulcast = false,
                    videoEncoding = VideoEncoding(
                        maxBitrate = CASTER_VIDEO_BITRATE_BPS,
                        maxFps = CASTER_VIDEO_FPS,
                    ),
                    source = Track.Source.CAMERA,
                )
                val videoPublished = createdRoom.localParticipant.publishVideoTrack(
                    track = createdCamera,
                    options = cameraPublishOptions,
                )
                if (!videoPublished) {
                    throw IllegalStateException("No se pudo publicar la pista de cámara.")
                }
                cameraPublication = createdRoom.localParticipant.getTrackPublication(Track.Source.CAMERA)
                CastSessionStore.setLocalCameraTrack(createdCamera)
                isCameraEnabled = true
                isFrontCamera = true
            } else {
                isCameraEnabled = false
            }

            if (stopping.get()) return

            // Reforzar enrutamiento externo después de iniciar captura de micrófono.
            router.enforcePreferredRoute()

            CastSessionStore.setState(
                CastUiState.Live(
                    roomTitle = session.roomTitle,
                    width = if (mode.usesCamera) currentCameraFormat.outputWidth else 0,
                    height = if (mode.usesCamera) currentCameraFormat.outputHeight else 0,
                    fps = if (mode.usesCamera) CASTER_VIDEO_FPS else 0,
                    mode = mode,
                    isMicMuted = isMicMuted,
                    isCameraEnabled = isCameraEnabled,
                    isFrontCamera = isFrontCamera,
                    backgroundMode = CastSessionStore.backgroundMode.value,
                    hasCustomBackground = customBackgroundUri != null,
                    miniCameraEnabled = miniCameraEnabled,
                    cameraFormat = currentCameraFormat,
                    noiseSuppressionEnabled = noiseSuppressionEnabled,
                    audioOutputPreference = currentAudioOutputPreference,
                    audioRoute = currentAudioRoute,
                ),
            )
            updateNotification(
                title = session.roomTitle,
                text = if (mode == CastMode.CASTER) {
                    getString(R.string.notif_booth_caster_live)
                } else {
                    getString(R.string.notif_booth_co_caster_live)
                },
                mode = mode,
            )
        } catch (_: SecurityException) {
            stopSession(
                message = getString(R.string.error_booth_permission_denied),
                isError = true,
                bringHome = true,
            )
        } catch (_: Exception) {
            if (!stopping.get()) {
                stopSession(
                    message = getString(R.string.error_booth_failed),
                    isError = true,
                    bringHome = true,
                )
            }
        }
    }

    private fun handleToggleMic() {
        val activeRoom = room ?: return
        if (!activeMode.usesMicrophone || stopping.get()) return

        val nextMuted = !isMicMuted
        isMicMuted = nextMuted
        try {
            val pub = micPublication
                ?: activeRoom.localParticipant.getTrackPublication(Track.Source.MICROPHONE)
            micPublication = pub
            pub?.muted = nextMuted
        } catch (_: Exception) {
        }

        if (nextMuted) {
            smoothedMicLevel = 0f
            CastSessionStore.setMicMeter(0f, false)
        }
        publishBoothLiveStateIfActive()
    }

    private fun handleToggleCamera() {
        val activeRoom = room ?: return
        if (!activeMode.usesCamera || stopping.get()) return

        val nextEnabled = !isCameraEnabled
        isCameraEnabled = nextEnabled
        try {
            val pub = cameraPublication
                ?: activeRoom.localParticipant.getTrackPublication(Track.Source.CAMERA)
            cameraPublication = pub

            if (nextEnabled) {
                val activeBgMode = CastSessionStore.backgroundMode.value
                val savedUri = customBackgroundUri
                casterBackgroundProcessor?.setBackgroundMode(activeBgMode)
                casterBackgroundProcessor?.setCameraFormat(currentCameraFormat)
                cameraTrack?.startCapture()
                pub?.muted = false
                if (activeBgMode == CasterBackgroundMode.CUSTOM_IMAGE && savedUri != null) {
                    reloadCustomBackgroundIfNeeded(savedUri)
                }
            } else {
                customBgLoadJob?.cancel()
                customBgLoadJob = null
                pub?.muted = true
                cameraTrack?.stopCapture()
                casterBackgroundProcessor?.release()
            }
        } catch (_: Exception) {
        }
        publishBoothLiveStateIfActive()
    }

    private fun handleSwitchCamera() {
        if (!activeMode.usesCamera || !isCameraEnabled || stopping.get()) return
        val activeCamera = cameraTrack ?: return

        val nextFront = !isFrontCamera
        val targetPosition = if (nextFront) CameraPosition.FRONT else CameraPosition.BACK
        try {
            casterBackgroundProcessor?.resetMask()
            activeCamera.switchCamera(position = targetPosition)
            isFrontCamera = nextFront
            publishBoothLiveStateIfActive()
        } catch (_: Exception) {
        }
    }

    private fun handleSetBackgroundMode(bgMode: CasterBackgroundMode) {
        if (!activeMode.usesCamera || stopping.get()) return
        if (bgMode == CasterBackgroundMode.CUSTOM_IMAGE && customBackgroundUri == null) {
            return
        }
        CastSessionStore.setBackgroundMode(bgMode)
        casterBackgroundProcessor?.setBackgroundMode(bgMode)
        publishBoothLiveStateIfActive()
    }

    private fun handleSetCustomBackground(rawUri: String?) {
        if (!activeMode.usesCamera || stopping.get()) return
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        val uri = try {
            Uri.parse(trimmed)
        } catch (_: Exception) {
            Toast.makeText(applicationContext, R.string.error_custom_bg_load, Toast.LENGTH_SHORT).show()
            return
        }

        customBgLoadJob?.cancel()
        customBgLoadJob = serviceScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeCustomBackgroundBitmap(uri)
            }
            if (stopping.get() || !activeMode.usesCamera) {
                if (decoded != null && !decoded.isRecycled) {
                    decoded.recycle()
                }
                return@launch
            }
            if (decoded == null) {
                if (CastSessionStore.backgroundMode.value == CasterBackgroundMode.CUSTOM_IMAGE &&
                    customBackgroundUri == null
                ) {
                    CastSessionStore.setBackgroundMode(CasterBackgroundMode.NONE)
                    casterBackgroundProcessor?.setBackgroundMode(CasterBackgroundMode.NONE)
                }
                Toast.makeText(applicationContext, R.string.error_custom_bg_load, Toast.LENGTH_SHORT).show()
                publishBoothLiveStateIfActive()
                return@launch
            }

            customBackgroundUri = uri
            CastSessionStore.setCustomBackgroundUri(uri)
            casterBackgroundProcessor?.setCustomBackgroundBitmap(decoded)
            CastSessionStore.setBackgroundMode(CasterBackgroundMode.CUSTOM_IMAGE)
            casterBackgroundProcessor?.setBackgroundMode(CasterBackgroundMode.CUSTOM_IMAGE)
            publishBoothLiveStateIfActive()
        }
    }

    private fun reloadCustomBackgroundIfNeeded(uri: Uri) {
        customBgLoadJob?.cancel()
        customBgLoadJob = serviceScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeCustomBackgroundBitmap(uri)
            }
            if (stopping.get() || !activeMode.usesCamera || !isCameraEnabled) {
                if (decoded != null && !decoded.isRecycled) {
                    decoded.recycle()
                }
                return@launch
            }
            if (decoded != null) {
                casterBackgroundProcessor?.setCustomBackgroundBitmap(decoded)
            } else {
                customBackgroundUri = null
                CastSessionStore.setCustomBackgroundUri(null)
                CastSessionStore.setBackgroundMode(CasterBackgroundMode.NONE)
                casterBackgroundProcessor?.setBackgroundMode(CasterBackgroundMode.NONE)
                Toast.makeText(applicationContext, R.string.error_custom_bg_load, Toast.LENGTH_SHORT).show()
                publishBoothLiveStateIfActive()
            }
        }
    }

    private fun decodeCustomBackgroundBitmap(uri: Uri): Bitmap? {
        return try {
            val source = ImageDecoder.createSource(contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                val largest = max(w, h)
                if (largest > MAX_CUSTOM_BG_SIDE) {
                    val scale = MAX_CUSTOM_BG_SIDE.toFloat() / largest.toFloat()
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(2),
                        (h * scale).toInt().coerceAtLeast(2),
                    )
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleSetMiniCamera(enabled: Boolean) {
        if (!activeMode.usesCamera || stopping.get()) return
        miniCameraEnabled = enabled
        CastSessionStore.setMiniCameraEnabled(enabled)
        publishBoothLiveStateIfActive()
    }

    private fun handleSetCameraFormat(format: CasterCameraFormat) {
        if (!activeMode.usesCamera || stopping.get()) return
        currentCameraFormat = format
        CastSessionStore.setCameraFormat(format)
        casterBackgroundProcessor?.setCameraFormat(format)
        publishBoothLiveStateIfActive()
    }

    private fun handleSetNoiseSuppression(enabled: Boolean) {
        if (!activeMode.usesMicrophone || stopping.get()) return
        noiseSuppressionEnabled = enabled
        CastSessionStore.setNoiseSuppressionEnabled(enabled)
        try {
            micTrack?.applyOptions(
                LocalAudioTrackOptions(
                    echoCancellation = true,
                    noiseSuppression = enabled,
                    autoGainControl = true,
                ),
            )
        } catch (_: Exception) {
        }
        publishBoothLiveStateIfActive()
    }

    private fun handleSetAudioOutput(preference: CastAudioOutputPreference) {
        if (!activeMode.usesMicrophone || stopping.get()) return
        currentAudioOutputPreference = preference
        CastSessionStore.setAudioOutputPreference(preference)
        audioRouter?.setOutputPreference(preference)
        publishBoothLiveStateIfActive()
    }

    private fun handleSetGameVolume(volume: Float) {
        CastSessionStore.setGameVolume(volume)
        remoteAudioTracks.values.forEach { track ->
            applyVolumeToTrack(track, volume)
        }
    }

    private fun applyVolumeToTrack(track: RemoteAudioTrack, volume: Float) {
        try {
            track.setVolume(volume.coerceIn(0f, 1f).toDouble())
        } catch (_: Exception) {
        }
    }

    private fun syncExistingRemoteMedia(activeRoom: Room) {
        val volume = CastSessionStore.gameVolume.value
        for (participant in activeRoom.remoteParticipants.values) {
            for ((_, track) in participant.audioTrackPublications) {
                if (track is RemoteAudioTrack) {
                    track.sid?.let { remoteAudioTracks[it] = track }
                    applyVolumeToTrack(track, volume)
                }
            }
        }
        refreshGameVideoFeed(activeRoom)
    }

    private fun refreshGameVideoFeed(activeRoom: Room) {
        val selected = selectBestGameVideo(activeRoom.remoteParticipants.values)
        if (selected != null) {
            val (participant, track) = selected
            val displayName = participant.name?.takeIf { it.isNotBlank() }
                ?: participant.identity?.value
                ?: getString(R.string.app_name)
            CastSessionStore.setGameFeed(
                track = track,
                label = getString(R.string.booth_feed_label_format, displayName),
            )
        } else {
            CastSessionStore.setGameFeed(track = null, label = null)
        }
    }

    /**
     * Prioriza pistas `SCREEN_SHARE` / `screen_share` activas (feed principal del juego).
     * Si no hay ninguna, usa la primera pista de video remota disponible como respaldo.
     */
    private fun selectBestGameVideo(
        participants: Collection<RemoteParticipant>,
    ): Pair<RemoteParticipant, RemoteVideoTrack>? {
        var fallbackCandidate: Pair<RemoteParticipant, RemoteVideoTrack>? = null
        var mutedScreenCandidate: Pair<RemoteParticipant, RemoteVideoTrack>? = null

        for (participant in participants) {
            for ((publication, track) in participant.videoTrackPublications) {
                if (track !is RemoteVideoTrack) continue
                val isScreenShare = isMainGameTrack(publication)
                if (isScreenShare) {
                    if (!publication.muted) {
                        return participant to track
                    }
                    if (mutedScreenCandidate == null) {
                        mutedScreenCandidate = participant to track
                    }
                } else if (fallbackCandidate == null && !publication.muted) {
                    fallbackCandidate = participant to track
                }
            }
        }

        return mutedScreenCandidate ?: fallbackCandidate
    }

    private fun isMainGameTrack(publication: TrackPublication): Boolean {
        return publication.source == Track.Source.SCREEN_SHARE ||
            publication.name.equals(SCREEN_TRACK_NAME, ignoreCase = true)
    }

    private fun publishBoothLiveStateIfActive() {
        val current = CastSessionStore.uiState.value
        if (current is CastUiState.Live && current.mode.isBoothMode) {
            CastSessionStore.setState(
                current.copy(
                    width = if (current.mode.usesCamera) currentCameraFormat.outputWidth else 0,
                    height = if (current.mode.usesCamera) currentCameraFormat.outputHeight else 0,
                    isMicMuted = isMicMuted,
                    isCameraEnabled = isCameraEnabled,
                    isFrontCamera = isFrontCamera,
                    backgroundMode = CastSessionStore.backgroundMode.value,
                    hasCustomBackground = customBackgroundUri != null,
                    miniCameraEnabled = miniCameraEnabled,
                    cameraFormat = currentCameraFormat,
                    noiseSuppressionEnabled = noiseSuppressionEnabled,
                    audioOutputPreference = currentAudioOutputPreference,
                    audioRoute = currentAudioRoute,
                ),
            )
        }
    }

    private fun stopSession(
        message: String,
        isError: Boolean,
        bringHome: Boolean,
    ) {
        if (!stopping.compareAndSet(false, true)) return

        val closingMode = activeMode
        CastSessionStore.setState(CastUiState.Stopping(closingMode))
        CastSessionStore.clearPending()
        CastSessionStore.resetBoothMedia()
        eventCollectorJob?.cancel()
        eventCollectorJob = null
        startJob?.cancel()
        startJob = null
        unregisterDisplayListener()
        lastCaptureWidth = 0
        lastCaptureHeight = 0
        activePlayerRoomTitle = ""
        customBgLoadJob?.cancel()
        customBgLoadJob = null
        customBackgroundUri = null
        miniCameraEnabled = false

        val activeRoom = room
        val activeScreenTrack = screencastTrack
        val activeCameraTrack = cameraTrack
        val activeBackgroundProcessor = casterBackgroundProcessor
        val activeMicTrack = micTrack
        val activeRouter = audioRouter

        room = null
        screencastTrack = null
        cameraTrack = null
        cameraPublication = null
        casterBackgroundProcessor = null
        micTrack = null
        micPublication = null
        audioRouter = null
        remoteAudioTracks.clear()
        smoothedMicLevel = 0f

        serviceScope.launch {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                try {
                    if (activeScreenTrack != null) {
                        try {
                            activeRoom?.localParticipant?.unpublishTrack(activeScreenTrack)
                        } catch (_: Exception) {
                        }
                        try {
                            activeScreenTrack.stopCapture()
                        } catch (_: Exception) {
                        }
                        try {
                            activeScreenTrack.stop()
                        } catch (_: Exception) {
                        }
                    }

                    if (activeCameraTrack != null) {
                        try {
                            activeRoom?.localParticipant?.unpublishTrack(activeCameraTrack)
                        } catch (_: Exception) {
                        }
                        try {
                            activeCameraTrack.stopCapture()
                        } catch (_: Exception) {
                        }
                        try {
                            activeCameraTrack.stop()
                        } catch (_: Exception) {
                        }
                    }

                    if (activeBackgroundProcessor != null) {
                        try {
                            activeBackgroundProcessor.release()
                        } catch (_: Exception) {
                        }
                    }

                    if (activeMicTrack != null) {
                        try {
                            activeMicTrack.removeSink(localAudioSink)
                        } catch (_: Exception) {
                        }
                        try {
                            activeRoom?.localParticipant?.unpublishTrack(activeMicTrack)
                        } catch (_: Exception) {
                        }
                        try {
                            activeMicTrack.stop()
                        } catch (_: Exception) {
                        }
                    }

                    if (activeRoom != null) {
                        try {
                            activeRoom.disconnect()
                        } catch (_: Exception) {
                        }
                        try {
                            activeRoom.release()
                        } catch (_: Exception) {
                        }
                    }

                    activeRouter?.stop()
                } finally {
                    CastSessionStore.setState(
                        CastUiState.Idle(
                            statusMessage = message,
                            isError = isError,
                        ),
                    )
                    ServiceCompat.stopForeground(
                        this@ScreenShareService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    if (bringHome) {
                        tryOpenMainActivity()
                    }
                    stopSelf()
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleScreenCaptureFormatUpdate()
    }

    override fun onDestroy() {
        unregisterDisplayListener()
        if (!stopping.get()) {
            stopSession(
                message = if (activeMode.isBoothMode) {
                    getString(R.string.status_booth_stopped)
                } else {
                    getString(R.string.status_stopped)
                },
                isError = false,
                bringHome = false,
            )
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(
        notification: Notification,
        mode: CastMode,
    ): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                resolveForegroundServiceType(mode),
            )
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun resolveForegroundServiceType(mode: CastMode): Int {
        return when (mode) {
            CastMode.PLAYER -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            CastMode.CASTER -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                }
            }

            CastMode.CO_CASTER -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                }
            }
        }
    }

    private fun describeDisconnectReason(reason: DisconnectReason): Pair<String, Boolean> {
        return when (reason) {
            DisconnectReason.PARTICIPANT_REMOVED ->
                getString(R.string.status_removed_from_slot) to true

            DisconnectReason.DUPLICATE_IDENTITY ->
                getString(R.string.status_duplicate_identity) to true

            DisconnectReason.ROOM_DELETED,
            DisconnectReason.ROOM_CLOSED,
            -> getString(R.string.status_room_closed) to false

            DisconnectReason.CLIENT_INITIATED ->
                (if (activeMode.isBoothMode) getString(R.string.status_booth_stopped) else getString(R.string.status_stopped)) to false

            else ->
                getString(R.string.status_disconnected) to true
        }
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered || screenOrientationMode != ScreenOrientationMode.AUTO) return
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        try {
            displayManager.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterDisplayListener() {
        orientationUpdateJob?.cancel()
        orientationUpdateJob = null
        if (!displayListenerRegistered) return
        displayListenerRegistered = false
        try {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
    }

    private fun scheduleScreenCaptureFormatUpdate() {
        if (
            activeMode != CastMode.PLAYER ||
            screenOrientationMode != ScreenOrientationMode.AUTO ||
            stopping.get() ||
            screencastTrack == null
        ) {
            return
        }
        orientationUpdateJob?.cancel()
        orientationUpdateJob = serviceScope.launch {
            delay(ROTATION_DEBOUNCE_MS)
            applyDynamicScreenCaptureFormatIfNeeded()
        }
    }

    private fun applyDynamicScreenCaptureFormatIfNeeded() {
        if (
            activeMode != CastMode.PLAYER ||
            screenOrientationMode != ScreenOrientationMode.AUTO ||
            stopping.get()
        ) {
            return
        }
        val activeTrack = screencastTrack ?: return
        val nextParams = computeCaptureParams(ScreenOrientationMode.AUTO)
        if (nextParams.width == lastCaptureWidth && nextParams.height == lastCaptureHeight) {
            return
        }

        try {
            activeTrack.capturer.changeCaptureFormat(
                nextParams.width,
                nextParams.height,
                nextParams.maxFps,
            )
            lastCaptureWidth = nextParams.width
            lastCaptureHeight = nextParams.height

            val current = CastSessionStore.uiState.value
            val title = (current as? CastUiState.Live)?.roomTitle
                ?: activePlayerRoomTitle.ifBlank { getString(R.string.app_name) }
            if (current is CastUiState.Live && current.mode == CastMode.PLAYER) {
                CastSessionStore.setState(
                    current.copy(
                        width = nextParams.width,
                        height = nextParams.height,
                        fps = nextParams.maxFps,
                    ),
                )
            }
            updateNotification(
                title = title,
                text = getString(
                    R.string.notif_live_format,
                    nextParams.width,
                    nextParams.height,
                    nextParams.maxFps,
                ),
                mode = CastMode.PLAYER,
            )
        } catch (_: Throwable) {
            // En algunas ROMs Android 14/15 changeCaptureFormat puede lanzar excepción; nunca cortar la sesión.
        }
    }

    private fun computeCaptureParams(orientationMode: ScreenOrientationMode): VideoCaptureParameter {
        if (orientationMode == ScreenOrientationMode.FORCE_LANDSCAPE) {
            return VideoCaptureParameter(
                width = MAX_LONG_SIDE,
                height = MAX_SHORT_SIDE,
                maxFps = MAX_FPS,
            )
        }

        val (rawWidth, rawHeight) = readRealDisplaySize()
        if (rawWidth <= 0 || rawHeight <= 0) {
            return VideoCaptureParameter(
                width = MAX_LONG_SIDE,
                height = MAX_SHORT_SIDE,
                maxFps = MAX_FPS,
            )
        }

        val isLandscape = rawWidth >= rawHeight
        val targetMaxW = if (isLandscape) MAX_LONG_SIDE else MAX_SHORT_SIDE
        val targetMaxH = if (isLandscape) MAX_SHORT_SIDE else MAX_LONG_SIDE

        val scale = min(
            1.0,
            min(
                targetMaxW.toDouble() / rawWidth.toDouble(),
                targetMaxH.toDouble() / rawHeight.toDouble(),
            ),
        )

        // Dimensiones pares para compatibilidad con codificadores hardware H.264.
        val evenWidth = (((rawWidth * scale).toInt() / 2) * 2).coerceAtLeast(2)
        val evenHeight = (((rawHeight * scale).toInt() / 2) * 2).coerceAtLeast(2)

        return VideoCaptureParameter(
            width = evenWidth,
            height = evenHeight,
            maxFps = MAX_FPS,
        )
    }

    private fun readRealDisplaySize(): Pair<Int, Int> {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val displayContext = if (display != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            createDisplayContext(display)
        } else {
            this
        }
        val windowManager = displayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

        var rawWidth = 0
        var rawHeight = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            rawWidth = bounds.width()
            rawHeight = bounds.height()
        } else if (display != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            rawWidth = metrics.widthPixels
            rawHeight = metrics.heightPixels
        } else if (windowManager != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            rawWidth = metrics.widthPixels
            rawHeight = metrics.heightPixels
        }

        if (rawWidth <= 0 || rawHeight <= 0) {
            return MAX_LONG_SIDE to MAX_SHORT_SIDE
        }

        // Confirmar coherencia usando el modo físico natural del panel + display.rotation
        // (funciona en teléfonos portrait-natural y tablets landscape-natural).
        if (display != null) {
            val physicalW = display.mode.physicalWidth
            val physicalH = display.mode.physicalHeight
            if (physicalW > 0 && physicalH > 0 && physicalW != physicalH) {
                val isQuarterTurn = display.rotation == Surface.ROTATION_90 ||
                    display.rotation == Surface.ROTATION_270
                val expectsLandscape = if (isQuarterTurn) physicalH > physicalW else physicalW > physicalH
                val isCurrentlyLandscape = rawWidth > rawHeight
                if (expectsLandscape != isCurrentlyLandscape) {
                    val swappedW = rawHeight
                    val swappedH = rawWidth
                    rawWidth = swappedW
                    rawHeight = swappedH
                }
            }
        }

        return rawWidth to rawHeight
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(
        title: String,
        text: String,
        mode: CastMode,
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopLabel = if (mode.isBoothMode) {
            getString(R.string.btn_disconnect)
        } else {
            getString(R.string.btn_stop)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_cast)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .addAction(0, stopLabel, stopPendingIntent)
            .build()
    }

    private fun updateNotification(
        title: String,
        text: String,
        mode: CastMode,
    ) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(title, text, mode))
    }

    private fun tryOpenMainActivity() {
        try {
            val homeIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(homeIntent)
        } catch (_: Exception) {
            // En segundo plano Android puede bloquear startActivity; el estado Idle ya queda aplicado.
        }
    }

    companion object {
        const val ACTION_START = "com.tkpverse.cast.action.START"
        const val ACTION_STOP = "com.tkpverse.cast.action.STOP"
        const val ACTION_TOGGLE_MIC = "com.tkpverse.cast.action.TOGGLE_MIC"
        const val ACTION_TOGGLE_CAMERA = "com.tkpverse.cast.action.TOGGLE_CAMERA"
        const val ACTION_SWITCH_CAMERA = "com.tkpverse.cast.action.SWITCH_CAMERA"
        const val ACTION_SET_BACKGROUND_MODE = "com.tkpverse.cast.action.SET_BACKGROUND_MODE"
        const val ACTION_SET_CUSTOM_BACKGROUND = "com.tkpverse.cast.action.SET_CUSTOM_BACKGROUND"
        const val ACTION_SET_MINI_CAMERA = "com.tkpverse.cast.action.SET_MINI_CAMERA"
        const val ACTION_SET_CAMERA_FORMAT = "com.tkpverse.cast.action.SET_CAMERA_FORMAT"
        const val ACTION_SET_NOISE_SUPPRESSION = "com.tkpverse.cast.action.SET_NOISE_SUPPRESSION"
        const val ACTION_SET_AUDIO_OUTPUT = "com.tkpverse.cast.action.SET_AUDIO_OUTPUT"
        const val ACTION_SET_GAME_VOLUME = "com.tkpverse.cast.action.SET_GAME_VOLUME"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SCREEN_ORIENTATION = "extra_screen_orientation"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_VOLUME = "extra_volume"
        const val EXTRA_BACKGROUND_MODE = "extra_background_mode"
        const val EXTRA_CUSTOM_BG_URI = "extra_custom_bg_uri"
        const val EXTRA_MINI_CAMERA = "extra_mini_camera"
        const val EXTRA_CAMERA_FORMAT = "extra_camera_format"
        const val EXTRA_NOISE_SUPPRESSION = "extra_noise_suppression"
        const val EXTRA_AUDIO_OUTPUT = "extra_audio_output"

        private const val CHANNEL_ID = "tkp_cast_live"
        private const val NOTIFICATION_ID = 1001
        private const val SCREEN_TRACK_NAME = "screen_share"
        private const val DEFAULT_CAMERA_TRACK_NAME = "caster_camera"
        private const val DEFAULT_MIC_TRACK_NAME = "caster_mic"

        // Modo Jugador (techo 720p @ 30 FPS H.264)
        private const val MAX_LONG_SIDE = 1280
        private const val MAX_SHORT_SIDE = 720
        private const val MAX_FPS = 30
        private const val MAX_BITRATE_BPS = 2_500_000
        private const val ROTATION_DEBOUNCE_MS = 150L

        // Modo Caster / Co-Caster
        private const val CASTER_VIDEO_WIDTH = 1280
        private const val CASTER_VIDEO_HEIGHT = 720
        private const val CASTER_VIDEO_FPS = 30
        private const val CASTER_VIDEO_BITRATE_BPS = 1_400_000
        private const val CASTER_AUDIO_BITRATE_BPS = 64_000
        private const val MAX_CUSTOM_BG_SIDE = 1280

        private const val MIC_LEVEL_THROTTLE_MS = 60L
        private const val MIC_SINK_FALLBACK_MS = 450L
        private const val MIC_RMS_GAIN = 4.5
        private const val SPEAKING_THRESHOLD = 0.14f
    }
}
