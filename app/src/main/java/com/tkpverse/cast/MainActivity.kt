package com.tkpverse.cast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tkpverse.cast.databinding.ActivityMainBinding
import io.livekit.android.room.Room
import io.livekit.android.room.track.RemoteVideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import livekit.org.webrtc.RendererCommon

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var exchanging = false
    private var selectedMode: CastMode = CastMode.PLAYER
    private var pendingPermissionMode: CastMode? = null

    private var initializedForRoom: Room? = null
    private var currentRenderedTrack: RemoteVideoTrack? = null
    private var availableUpdate: UpdateInfo? = null
    private var updatingBackgroundToggle = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            showInlineStatus(
                getString(R.string.warn_notification_denied),
                isError = false,
            )
        }
        startCodeExchangeAndLaunch(CastMode.PLAYER)
    }

    private val boothPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val mode = pendingPermissionMode ?: selectedMode
        pendingPermissionMode = null

        val missingRequired = requiredRuntimePermissions(mode).filter { permission ->
            results[permission] != true &&
                ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }

        if (missingRequired.isNotEmpty()) {
            val permanentlyDenied = missingRequired.any { !shouldShowRequestPermissionRationale(it) }
            val errorMsg = when {
                permanentlyDenied -> getString(R.string.error_permissions_permanently_denied)
                mode == CastMode.CASTER -> getString(R.string.error_permissions_caster)
                else -> getString(R.string.error_permissions_co_caster)
            }
            showInlineStatus(errorMsg, isError = true)
            return@registerForActivityResult
        }

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            showInlineStatus(getString(R.string.warn_notification_denied), isError = false)
        }

        startCodeExchangeAndLaunch(mode)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val startIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_MODE, CastMode.PLAYER.id)
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, startIntent)
        } else {
            CastSessionStore.clearPending()
            CastSessionStore.setState(
                CastUiState.Idle(
                    statusMessage = getString(R.string.status_projection_cancelled),
                    isError = false,
                ),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val horizontal = resources.getDimensionPixelSize(R.dimen.screen_padding_h)
            val vertical = resources.getDimensionPixelSize(R.dimen.screen_padding_v)
            view.setPadding(
                systemBars.left + horizontal,
                systemBars.top + vertical,
                systemBars.right + horizontal,
                systemBars.bottom + vertical,
            )
            insets
        }

        setupModeSelector()
        setupBoothControls()

        binding.btnStartBroadcast.setOnClickListener {
            onStartClicked()
        }
        binding.btnStopBroadcast.setOnClickListener {
            stopActiveSession()
        }
        binding.btnUpdateAvailable.setOnClickListener {
            openUpdateDownload()
        }

        applySelectedModeUi(selectedMode)
        handleDeepLink(intent)
        observeSessionState()
        checkForAppUpdateOnce()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onStop() {
        detachGameVideoTrack()
        super.onStop()
    }

    override fun onDestroy() {
        releaseVideoRenderer()
        super.onDestroy()
    }

    private fun setupModeSelector() {
        binding.modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnModeCaster -> CastMode.CASTER
                R.id.btnModeCoCaster -> CastMode.CO_CASTER
                else -> CastMode.PLAYER
            }
            selectedMode = mode
            applySelectedModeUi(mode)
        }
    }

    private fun setupBoothControls() {
        binding.btnToggleMic.setOnClickListener {
            sendServiceAction(ScreenShareService.ACTION_TOGGLE_MIC)
        }
        binding.btnToggleCamera.setOnClickListener {
            sendServiceAction(ScreenShareService.ACTION_TOGGLE_CAMERA)
        }
        binding.btnSwitchCamera.setOnClickListener {
            sendServiceAction(ScreenShareService.ACTION_SWITCH_CAMERA)
        }
        binding.btnBoothDisconnect.setOnClickListener {
            stopActiveSession()
        }
        binding.backgroundToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingBackgroundToggle) return@addOnButtonCheckedListener
            val bgMode = when (checkedId) {
                R.id.btnBgChroma -> CasterBackgroundMode.CHROMA_GREEN
                R.id.btnBgBlur -> CasterBackgroundMode.BLUR
                else -> CasterBackgroundMode.NONE
            }
            CastSessionStore.setBackgroundMode(bgMode)
            val intent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_SET_BACKGROUND_MODE
                putExtra(ScreenShareService.EXTRA_BACKGROUND_MODE, bgMode.id)
            }
            startService(intent)
        }

        binding.gameVolumeSlider.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt().coerceIn(0, 100)
            binding.gameVolumePercent.text = getString(R.string.booth_volume_percent_format, percent)
            if (fromUser) {
                val volumeFloat = percent / 100f
                CastSessionStore.setGameVolume(volumeFloat)
                val volumeIntent = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_SET_GAME_VOLUME
                    putExtra(ScreenShareService.EXTRA_VOLUME, volumeFloat)
                }
                startService(volumeIntent)
            }
        }
    }

    private fun applySelectedModeUi(mode: CastMode) {
        when (mode) {
            CastMode.PLAYER -> {
                binding.badgeMode.text = getString(R.string.badge_mode_player)
                binding.modeDescriptionText.text = getString(R.string.mode_desc_player)
                binding.warningBannerText.text = getString(R.string.privacy_warning)
                if (!exchanging) {
                    binding.btnStartBroadcast.text = getString(R.string.btn_start_broadcast)
                }
            }

            CastMode.CASTER -> {
                binding.badgeMode.text = getString(R.string.badge_mode_caster)
                binding.modeDescriptionText.text = getString(R.string.mode_desc_caster)
                binding.warningBannerText.text = getString(R.string.booth_warning_caster)
                if (!exchanging) {
                    binding.btnStartBroadcast.text = getString(R.string.btn_start_caster)
                }
            }

            CastMode.CO_CASTER -> {
                binding.badgeMode.text = getString(R.string.badge_mode_co_caster)
                binding.modeDescriptionText.text = getString(R.string.mode_desc_co_caster)
                binding.warningBannerText.text = getString(R.string.booth_warning_co_caster)
                if (!exchanging) {
                    binding.btnStartBroadcast.text = getString(R.string.btn_start_co_caster)
                }
            }
        }
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!data.scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true)) return
        if (!data.host.equals(DEEP_LINK_HOST, ignoreCase = true)) return

        val deepLinkMode = CastMode.fromQueryParam(data.getQueryParameter("mode"))
        if (deepLinkMode != null && CastSessionStore.uiState.value is CastUiState.Idle) {
            val buttonId = when (deepLinkMode) {
                CastMode.PLAYER -> R.id.btnModePlayer
                CastMode.CASTER -> R.id.btnModeCaster
                CastMode.CO_CASTER -> R.id.btnModeCoCaster
            }
            binding.modeToggleGroup.check(buttonId)
        }

        val code = data.getQueryParameter("code")?.trim().orEmpty()
        if (code.isNotEmpty()) {
            binding.codeInput.setText(code)
            binding.codeInput.setSelection(code.length)
            if (CastSessionStore.uiState.value is CastUiState.Idle) {
                val message = if (deepLinkMode != null) {
                    val modeLabel = when (deepLinkMode) {
                        CastMode.PLAYER -> getString(R.string.mode_player)
                        CastMode.CASTER -> getString(R.string.mode_caster)
                        CastMode.CO_CASTER -> getString(R.string.mode_co_caster)
                    }
                    getString(R.string.status_code_loaded_mode_format, modeLabel)
                } else {
                    getString(R.string.status_code_loaded)
                }
                showInlineStatus(message, isError = false)
            }
        }
    }

    private fun onStartClicked() {
        if (exchanging) return
        val code = binding.codeInput.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            showInlineStatus(getString(R.string.error_empty_code), isError = true)
            return
        }

        val mode = selectedMode
        if (mode == CastMode.PLAYER) {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
            startCodeExchangeAndLaunch(CastMode.PLAYER)
            return
        }

        // En Caster / Co-Caster solicitamos los permisos ANTES de canjear el código (expira en 60 s).
        val toRequest = buildBoothPermissionsToRequest(mode)
        if (toRequest.isNotEmpty()) {
            pendingPermissionMode = mode
            boothPermissionsLauncher.launch(toRequest.toTypedArray())
            return
        }

        startCodeExchangeAndLaunch(mode)
    }

    private fun requiredRuntimePermissions(mode: CastMode): List<String> {
        return buildList {
            if (mode.usesCamera) {
                add(Manifest.permission.CAMERA)
            }
            if (mode.usesMicrophone) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun buildBoothPermissionsToRequest(mode: CastMode): List<String> {
        val candidates = buildList {
            addAll(requiredRuntimePermissions(mode))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        return candidates.filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startCodeExchangeAndLaunch(mode: CastMode) {
        if (exchanging) return
        val code = binding.codeInput.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            showInlineStatus(getString(R.string.error_empty_code), isError = true)
            return
        }

        exchanging = true
        setIdleInputsEnabled(false)
        binding.btnStartBroadcast.text = getString(R.string.btn_validating)
        showInlineStatus(getString(R.string.status_validating_code), isError = false)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                CastExchangeClient.exchangeCode(code, selectedMode = mode)
            }

            exchanging = false
            setIdleInputsEnabled(true)
            applySelectedModeUi(selectedMode)

            when (result) {
                is CastExchangeResult.Success -> {
                    // Código de un solo uso: limpiarlo del campo tras canjearlo.
                    binding.codeInput.setText("")
                    CastSessionStore.setPending(result.session)
                    CastSessionStore.setState(
                        CastUiState.Connecting(
                            roomTitle = result.session.roomTitle,
                            mode = mode,
                        ),
                    )

                    if (mode.requiresMediaProjection) {
                        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                            as MediaProjectionManager
                        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
                    } else {
                        val startIntent = Intent(this@MainActivity, ScreenShareService::class.java).apply {
                            action = ScreenShareService.ACTION_START
                            putExtra(ScreenShareService.EXTRA_MODE, mode.id)
                        }
                        ContextCompat.startForegroundService(this@MainActivity, startIntent)
                    }
                }

                is CastExchangeResult.Error -> {
                    CastSessionStore.clearPending()
                    showInlineStatus(result.message, isError = true)
                }
            }
        }
    }

    private fun setIdleInputsEnabled(enabled: Boolean) {
        binding.btnStartBroadcast.isEnabled = enabled
        binding.codeInput.isEnabled = enabled
        binding.btnModePlayer.isEnabled = enabled
        binding.btnModeCaster.isEnabled = enabled
        binding.btnModeCoCaster.isEnabled = enabled
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, ScreenShareService::class.java).apply {
            this.action = action
        }
        startService(intent)
    }

    private fun stopActiveSession() {
        sendServiceAction(ScreenShareService.ACTION_STOP)
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CastSessionStore.uiState.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    CastSessionStore.activeRoom.collect { room ->
                        syncRendererWithRoom(room)
                    }
                }
                launch {
                    CastSessionStore.gameFeed.collect { feed ->
                        syncGameFeed(feed)
                    }
                }
                launch {
                    CastSessionStore.micMeter.collect { meter ->
                        renderMicMeter(meter)
                    }
                }
                launch {
                    CastSessionStore.gameVolume.collect { volume ->
                        val percent = (volume * 100f).toInt().coerceIn(0, 100)
                        if (binding.gameVolumeSlider.value.toInt() != percent) {
                            binding.gameVolumeSlider.value = percent.toFloat()
                        }
                        binding.gameVolumePercent.text = getString(
                            R.string.booth_volume_percent_format,
                            percent,
                        )
                    }
                }
                launch {
                    CastSessionStore.backgroundMode.collect { bgMode ->
                        syncBackgroundToggle(bgMode)
                    }
                }
            }
        }
    }

    private fun renderState(state: CastUiState) {
        val keepScreenOn = when (state) {
            is CastUiState.Connecting -> state.mode.isBoothMode
            is CastUiState.Live -> state.mode.isBoothMode
            else -> false
        }
        updateKeepScreenOn(keepScreenOn)

        when (state) {
            is CastUiState.Idle -> {
                binding.standardScroll.visibility = View.VISIBLE
                binding.boothSection.visibility = View.GONE
                binding.idleSection.visibility = View.VISIBLE
                binding.liveSection.visibility = View.GONE
                setIdleInputsEnabled(!exchanging)
                applySelectedModeUi(selectedMode)
                if (state.statusMessage != null) {
                    showInlineStatus(state.statusMessage, state.isError)
                }
            }

            is CastUiState.Connecting -> {
                if (state.mode.isBoothMode) {
                    renderBoothConnecting(state)
                } else {
                    binding.standardScroll.visibility = View.VISIBLE
                    binding.boothSection.visibility = View.GONE
                    binding.idleSection.visibility = View.GONE
                    binding.liveSection.visibility = View.VISIBLE
                    binding.liveBadge.text = getString(R.string.badge_connecting)
                    binding.liveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                    binding.liveRoomTitle.text = state.roomTitle
                    binding.liveSpecs.text = getString(R.string.status_starting_capture)
                    binding.btnStopBroadcast.isEnabled = true
                }
            }

            is CastUiState.Live -> {
                if (state.mode.isBoothMode) {
                    renderBoothLive(state)
                } else {
                    binding.standardScroll.visibility = View.VISIBLE
                    binding.boothSection.visibility = View.GONE
                    binding.idleSection.visibility = View.GONE
                    binding.liveSection.visibility = View.VISIBLE
                    binding.liveBadge.text = getString(R.string.badge_live)
                    binding.liveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                    binding.liveRoomTitle.text = state.roomTitle
                    binding.liveSpecs.text = getString(
                        R.string.live_specs_format,
                        state.width,
                        state.height,
                        state.fps,
                    )
                    binding.btnStopBroadcast.isEnabled = true
                }
            }

            is CastUiState.Stopping -> {
                if (state.mode.isBoothMode) {
                    binding.standardScroll.visibility = View.GONE
                    binding.boothSection.visibility = View.VISIBLE
                    binding.boothBadge.text = getString(R.string.badge_stopping)
                    binding.boothBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                    binding.btnToggleMic.isEnabled = false
                    binding.btnToggleCamera.isEnabled = false
                    binding.btnSwitchCamera.isEnabled = false
                    setBackgroundToggleEnabled(false)
                    binding.btnBoothDisconnect.isEnabled = false
                } else {
                    binding.standardScroll.visibility = View.VISIBLE
                    binding.boothSection.visibility = View.GONE
                    binding.idleSection.visibility = View.GONE
                    binding.liveSection.visibility = View.VISIBLE
                    binding.liveBadge.text = getString(R.string.badge_stopping)
                    binding.liveBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                    binding.btnStopBroadcast.isEnabled = false
                }
            }
        }
    }

    private fun renderBoothConnecting(state: CastUiState.Connecting) {
        binding.standardScroll.visibility = View.GONE
        binding.boothSection.visibility = View.VISIBLE
        binding.boothBadge.text = getString(R.string.badge_connecting)
        binding.boothBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        binding.boothRoomTitle.text = state.roomTitle
        binding.gameVideoPlaceholderTitle.text = if (state.mode == CastMode.CASTER) {
            getString(R.string.status_starting_booth_caster)
        } else {
            getString(R.string.status_starting_booth_co_caster)
        }

        val showCameraControls = state.mode.usesCamera
        binding.btnToggleCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.btnSwitchCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.boothCameraState.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.backgroundModeRow.visibility = if (showCameraControls) View.VISIBLE else View.GONE

        binding.btnToggleMic.isEnabled = false
        binding.btnToggleCamera.isEnabled = false
        binding.btnSwitchCamera.isEnabled = false
        setBackgroundToggleEnabled(false)
        binding.btnBoothDisconnect.isEnabled = true
    }

    private fun renderBoothLive(state: CastUiState.Live) {
        binding.standardScroll.visibility = View.GONE
        binding.boothSection.visibility = View.VISIBLE
        binding.boothBadge.text = getString(R.string.badge_live)
        binding.boothBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        binding.boothRoomTitle.text = state.roomTitle
        binding.gameVideoPlaceholderTitle.text = getString(R.string.booth_waiting_video)

        val routeText = state.audioRoute.outputLabel.ifEmpty {
            getString(R.string.audio_route_speaker)
        }
        binding.boothAudioRoute.text = routeText

        // Estado del botón Micrófono ON/OFF
        binding.btnToggleMic.isEnabled = true
        if (state.isMicMuted) {
            val redColor = ContextCompat.getColor(this, R.color.accent_red)
            val whiteColor = ContextCompat.getColor(this, R.color.white)
            binding.btnToggleMic.text = getString(R.string.btn_mic_off)
            binding.btnToggleMic.setIconResource(R.drawable.ic_mic_off)
            binding.btnToggleMic.backgroundTintList = ColorStateList.valueOf(redColor)
            binding.btnToggleMic.setTextColor(whiteColor)
            binding.btnToggleMic.iconTint = ColorStateList.valueOf(whiteColor)
        } else {
            val greenColor = ContextCompat.getColor(this, R.color.accent_green)
            val darkColor = ContextCompat.getColor(this, R.color.bg_base)
            binding.btnToggleMic.text = getString(R.string.btn_mic_on)
            binding.btnToggleMic.setIconResource(R.drawable.ic_mic_on)
            binding.btnToggleMic.backgroundTintList = ColorStateList.valueOf(greenColor)
            binding.btnToggleMic.setTextColor(darkColor)
            binding.btnToggleMic.iconTint = ColorStateList.valueOf(darkColor)
        }

        // Controles de cámara únicamente en Modo Caster
        val showCameraControls = state.mode.usesCamera
        binding.btnToggleCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.btnSwitchCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.boothCameraState.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.backgroundModeRow.visibility = if (showCameraControls) View.VISIBLE else View.GONE

        if (showCameraControls) {
            binding.btnToggleCamera.isEnabled = true
            binding.btnSwitchCamera.isEnabled = state.isCameraEnabled
            binding.btnSwitchCamera.alpha = if (state.isCameraEnabled) 1f else 0.45f
            setBackgroundToggleEnabled(true)
            syncBackgroundToggle(state.backgroundMode)

            if (state.isCameraEnabled) {
                val cyanColor = ContextCompat.getColor(this, R.color.accent_cyan)
                val darkColor = ContextCompat.getColor(this, R.color.bg_base)
                binding.btnToggleCamera.text = getString(R.string.btn_cam_on)
                binding.btnToggleCamera.setIconResource(R.drawable.ic_cam_on)
                binding.btnToggleCamera.backgroundTintList = ColorStateList.valueOf(cyanColor)
                binding.btnToggleCamera.setTextColor(darkColor)
                binding.btnToggleCamera.iconTint = ColorStateList.valueOf(darkColor)
                binding.boothCameraState.text = if (state.isFrontCamera) {
                    getString(R.string.booth_cam_front_on)
                } else {
                    getString(R.string.booth_cam_back_on)
                }
            } else {
                val mutedBg = ContextCompat.getColor(this, R.color.bg_surface_elevated)
                val textColor = ContextCompat.getColor(this, R.color.text_secondary)
                binding.btnToggleCamera.text = getString(R.string.btn_cam_off)
                binding.btnToggleCamera.setIconResource(R.drawable.ic_cam_off)
                binding.btnToggleCamera.backgroundTintList = ColorStateList.valueOf(mutedBg)
                binding.btnToggleCamera.setTextColor(textColor)
                binding.btnToggleCamera.iconTint = ColorStateList.valueOf(textColor)
                binding.boothCameraState.text = getString(R.string.booth_cam_off)
            }
        }

        binding.btnBoothDisconnect.isEnabled = true
        renderMicMeter(CastSessionStore.micMeter.value)
    }

    private fun syncBackgroundToggle(bgMode: CasterBackgroundMode) {
        val targetId = when (bgMode) {
            CasterBackgroundMode.CHROMA_GREEN -> R.id.btnBgChroma
            CasterBackgroundMode.BLUR -> R.id.btnBgBlur
            CasterBackgroundMode.NONE -> R.id.btnBgNone
        }
        if (binding.backgroundToggleGroup.checkedButtonId == targetId) return
        updatingBackgroundToggle = true
        try {
            binding.backgroundToggleGroup.check(targetId)
        } finally {
            updatingBackgroundToggle = false
        }
    }

    private fun setBackgroundToggleEnabled(enabled: Boolean) {
        binding.btnBgNone.isEnabled = enabled
        binding.btnBgChroma.isEnabled = enabled
        binding.btnBgBlur.isEnabled = enabled
    }

    private fun renderMicMeter(meter: MicMeterState) {
        val currentState = CastSessionStore.uiState.value
        val isMuted = (currentState as? CastUiState.Live)?.isMicMuted == true

        val progress = if (isMuted) 0 else (meter.level * 100f).toInt().coerceIn(0, 100)
        binding.micLevelBar.setProgressCompat(progress, false)

        val dotColor: Int
        val indicatorColor: Int
        val labelText: String

        when {
            isMuted -> {
                dotColor = ContextCompat.getColor(this, R.color.accent_red)
                indicatorColor = ContextCompat.getColor(this, R.color.text_muted)
                labelText = getString(R.string.booth_mic_muted)
            }

            meter.isSpeaking -> {
                dotColor = ContextCompat.getColor(this, R.color.accent_green)
                indicatorColor = ContextCompat.getColor(this, R.color.accent_green)
                labelText = getString(R.string.booth_mic_speaking)
            }

            else -> {
                dotColor = ContextCompat.getColor(this, R.color.text_muted)
                indicatorColor = ContextCompat.getColor(this, R.color.accent_cyan)
                labelText = getString(R.string.booth_mic_active)
            }
        }

        binding.speakingDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.micLevelBar.setIndicatorColor(indicatorColor)
        binding.micMeterLabel.text = labelText
    }

    private fun syncRendererWithRoom(room: Room?) {
        if (room == null) {
            releaseVideoRenderer()
            return
        }

        if (initializedForRoom !== room) {
            releaseVideoRenderer()
            try {
                room.initVideoRenderer(binding.gameVideoRenderer)
                binding.gameVideoRenderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                binding.gameVideoRenderer.setEnableHardwareScaler(true)
                binding.gameVideoRenderer.setMirror(false)
                initializedForRoom = room
            } catch (_: Exception) {
                initializedForRoom = null
            }
        }

        syncGameFeed(CastSessionStore.gameFeed.value)
    }

    private fun syncGameFeed(feed: GameFeedState) {
        val track = feed.track
        if (track == null || initializedForRoom == null) {
            detachGameVideoTrack()
            binding.gameVideoPlaceholder.visibility = View.VISIBLE
            binding.gameFeedLabel.visibility = View.GONE
            return
        }

        if (currentRenderedTrack !== track) {
            detachGameVideoTrack()
            try {
                track.addRenderer(binding.gameVideoRenderer)
                currentRenderedTrack = track
            } catch (_: Exception) {
                currentRenderedTrack = null
                binding.gameVideoPlaceholder.visibility = View.VISIBLE
                binding.gameFeedLabel.visibility = View.GONE
                return
            }
        }

        binding.gameVideoPlaceholder.visibility = View.GONE
        if (!feed.label.isNullOrBlank()) {
            binding.gameFeedLabel.visibility = View.VISIBLE
            binding.gameFeedLabel.text = feed.label
        } else {
            binding.gameFeedLabel.visibility = View.GONE
        }
    }

    private fun detachGameVideoTrack() {
        val previous = currentRenderedTrack ?: return
        currentRenderedTrack = null
        try {
            previous.removeRenderer(binding.gameVideoRenderer)
        } catch (_: Exception) {
        }
    }

    private fun releaseVideoRenderer() {
        detachGameVideoTrack()
        if (initializedForRoom != null) {
            initializedForRoom = null
            try {
                binding.gameVideoRenderer.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun updateKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun checkForAppUpdateOnce() {
        val knownUpdate = cachedUpdate
        if (knownUpdate != null) {
            showUpdateButton(knownUpdate)
            return
        }
        if (updateCheckExecuted) return
        updateCheckExecuted = true

        lifecycleScope.launch {
            val update = UpdateChecker.checkForUpdate()
            if (update != null) {
                cachedUpdate = update
                showUpdateButton(update)
            }
        }
    }

    private fun showUpdateButton(update: UpdateInfo) {
        availableUpdate = update
        binding.btnUpdateAvailable.text = getString(R.string.btn_update_format, update.tagName)
        binding.btnUpdateAvailable.visibility = View.VISIBLE
    }

    private fun openUpdateDownload() {
        val downloadUrl = availableUpdate?.downloadUrl ?: return
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl))
            startActivity(viewIntent)
        } catch (_: Exception) {
            // Sin navegador disponible: ignorar sin cerrar la app.
        }
    }

    private fun showInlineStatus(message: String, isError: Boolean) {
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.text = message
        val colorRes = if (isError) R.color.accent_error else R.color.accent_cyan
        binding.statusText.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    companion object {
        private const val DEEP_LINK_SCHEME = "tkpcast"
        private const val DEEP_LINK_HOST = "join"

        @Volatile
        private var updateCheckExecuted = false

        @Volatile
        private var cachedUpdate: UpdateInfo? = null
    }
}
