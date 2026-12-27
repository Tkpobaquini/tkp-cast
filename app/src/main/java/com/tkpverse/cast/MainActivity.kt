package com.tkpverse.cast

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var exchanging = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            showInlineStatus(
                getString(R.string.warn_notification_denied),
                isError = false,
            )
        }
        startCodeExchangeAndProjection()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val startIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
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

        binding.btnStartBroadcast.setOnClickListener {
            onStartBroadcastClicked()
        }
        binding.btnStopBroadcast.setOnClickListener {
            stopActiveBroadcast()
        }

        handleDeepLink(intent)
        observeSessionState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!data.scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true)) return
        if (!data.host.equals(DEEP_LINK_HOST, ignoreCase = true)) return

        val code = data.getQueryParameter("code")?.trim().orEmpty()
        if (code.isNotEmpty()) {
            binding.codeInput.setText(code)
            binding.codeInput.setSelection(code.length)
            if (CastSessionStore.uiState.value is CastUiState.Idle) {
                showInlineStatus(
                    getString(R.string.status_code_loaded),
                    isError = false,
                )
            }
        }
    }

    private fun onStartBroadcastClicked() {
        if (exchanging) return
        val code = binding.codeInput.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            showInlineStatus(
                getString(R.string.error_empty_code),
                isError = true,
            )
            return
        }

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

        startCodeExchangeAndProjection()
    }

    private fun startCodeExchangeAndProjection() {
        if (exchanging) return
        val code = binding.codeInput.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            showInlineStatus(getString(R.string.error_empty_code), isError = true)
            return
        }

        exchanging = true
        binding.btnStartBroadcast.isEnabled = false
        binding.codeInput.isEnabled = false
        binding.btnStartBroadcast.text = getString(R.string.btn_validating)
        showInlineStatus(getString(R.string.status_validating_code), isError = false)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                CastExchangeClient.exchangeCode(code)
            }

            exchanging = false
            binding.btnStartBroadcast.text = getString(R.string.btn_start_broadcast)
            binding.btnStartBroadcast.isEnabled = true
            binding.codeInput.isEnabled = true

            when (result) {
                is CastExchangeResult.Success -> {
                    // Código de un solo uso: limpiarlo del campo tras canjearlo.
                    binding.codeInput.setText("")
                    CastSessionStore.setPending(result.session)
                    CastSessionStore.setState(CastUiState.Connecting(result.session.roomTitle))

                    val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
                }

                is CastExchangeResult.Error -> {
                    CastSessionStore.clearPending()
                    showInlineStatus(result.message, isError = true)
                }
            }
        }
    }

    private fun stopActiveBroadcast() {
        val stopIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_STOP
        }
        startService(stopIntent)
    }

    private fun observeSessionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastSessionStore.uiState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: CastUiState) {
        when (state) {
            is CastUiState.Idle -> {
                binding.idleSection.visibility = View.VISIBLE
                binding.liveSection.visibility = View.GONE
                binding.btnStartBroadcast.isEnabled = !exchanging
                binding.codeInput.isEnabled = !exchanging
                if (state.statusMessage != null) {
                    showInlineStatus(state.statusMessage, state.isError)
                }
            }

            is CastUiState.Connecting -> {
                binding.idleSection.visibility = View.GONE
                binding.liveSection.visibility = View.VISIBLE
                binding.liveBadge.text = getString(R.string.badge_connecting)
                binding.liveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                binding.liveRoomTitle.text = state.roomTitle
                binding.liveSpecs.text = getString(R.string.status_starting_capture)
                binding.btnStopBroadcast.isEnabled = true
            }

            is CastUiState.Live -> {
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

            CastUiState.Stopping -> {
                binding.idleSection.visibility = View.GONE
                binding.liveSection.visibility = View.VISIBLE
                binding.liveBadge.text = getString(R.string.badge_stopping)
                binding.liveBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                binding.btnStopBroadcast.isEnabled = false
            }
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
    }
}
