package com.tkpverse.cast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tkpverse.cast.databinding.ActivityMainBinding
import com.tkpverse.cast.databinding.DialogBoothSettingsBinding
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.RemoteVideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import livekit.org.webrtc.RendererCommon

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var portraitBoothConstraints: ConstraintSet
    private lateinit var landscapeBoothConstraints: ConstraintSet

    private var exchanging = false
    private var selectedMode: CastMode = CastMode.PLAYER
    private var selectedScreenOrientation: ScreenOrientationMode = ScreenOrientationMode.AUTO
    private var pendingPermissionMode: CastMode? = null
    private var lastSystemBarsInsets: Insets = Insets.NONE
    private var isBoothPaddingApplied = false

    private var initializedForRoom: Room? = null
    private var currentRenderedTrack: RemoteVideoTrack? = null
    private var miniCamInitializedForRoom: Room? = null
    private var currentMiniCamTrack: LocalVideoTrack? = null
    private var miniCamRenderer: TextureViewRenderer? = null
    private var availableUpdate: UpdateInfo? = null

    private var settingsDialog: BottomSheetDialog? = null
    private var settingsObserverJob: Job? = null

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (isInActiveBooth()) {
                showExitBoothConfirmDialog()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
    }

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

    private val pickVisualMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        handlePickedCustomBackground(uri)
    }

    private val legacyImagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        handlePickedCustomBackground(uri)
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val startIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_MODE, CastMode.PLAYER.id)
                putExtra(ScreenShareService.EXTRA_SCREEN_ORIENTATION, selectedScreenOrientation.id)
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

        initBoothConstraintSets()

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            lastSystemBarsInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            applyRootPadding(isBoothPaddingApplied)
            insets
        }

        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        setupModeSelector()
        setupScreenOrientationSelector()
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

        applyBoothConstraints(isLandscapeOrientation())
        applySelectedModeUi(selectedMode)
        handleDeepLink(intent)
        observeSessionState()
        checkForAppUpdateOnce()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        // Reorganiza únicamente las restricciones de boothSection sin recrear el renderer de video.
        applyBoothConstraints(isLandscape)
        renderState(CastSessionStore.uiState.value)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onStop() {
        settingsDialog?.dismiss()
        detachGameVideoTrack()
        releaseMiniCameraRenderer()
        super.onStop()
    }

    override fun onDestroy() {
        settingsDialog?.dismiss()
        releaseMiniCameraRenderer()
        releaseVideoRenderer()
        super.onDestroy()
    }

    private fun initBoothConstraintSets() {
        portraitBoothConstraints = ConstraintSet().apply {
            clone(this@MainActivity, R.layout.booth_constraints_portrait)
            setVisibilityMode(R.id.btnToggleCamera, ConstraintSet.VISIBILITY_MODE_IGNORE)
            setVisibilityMode(R.id.btnSwitchCamera, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
        landscapeBoothConstraints = ConstraintSet().apply {
            clone(this@MainActivity, R.layout.booth_constraints_landscape)
            setVisibilityMode(R.id.btnToggleCamera, ConstraintSet.VISIBILITY_MODE_IGNORE)
            setVisibilityMode(R.id.btnSwitchCamera, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
    }

    private fun applyBoothConstraints(isLandscape: Boolean) {
        val targetSet = if (isLandscape) landscapeBoothConstraints else portraitBoothConstraints
        targetSet.applyTo(binding.boothSection)
        binding.btnBoothHeaderSettings.visibility = if (isLandscape) View.GONE else View.VISIBLE
        applyBoothButtonLabels(CastSessionStore.uiState.value, isLandscape)
    }

    private fun applyRootPadding(isBooth: Boolean) {
        isBoothPaddingApplied = isBooth
        val horizontal = resources.getDimensionPixelSize(
            if (isBooth) R.dimen.booth_padding_h else R.dimen.screen_padding_h,
        )
        val vertical = resources.getDimensionPixelSize(
            if (isBooth) R.dimen.booth_padding_v else R.dimen.screen_padding_v,
        )
        binding.rootContainer.setPadding(
            lastSystemBarsInsets.left + horizontal,
            lastSystemBarsInsets.top + vertical,
            lastSystemBarsInsets.right + horizontal,
            lastSystemBarsInsets.bottom + vertical,
        )
    }

    private fun isLandscapeOrientation(): Boolean {
        return resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun isInActiveBooth(): Boolean {
        return when (val state = CastSessionStore.uiState.value) {
            is CastUiState.Connecting -> state.mode.isBoothMode
            is CastUiState.Live -> state.mode.isBoothMode
            else -> false
        }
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

    private fun setupScreenOrientationSelector() {
        selectedScreenOrientation = CastSessionStore.screenOrientationMode.value
        binding.screenOrientationToggleGroup.check(
            if (selectedScreenOrientation == ScreenOrientationMode.FORCE_LANDSCAPE) {
                R.id.btnOrientationLandscape
            } else {
                R.id.btnOrientationAuto
            },
        )
        applyScreenOrientationHint(selectedScreenOrientation)

        binding.screenOrientationToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = if (checkedId == R.id.btnOrientationLandscape) {
                ScreenOrientationMode.FORCE_LANDSCAPE
            } else {
                ScreenOrientationMode.AUTO
            }
            selectedScreenOrientation = mode
            CastSessionStore.setScreenOrientationMode(mode)
            applyScreenOrientationHint(mode)
        }
    }

    private fun applyScreenOrientationHint(mode: ScreenOrientationMode) {
        binding.screenOrientationHint.text = if (mode == ScreenOrientationMode.FORCE_LANDSCAPE) {
            getString(R.string.screen_orientation_desc_landscape)
        } else {
            getString(R.string.screen_orientation_desc_auto)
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
        binding.btnBoothHeaderSettings.setOnClickListener {
            openBoothSettingsSheet()
        }
        binding.btnBoothSettings.setOnClickListener {
            openBoothSettingsSheet()
        }
        binding.btnBoothDisconnect.setOnClickListener {
            showExitBoothConfirmDialog()
        }
    }

    private fun applySelectedModeUi(mode: CastMode) {
        binding.screenOrientationSection.visibility =
            if (mode == CastMode.PLAYER) View.VISIBLE else View.GONE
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
        binding.btnOrientationAuto.isEnabled = enabled
        binding.btnOrientationLandscape.isEnabled = enabled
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

    private fun showExitBoothConfirmDialog() {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_exit_booth_title)
            .setMessage(R.string.dialog_exit_booth_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_disconnect) { _, _ ->
                settingsDialog?.dismiss()
                stopActiveSession()
            }
            .show()

        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            ?.setTextColor(ContextCompat.getColor(this, R.color.accent_disconnect))
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CastSessionStore.uiState.collect { state ->
                        renderState(state)
                        syncMiniCamera()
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
                    CastSessionStore.localCameraTrack.collect {
                        syncMiniCamera()
                    }
                }
                launch {
                    CastSessionStore.miniCameraEnabled.collect {
                        syncMiniCamera()
                    }
                }
                launch {
                    CastSessionStore.cameraFormat.collect {
                        syncMiniCamera()
                    }
                }
            }
        }
    }

    private fun renderState(state: CastUiState) {
        val isBoothState = when (state) {
            is CastUiState.Connecting -> state.mode.isBoothMode
            is CastUiState.Live -> state.mode.isBoothMode
            is CastUiState.Stopping -> state.mode.isBoothMode
            is CastUiState.Idle -> false
        }
        val keepScreenOn = when (state) {
            is CastUiState.Connecting -> state.mode.isBoothMode
            is CastUiState.Live -> state.mode.isBoothMode
            else -> false
        }
        updateKeepScreenOn(keepScreenOn)

        if (isBoothPaddingApplied != isBoothState) {
            applyRootPadding(isBoothState)
        }

        if (!isBoothState && settingsDialog?.isShowing == true) {
            settingsDialog?.dismiss()
        }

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
                    binding.boothBadge.text = getString(R.string.booth_stopping_pill)
                    binding.boothBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                    binding.boothLiveDot.backgroundTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_muted))
                    binding.btnToggleMic.isEnabled = false
                    binding.btnToggleCamera.isEnabled = false
                    binding.btnSwitchCamera.isEnabled = false
                    binding.btnBoothSettings.isEnabled = false
                    binding.btnBoothHeaderSettings.isEnabled = false
                    binding.btnBoothDisconnect.isEnabled = false
                    applyBoothButtonLabels(state, isLandscapeOrientation())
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
        val isLandscape = isLandscapeOrientation()
        binding.standardScroll.visibility = View.GONE
        binding.boothSection.visibility = View.VISIBLE
        binding.btnBoothHeaderSettings.visibility = if (isLandscape) View.GONE else View.VISIBLE

        val cyanColor = ContextCompat.getColor(this, R.color.accent_cyan)
        binding.boothBadge.text = getString(R.string.booth_connecting_pill_format, state.roomTitle)
        binding.boothBadge.setTextColor(cyanColor)
        binding.boothLiveDot.backgroundTintList = ColorStateList.valueOf(cyanColor)

        binding.gameVideoPlaceholderTitle.text = if (state.mode == CastMode.CASTER) {
            getString(R.string.status_starting_booth_caster)
        } else {
            getString(R.string.status_starting_booth_co_caster)
        }

        val showCameraControls = state.mode.usesCamera
        binding.btnToggleCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.btnSwitchCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE

        binding.btnToggleMic.isEnabled = false
        binding.btnToggleCamera.isEnabled = false
        binding.btnSwitchCamera.isEnabled = false
        binding.btnBoothSettings.isEnabled = false
        binding.btnBoothHeaderSettings.isEnabled = false
        binding.btnBoothDisconnect.isEnabled = true

        applyBoothButtonLabels(state, isLandscape)
    }

    private fun renderBoothLive(state: CastUiState.Live) {
        val isLandscape = isLandscapeOrientation()
        binding.standardScroll.visibility = View.GONE
        binding.boothSection.visibility = View.VISIBLE
        binding.btnBoothHeaderSettings.visibility = if (isLandscape) View.GONE else View.VISIBLE

        val greenColor = ContextCompat.getColor(this, R.color.accent_green)
        binding.boothBadge.text = getString(R.string.booth_live_pill_format, state.roomTitle)
        binding.boothBadge.setTextColor(greenColor)
        binding.boothLiveDot.backgroundTintList = ColorStateList.valueOf(greenColor)
        binding.gameVideoPlaceholderTitle.text = getString(R.string.booth_waiting_video)

        val routeText = state.audioRoute.outputLabel.ifEmpty {
            if (state.audioOutputPreference == CastAudioOutputPreference.SPEAKER) {
                getString(R.string.audio_route_speaker)
            } else {
                getString(R.string.audio_output_headphones)
            }
        }
        binding.boothAudioRoute.text = routeText
        binding.boothAudioIcon.setImageResource(
            if (state.audioOutputPreference == CastAudioOutputPreference.SPEAKER) {
                R.drawable.ic_speaker
            } else {
                R.drawable.ic_headset
            },
        )

        // Estado del botón Micrófono ON/OFF
        binding.btnToggleMic.isEnabled = true
        if (state.isMicMuted) {
            val redColor = ContextCompat.getColor(this, R.color.accent_red)
            val whiteColor = ContextCompat.getColor(this, R.color.white)
            binding.btnToggleMic.setIconResource(R.drawable.ic_mic_off)
            binding.btnToggleMic.backgroundTintList = ColorStateList.valueOf(redColor)
            binding.btnToggleMic.setTextColor(whiteColor)
            binding.btnToggleMic.iconTint = ColorStateList.valueOf(whiteColor)
            binding.btnToggleMic.contentDescription = getString(R.string.btn_mic_off)
        } else {
            val darkColor = ContextCompat.getColor(this, R.color.bg_base)
            binding.btnToggleMic.setIconResource(R.drawable.ic_mic_on)
            binding.btnToggleMic.backgroundTintList = ColorStateList.valueOf(greenColor)
            binding.btnToggleMic.setTextColor(darkColor)
            binding.btnToggleMic.iconTint = ColorStateList.valueOf(darkColor)
            binding.btnToggleMic.contentDescription = getString(R.string.btn_mic_on)
        }

        // Controles de cámara únicamente en Modo Caster
        val showCameraControls = state.mode.usesCamera
        binding.btnToggleCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE
        binding.btnSwitchCamera.visibility = if (showCameraControls) View.VISIBLE else View.GONE

        if (showCameraControls) {
            binding.btnToggleCamera.isEnabled = true
            binding.btnSwitchCamera.isEnabled = state.isCameraEnabled
            binding.btnSwitchCamera.alpha = if (state.isCameraEnabled) 1f else 0.45f

            if (state.isCameraEnabled) {
                val cyanColor = ContextCompat.getColor(this, R.color.accent_cyan)
                val darkColor = ContextCompat.getColor(this, R.color.bg_base)
                binding.btnToggleCamera.setIconResource(R.drawable.ic_cam_on)
                binding.btnToggleCamera.backgroundTintList = ColorStateList.valueOf(cyanColor)
                binding.btnToggleCamera.setTextColor(darkColor)
                binding.btnToggleCamera.iconTint = ColorStateList.valueOf(darkColor)
                binding.btnToggleCamera.contentDescription = getString(R.string.btn_cam_on)
            } else {
                val mutedBg = ContextCompat.getColor(this, R.color.bg_surface_elevated)
                val textColor = ContextCompat.getColor(this, R.color.text_secondary)
                binding.btnToggleCamera.setIconResource(R.drawable.ic_cam_off)
                binding.btnToggleCamera.backgroundTintList = ColorStateList.valueOf(mutedBg)
                binding.btnToggleCamera.setTextColor(textColor)
                binding.btnToggleCamera.iconTint = ColorStateList.valueOf(textColor)
                binding.btnToggleCamera.contentDescription = getString(R.string.btn_cam_off)
            }
        }

        binding.btnBoothSettings.isEnabled = true
        binding.btnBoothHeaderSettings.isEnabled = true
        binding.btnBoothDisconnect.isEnabled = true

        applyBoothButtonLabels(state, isLandscape)
        renderMicMeter(CastSessionStore.micMeter.value)
    }

    private fun applyBoothButtonLabels(
        state: CastUiState,
        isLandscape: Boolean,
    ) {
        val liveState = state as? CastUiState.Live
        if (!isLandscape) {
            // Vertical: barra única compacta solo con íconos centrados para cero truncamiento.
            binding.btnToggleMic.text = ""
            binding.btnToggleMic.iconPadding = 0
            binding.btnToggleCamera.text = ""
            binding.btnToggleCamera.iconPadding = 0
            binding.btnSwitchCamera.text = ""
            binding.btnSwitchCamera.iconPadding = 0
            binding.btnBoothSettings.text = ""
            binding.btnBoothSettings.iconPadding = 0
            binding.btnBoothDisconnect.text = ""
            binding.btnBoothDisconnect.iconPadding = 0
        } else {
            // Horizontal: panel derecho 30% con etiquetas claras apiladas.
            val iconGap = (6 * resources.displayMetrics.density).toInt()
            binding.btnToggleMic.text = if (liveState?.isMicMuted == true) {
                getString(R.string.btn_mic_off)
            } else {
                getString(R.string.btn_mic_on)
            }
            binding.btnToggleMic.iconPadding = iconGap
            binding.btnToggleCamera.text = if (liveState?.isCameraEnabled == false) {
                getString(R.string.btn_cam_off)
            } else {
                getString(R.string.btn_cam_on)
            }
            binding.btnToggleCamera.iconPadding = iconGap
            binding.btnSwitchCamera.text = getString(R.string.btn_flip_camera)
            binding.btnSwitchCamera.iconPadding = iconGap
            binding.btnBoothSettings.text = getString(R.string.btn_settings)
            binding.btnBoothSettings.iconPadding = iconGap
            binding.btnBoothDisconnect.text = getString(R.string.btn_disconnect)
            binding.btnBoothDisconnect.iconPadding = iconGap
        }
    }

    private fun renderMicMeter(meter: MicMeterState) {
        val currentState = CastSessionStore.uiState.value
        val isMuted = (currentState as? CastUiState.Live)?.isMicMuted == true

        val progress = if (isMuted) 0 else (meter.level * 100f).toInt().coerceIn(0, 100)
        binding.micLevelBar.setProgressCompat(progress, false)

        val indicatorColor = when {
            isMuted -> ContextCompat.getColor(this, R.color.text_muted)
            meter.isSpeaking -> ContextCompat.getColor(this, R.color.white)
            else -> ContextCompat.getColor(this, R.color.bg_base)
        }
        binding.micLevelBar.setIndicatorColor(indicatorColor)
    }

    private fun openBoothSettingsSheet() {
        val liveState = CastSessionStore.uiState.value as? CastUiState.Live ?: return
        if (!liveState.mode.isBoothMode) return
        if (settingsDialog?.isShowing == true) return

        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogBoothSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                bottomSheet.setBackgroundColor(Color.TRANSPARENT)
                BottomSheetBehavior.from(bottomSheet).apply {
                    skipCollapsed = true
                    state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
        }

        val showCasterOptions = liveState.mode.usesCamera
        sheetBinding.sheetCasterSection.visibility = if (showCasterOptions) View.VISIBLE else View.GONE

        var updatingFormat = false
        var updatingMiniCam = false
        var updatingNs = false
        var updatingOutput = false

        var previewInitialized = false
        var previewTrack: LocalVideoTrack? = null

        fun updatePreviewAspect(format: CasterCameraFormat) {
            val params = sheetBinding.previewContainer.layoutParams
            if (format == CasterCameraFormat.PORTRAIT_9_16) {
                params.width = resources.getDimensionPixelSize(R.dimen.preview_9_16_w)
                params.height = resources.getDimensionPixelSize(R.dimen.preview_9_16_h)
            } else {
                params.width = resources.getDimensionPixelSize(R.dimen.preview_16_9_w)
                params.height = resources.getDimensionPixelSize(R.dimen.preview_16_9_h)
            }
            sheetBinding.previewContainer.layoutParams = params
        }

        fun syncLocalPreview(
            room: Room?,
            track: LocalVideoTrack?,
            cameraEnabled: Boolean,
            isFrontCamera: Boolean,
            format: CasterCameraFormat,
        ) {
            if (!showCasterOptions) return
            updatePreviewAspect(format)

            if (room == null || track == null || !cameraEnabled) {
                previewTrack?.let { prev ->
                    try {
                        prev.removeRenderer(sheetBinding.localPreviewRenderer)
                    } catch (_: Exception) {
                    }
                    previewTrack = null
                }
                sheetBinding.previewOffLabel.visibility = View.VISIBLE
                return
            }

            if (!previewInitialized) {
                try {
                    sheetBinding.previewContainer.clipToOutline = true
                    room.initVideoRenderer(sheetBinding.localPreviewRenderer)
                    sheetBinding.localPreviewRenderer.setScalingType(
                        RendererCommon.ScalingType.SCALE_ASPECT_FILL,
                    )
                    sheetBinding.localPreviewRenderer.setEnableHardwareScaler(false)
                    previewInitialized = true
                } catch (_: Exception) {
                    sheetBinding.previewOffLabel.visibility = View.VISIBLE
                    return
                }
            }

            // Espejo visual únicamente en el preview local con cámara frontal.
            sheetBinding.localPreviewRenderer.setMirror(isFrontCamera)

            if (previewTrack !== track) {
                previewTrack?.let { prev ->
                    try {
                        prev.removeRenderer(sheetBinding.localPreviewRenderer)
                    } catch (_: Exception) {
                    }
                }
                try {
                    track.addRenderer(sheetBinding.localPreviewRenderer)
                    previewTrack = track
                } catch (_: Exception) {
                    previewTrack = null
                    sheetBinding.previewOffLabel.visibility = View.VISIBLE
                    return
                }
            }

            sheetBinding.previewOffLabel.visibility = View.GONE
        }

        sheetBinding.btnCloseSettings.setOnClickListener {
            dialog.dismiss()
        }

        fun syncBackgroundChips(bgMode: CasterBackgroundMode) {
            sheetBinding.btnSheetBgNone.isChecked = bgMode == CasterBackgroundMode.NONE
            sheetBinding.btnSheetBgChroma.isChecked = bgMode == CasterBackgroundMode.CHROMA_GREEN
            sheetBinding.btnSheetBgBlur.isChecked = bgMode == CasterBackgroundMode.BLUR
            sheetBinding.btnSheetBgStudioDark.isChecked = bgMode == CasterBackgroundMode.STUDIO_DARK
            sheetBinding.btnSheetBgStudioNeon.isChecked = bgMode == CasterBackgroundMode.STUDIO_NEON
            sheetBinding.btnSheetBgCustom.isChecked = bgMode == CasterBackgroundMode.CUSTOM_IMAGE
            sheetBinding.btnChangeCustomBg.visibility =
                if (bgMode == CasterBackgroundMode.CUSTOM_IMAGE) View.VISIBLE else View.GONE
        }

        fun onBackgroundModeChipClicked(targetMode: CasterBackgroundMode) {
            if (targetMode == CasterBackgroundMode.CUSTOM_IMAGE &&
                CastSessionStore.customBackgroundUri.value == null
            ) {
                // Mantiene marcado el modo actual hasta que el usuario elija una imagen válida.
                syncBackgroundChips(CastSessionStore.backgroundMode.value)
                launchCustomBackgroundPicker()
                return
            }

            syncBackgroundChips(targetMode)
            CastSessionStore.setBackgroundMode(targetMode)
            val intent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_SET_BACKGROUND_MODE
                putExtra(ScreenShareService.EXTRA_BACKGROUND_MODE, targetMode.id)
            }
            startService(intent)
        }

        if (showCasterOptions) {
            sheetBinding.previewContainer.clipToOutline = true
            updatePreviewAspect(liveState.cameraFormat)

            sheetBinding.sheetFormatToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked || updatingFormat) return@addOnButtonCheckedListener
                val format = if (checkedId == R.id.btnFormat9_16) {
                    CasterCameraFormat.PORTRAIT_9_16
                } else {
                    CasterCameraFormat.LANDSCAPE_16_9
                }
                updatePreviewAspect(format)
                CastSessionStore.setCameraFormat(format)
                val intent = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_SET_CAMERA_FORMAT
                    putExtra(ScreenShareService.EXTRA_CAMERA_FORMAT, format.id)
                }
                startService(intent)
            }

            sheetBinding.btnSheetBgNone.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.NONE)
            }
            sheetBinding.btnSheetBgChroma.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.CHROMA_GREEN)
            }
            sheetBinding.btnSheetBgBlur.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.BLUR)
            }
            sheetBinding.btnSheetBgStudioDark.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.STUDIO_DARK)
            }
            sheetBinding.btnSheetBgStudioNeon.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.STUDIO_NEON)
            }
            sheetBinding.btnSheetBgCustom.setOnClickListener {
                onBackgroundModeChipClicked(CasterBackgroundMode.CUSTOM_IMAGE)
            }
            sheetBinding.btnChangeCustomBg.setOnClickListener {
                launchCustomBackgroundPicker()
            }

            sheetBinding.sheetMiniCamSwitch.setOnCheckedChangeListener { _, isChecked ->
                if (updatingMiniCam) return@setOnCheckedChangeListener
                CastSessionStore.setMiniCameraEnabled(isChecked)
                val intent = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_SET_MINI_CAMERA
                    putExtra(ScreenShareService.EXTRA_MINI_CAMERA, isChecked)
                }
                startService(intent)
            }
        }

        val initialVolumePercent = (CastSessionStore.gameVolume.value * 100f).toInt().coerceIn(0, 100)
        sheetBinding.sheetVolumeSlider.value = initialVolumePercent.toFloat()
        sheetBinding.sheetVolumePercent.text = getString(
            R.string.booth_volume_percent_format,
            initialVolumePercent,
        )
        sheetBinding.sheetVolumeSlider.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt().coerceIn(0, 100)
            sheetBinding.sheetVolumePercent.text = getString(
                R.string.booth_volume_percent_format,
                percent,
            )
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

        sheetBinding.sheetNoiseSuppressionSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingNs) return@setOnCheckedChangeListener
            CastSessionStore.setNoiseSuppressionEnabled(isChecked)
            val nsIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_SET_NOISE_SUPPRESSION
                putExtra(ScreenShareService.EXTRA_NOISE_SUPPRESSION, isChecked)
            }
            startService(nsIntent)
        }

        sheetBinding.sheetAudioOutputToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingOutput) return@addOnButtonCheckedListener
            val pref = if (checkedId == R.id.btnOutputHeadphones) {
                CastAudioOutputPreference.HEADPHONES
            } else {
                CastAudioOutputPreference.SPEAKER
            }
            CastSessionStore.setAudioOutputPreference(pref)
            val outIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_SET_AUDIO_OUTPUT
                putExtra(ScreenShareService.EXTRA_AUDIO_OUTPUT, pref.id)
            }
            startService(outIntent)
        }

        // Estado inicial de controles del BottomSheet
        updatingFormat = true
        sheetBinding.sheetFormatToggleGroup.check(
            if (liveState.cameraFormat == CasterCameraFormat.PORTRAIT_9_16) {
                R.id.btnFormat9_16
            } else {
                R.id.btnFormat16_9
            },
        )
        updatingFormat = false

        syncBackgroundChips(CastSessionStore.backgroundMode.value)

        updatingMiniCam = true
        sheetBinding.sheetMiniCamSwitch.isChecked = CastSessionStore.miniCameraEnabled.value
        updatingMiniCam = false

        updatingNs = true
        sheetBinding.sheetNoiseSuppressionSwitch.isChecked = liveState.noiseSuppressionEnabled
        updatingNs = false

        updatingOutput = true
        sheetBinding.sheetAudioOutputToggleGroup.check(
            if (liveState.audioOutputPreference == CastAudioOutputPreference.HEADPHONES) {
                R.id.btnOutputHeadphones
            } else {
                R.id.btnOutputSpeaker
            },
        )
        updatingOutput = false

        syncLocalPreview(
            room = CastSessionStore.activeRoom.value,
            track = CastSessionStore.localCameraTrack.value,
            cameraEnabled = liveState.isCameraEnabled,
            isFrontCamera = liveState.isFrontCamera,
            format = liveState.cameraFormat,
        )

        settingsObserverJob = lifecycleScope.launch {
            launch {
                CastSessionStore.uiState.collect { ui ->
                    val current = ui as? CastUiState.Live
                    if (current == null || !current.mode.isBoothMode) {
                        dialog.dismiss()
                        return@collect
                    }
                    syncLocalPreview(
                        room = CastSessionStore.activeRoom.value,
                        track = CastSessionStore.localCameraTrack.value,
                        cameraEnabled = current.isCameraEnabled,
                        isFrontCamera = current.isFrontCamera,
                        format = current.cameraFormat,
                    )
                }
            }
            launch {
                CastSessionStore.localCameraTrack.collect { track ->
                    val current = CastSessionStore.uiState.value as? CastUiState.Live ?: return@collect
                    syncLocalPreview(
                        room = CastSessionStore.activeRoom.value,
                        track = track,
                        cameraEnabled = current.isCameraEnabled,
                        isFrontCamera = current.isFrontCamera,
                        format = current.cameraFormat,
                    )
                }
            }
            launch {
                CastSessionStore.cameraFormat.collect { format ->
                    val targetId = if (format == CasterCameraFormat.PORTRAIT_9_16) {
                        R.id.btnFormat9_16
                    } else {
                        R.id.btnFormat16_9
                    }
                    if (sheetBinding.sheetFormatToggleGroup.checkedButtonId != targetId) {
                        updatingFormat = true
                        sheetBinding.sheetFormatToggleGroup.check(targetId)
                        updatingFormat = false
                    }
                    updatePreviewAspect(format)
                }
            }
            launch {
                CastSessionStore.backgroundMode.collect { bg ->
                    syncBackgroundChips(bg)
                }
            }
            launch {
                CastSessionStore.miniCameraEnabled.collect { enabled ->
                    if (sheetBinding.sheetMiniCamSwitch.isChecked != enabled) {
                        updatingMiniCam = true
                        sheetBinding.sheetMiniCamSwitch.isChecked = enabled
                        updatingMiniCam = false
                    }
                }
            }
            launch {
                CastSessionStore.noiseSuppressionEnabled.collect { enabled ->
                    if (sheetBinding.sheetNoiseSuppressionSwitch.isChecked != enabled) {
                        updatingNs = true
                        sheetBinding.sheetNoiseSuppressionSwitch.isChecked = enabled
                        updatingNs = false
                    }
                }
            }
            launch {
                CastSessionStore.audioOutputPreference.collect { pref ->
                    val targetId = if (pref == CastAudioOutputPreference.HEADPHONES) {
                        R.id.btnOutputHeadphones
                    } else {
                        R.id.btnOutputSpeaker
                    }
                    if (sheetBinding.sheetAudioOutputToggleGroup.checkedButtonId != targetId) {
                        updatingOutput = true
                        sheetBinding.sheetAudioOutputToggleGroup.check(targetId)
                        updatingOutput = false
                    }
                }
            }
            launch {
                CastSessionStore.gameVolume.collect { volume ->
                    val percent = (volume * 100f).toInt().coerceIn(0, 100)
                    if (sheetBinding.sheetVolumeSlider.value.toInt() != percent) {
                        sheetBinding.sheetVolumeSlider.value = percent.toFloat()
                    }
                    sheetBinding.sheetVolumePercent.text = getString(
                        R.string.booth_volume_percent_format,
                        percent,
                    )
                }
            }
        }

        dialog.setOnDismissListener {
            settingsObserverJob?.cancel()
            settingsObserverJob = null

            previewTrack?.let { prev ->
                try {
                    prev.removeRenderer(sheetBinding.localPreviewRenderer)
                } catch (_: Exception) {
                }
                previewTrack = null
            }

            if (previewInitialized) {
                previewInitialized = false
                try {
                    sheetBinding.localPreviewRenderer.release()
                } catch (_: Exception) {
                }
            }

            settingsDialog = null
        }

        settingsDialog = dialog
        dialog.show()
    }

    private fun launchCustomBackgroundPicker() {
        try {
            if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this)) {
                pickVisualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            } else {
                legacyImagePickerLauncher.launch("image/*")
            }
        } catch (_: Exception) {
            try {
                legacyImagePickerLauncher.launch("image/*")
            } catch (_: Exception) {
                Toast.makeText(this, R.string.error_custom_bg_load, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handlePickedCustomBackground(uri: Uri?) {
        if (uri == null) {
            return
        }
        val intent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_SET_CUSTOM_BACKGROUND
            putExtra(ScreenShareService.EXTRA_CUSTOM_BG_URI, uri.toString())
        }
        startService(intent)
    }

    private fun syncRendererWithRoom(room: Room?) {
        if (room == null) {
            releaseMiniCameraRenderer()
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
        syncMiniCamera()
    }

    private fun syncMiniCamera() {
        val liveState = CastSessionStore.uiState.value as? CastUiState.Live
        val room = CastSessionStore.activeRoom.value
        val track = CastSessionStore.localCameraTrack.value
        if (
            liveState == null ||
            !liveState.mode.usesCamera ||
            !CastSessionStore.miniCameraEnabled.value ||
            !liveState.isCameraEnabled ||
            room == null ||
            track == null
        ) {
            releaseMiniCameraRenderer()
            return
        }

        val format = CastSessionStore.cameraFormat.value
        val miniWidth = resources.getDimensionPixelSize(
            if (format == CasterCameraFormat.PORTRAIT_9_16) R.dimen.mini_cam_9_16_w else R.dimen.mini_cam_16_9_w,
        )
        val miniHeight = resources.getDimensionPixelSize(
            if (format == CasterCameraFormat.PORTRAIT_9_16) R.dimen.mini_cam_9_16_h else R.dimen.mini_cam_16_9_h,
        )
        val containerLp = binding.boothMiniCamContainer.layoutParams
        if (containerLp.width != miniWidth || containerLp.height != miniHeight) {
            containerLp.width = miniWidth
            containerLp.height = miniHeight
            binding.boothMiniCamContainer.layoutParams = containerLp
        }

        binding.boothMiniCamContainer.clipToOutline = true
        binding.boothMiniCamContainer.visibility = View.VISIBLE
        updateGameFeedLabelMarginEnd(miniWidth + (20 * resources.displayMetrics.density).toInt())

        if (miniCamInitializedForRoom !== room || miniCamRenderer == null) {
            detachMiniCamTrack()
            miniCamRenderer?.let { oldRenderer ->
                try {
                    oldRenderer.release()
                } catch (_: Exception) {
                }
                binding.boothMiniCamContainer.removeView(oldRenderer)
            }
            miniCamRenderer = null
            miniCamInitializedForRoom = null

            val createdRenderer = TextureViewRenderer(this)
            val rendererLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            binding.boothMiniCamContainer.addView(createdRenderer, rendererLp)

            try {
                room.initVideoRenderer(createdRenderer)
                createdRenderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                createdRenderer.setEnableHardwareScaler(false)
                miniCamRenderer = createdRenderer
                miniCamInitializedForRoom = room
            } catch (_: Exception) {
                binding.boothMiniCamContainer.removeView(createdRenderer)
                miniCamRenderer = null
                miniCamInitializedForRoom = null
                binding.boothMiniCamContainer.visibility = View.GONE
                updateGameFeedLabelMarginEnd((10 * resources.displayMetrics.density).toInt())
                return
            }
        }

        val activeRenderer = miniCamRenderer ?: return
        activeRenderer.setMirror(liveState.isFrontCamera)

        if (currentMiniCamTrack !== track) {
            detachMiniCamTrack()
            try {
                track.addRenderer(activeRenderer)
                currentMiniCamTrack = track
            } catch (_: Exception) {
                currentMiniCamTrack = null
                releaseMiniCameraRenderer()
            }
        }
    }

    private fun updateGameFeedLabelMarginEnd(marginEndPx: Int) {
        val lp = binding.gameFeedLabel.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.marginEnd != marginEndPx) {
            lp.marginEnd = marginEndPx
            binding.gameFeedLabel.layoutParams = lp
        }
    }

    private fun detachMiniCamTrack() {
        val prevTrack = currentMiniCamTrack
        val activeRenderer = miniCamRenderer
        currentMiniCamTrack = null
        if (prevTrack != null && activeRenderer != null) {
            try {
                prevTrack.removeRenderer(activeRenderer)
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseMiniCameraRenderer() {
        detachMiniCamTrack()
        val oldRenderer = miniCamRenderer
        miniCamRenderer = null
        miniCamInitializedForRoom = null
        if (oldRenderer != null) {
            try {
                oldRenderer.release()
            } catch (_: Exception) {
            }
            binding.boothMiniCamContainer.removeView(oldRenderer)
        }
        binding.boothMiniCamContainer.visibility = View.GONE
        updateGameFeedLabelMarginEnd((10 * resources.displayMetrics.density).toInt())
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
