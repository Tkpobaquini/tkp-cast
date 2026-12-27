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
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.RoomOptions
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.track.LocalScreencastVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoCodec
import io.livekit.android.room.track.VideoEncoding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Foreground Service dedicado a la captura de pantalla (solo video H.264,
 * 30 FPS máx., hasta 1280×720 manteniendo proporción, sin simulcast ni audio).
 */
class ScreenShareService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stopping = AtomicBoolean(false)

    private var room: Room? = null
    private var screencastTrack: LocalScreencastVideoTrack? = null
    private var eventCollectorJob: Job? = null
    private var startJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession(
                    message = getString(R.string.status_stopped),
                    isError = false,
                    bringHome = false,
                )
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_RESULT_DATA,
                    Intent::class.java,
                )
                val session = CastSessionStore.consumePending()

                val initialTitle = session?.roomTitle ?: getString(R.string.app_name)
                if (!promoteToForeground(buildNotification(initialTitle, getString(R.string.notif_connecting)))) {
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

                if (resultCode != Activity.RESULT_OK || resultData == null || session == null) {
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
                CastSessionStore.setState(CastUiState.Connecting(session.roomTitle))
                startJob = serviceScope.launch {
                    startBroadcast(session, resultData)
                }
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private suspend fun startBroadcast(
        session: PendingCastSession,
        resultData: Intent,
    ) {
        try {
            val captureParams = computeCaptureParams(this)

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
            )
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

    private fun stopSession(
        message: String,
        isError: Boolean,
        bringHome: Boolean,
    ) {
        if (!stopping.compareAndSet(false, true)) return

        CastSessionStore.setState(CastUiState.Stopping)
        CastSessionStore.clearPending()
        eventCollectorJob?.cancel()
        eventCollectorJob = null
        startJob?.cancel()
        startJob = null

        val activeRoom = room
        val activeTrack = screencastTrack
        room = null
        screencastTrack = null

        serviceScope.launch {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                try {
                    if (activeTrack != null) {
                        try {
                            activeRoom?.localParticipant?.unpublishTrack(activeTrack)
                        } catch (_: Exception) {
                            // La sala ya pudo haber sido cerrada por el servidor.
                        }
                        try {
                            activeTrack.stopCapture()
                        } catch (_: Exception) {
                        }
                        try {
                            activeTrack.stop()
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

    override fun onDestroy() {
        if (!stopping.get()) {
            stopSession(
                message = getString(R.string.status_stopped),
                isError = false,
                bringHome = false,
            )
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            true
        } catch (_: SecurityException) {
            false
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
                getString(R.string.status_stopped) to false

            else ->
                getString(R.string.status_disconnected) to true
        }
    }

    private fun computeCaptureParams(context: Context): VideoCaptureParameter {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawWidth: Int
        val rawHeight: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            rawWidth = bounds.width()
            rawHeight = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            rawWidth = metrics.widthPixels
            rawHeight = metrics.heightPixels
        }

        if (rawWidth <= 0 || rawHeight <= 0) {
            return VideoCaptureParameter(width = MAX_LONG_SIDE, height = MAX_SHORT_SIDE, maxFps = MAX_FPS)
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

    private fun buildNotification(title: String, text: String): Notification {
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_cast)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.btn_stop), stopPendingIntent)
            .build()
    }

    private fun updateNotification(title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(title, text))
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
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "tkp_cast_live"
        private const val NOTIFICATION_ID = 1001
        private const val SCREEN_TRACK_NAME = "screen_share"

        private const val MAX_LONG_SIDE = 1280
        private const val MAX_SHORT_SIDE = 720
        private const val MAX_FPS = 30
        private const val MAX_BITRATE_BPS = 2_500_000
    }
}
