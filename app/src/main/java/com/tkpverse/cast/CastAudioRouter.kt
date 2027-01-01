package com.tkpverse.cast

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import com.twilio.audioswitch.AudioDevice
import io.livekit.android.audio.AudioSwitchHandler

enum class CastAudioOutputPreference(val id: String) {
    SPEAKER("speaker"),
    HEADPHONES("headphones");

    companion object {
        fun fromId(raw: String?): CastAudioOutputPreference {
            return entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: SPEAKER
        }
    }
}

data class AudioRouteInfo(
    val outputLabel: String = "",
    val hasHeadsetConnected: Boolean = false,
    val hasUsbMicConnected: Boolean = false,
    val effectivePreference: CastAudioOutputPreference = CastAudioOutputPreference.SPEAKER,
)

/**
 * Gestiona el enrutamiento de audio para cabina (Caster / Co-Caster):
 * - Al iniciar, usa [CastAudioOutputPreference.HEADPHONES] solo si hay auriculares/Bluetooth
 *   conectados; en caso contrario arranca en [CastAudioOutputPreference.SPEAKER].
 * - Permite alternar manualmente en caliente entre Altavoz y Audífonos desde Ajustes.
 * - Soporta micrófonos USB-C (lavalier) sin desviar la salida al altavoz.
 * - No se instancia en Modo Jugador para no alterar el audio del juego.
 */
class CastAudioRouter(
    private val context: Context,
    private val onRouteChanged: (AudioRouteInfo) -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var audioSwitchHandler: AudioSwitchHandler? = null
    private var registered = false
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneOn: Boolean? = null

    @Volatile
    private var outputPreference: CastAudioOutputPreference? = null

    private var lastHadExternalHeadset = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val hasExternalNow = hasExternalHeadsetOutput()
            if (hasExternalNow && !lastHadExternalHeadset) {
                // Al conectar audífonos/Bluetooth en vivo, cambiar automáticamente a ellos.
                outputPreference = CastAudioOutputPreference.HEADPHONES
            }
            enforcePreferredRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val hasExternalNow = hasExternalHeadsetOutput()
            if (!hasExternalNow && lastHadExternalHeadset && outputPreference == CastAudioOutputPreference.HEADPHONES) {
                outputPreference = CastAudioOutputPreference.SPEAKER
            }
            enforcePreferredRoute()
        }
    }

    /**
     * Crea un [AudioSwitchHandler] configurado antes de conectar la sala LiveKit.
     */
    fun createAudioSwitchHandler(): AudioSwitchHandler {
        val handler = AudioSwitchHandler(context).apply {
            manageAudioFocus = true
            audioMode = AudioManager.MODE_IN_COMMUNICATION
            forceHandleAudioRouting = true
            preferredDeviceList = listOf(
                AudioDevice.WiredHeadset::class.java,
                AudioDevice.BluetoothHeadset::class.java,
                AudioDevice.Speakerphone::class.java,
                AudioDevice.Earpiece::class.java,
            )
        }
        audioSwitchHandler = handler
        return handler
    }

    fun start() {
        if (registered) return
        registered = true
        previousAudioMode = audioManager.mode
        @Suppress("DEPRECATION")
        previousSpeakerphoneOn = audioManager.isSpeakerphoneOn

        val hasExternalNow = hasExternalHeadsetOutput()
        lastHadExternalHeadset = hasExternalNow
        if (outputPreference == null) {
            outputPreference = if (hasExternalNow) {
                CastAudioOutputPreference.HEADPHONES
            } else {
                CastAudioOutputPreference.SPEAKER
            }
        }

        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        enforcePreferredRoute()
    }

    fun setOutputPreference(preference: CastAudioOutputPreference) {
        outputPreference = preference
        enforcePreferredRoute()
    }

    fun getOutputPreference(): CastAudioOutputPreference {
        return outputPreference ?: if (hasExternalHeadsetOutput()) {
            CastAudioOutputPreference.HEADPHONES
        } else {
            CastAudioOutputPreference.SPEAKER
        }
    }

    fun enforcePreferredRoute() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)

        val hasUsbMic = inputs.any { device ->
            device.isSource && (
                device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET
                )
        }

        val hasExternalHeadset = outputs.any { isExternalHeadsetOutput(it) }
        lastHadExternalHeadset = hasExternalHeadset

        val activePreference = outputPreference ?: if (hasExternalHeadset) {
            CastAudioOutputPreference.HEADPHONES
        } else {
            CastAudioOutputPreference.SPEAKER
        }
        outputPreference = activePreference

        syncAudioSwitchDevice(activePreference)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            enforceCommunicationDeviceApi31(activePreference)
        } else {
            enforceLegacyRoute(activePreference)
        }

        val label = resolveOutputLabel(outputs, activePreference, hasExternalHeadset, hasUsbMic)
        onRouteChanged(
            AudioRouteInfo(
                outputLabel = label,
                hasHeadsetConnected = hasExternalHeadset,
                hasUsbMicConnected = hasUsbMic,
                effectivePreference = activePreference,
            ),
        )
    }

    private fun syncAudioSwitchDevice(preference: CastAudioOutputPreference) {
        val handler = audioSwitchHandler ?: return
        try {
            val devices = handler.availableAudioDevices
            val target = when (preference) {
                CastAudioOutputPreference.SPEAKER ->
                    devices.firstOrNull { it is AudioDevice.Speakerphone }

                CastAudioOutputPreference.HEADPHONES ->
                    devices.firstOrNull { it is AudioDevice.WiredHeadset }
                        ?: devices.firstOrNull { it is AudioDevice.BluetoothHeadset }
                        ?: devices.firstOrNull { it is AudioDevice.Earpiece }
            }
            if (target != null && handler.selectedAudioDevice != target) {
                handler.selectDevice(target)
            }
        } catch (_: Exception) {
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun enforceCommunicationDeviceApi31(preference: CastAudioOutputPreference) {
        try {
            val candidates = audioManager.availableCommunicationDevices
            val current = audioManager.communicationDevice
            val targetDevice = when (preference) {
                CastAudioOutputPreference.SPEAKER ->
                    candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

                CastAudioOutputPreference.HEADPHONES ->
                    pickPreferredExternalDevice(candidates)
                        ?: candidates.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }

            if (targetDevice != null) {
                if (current?.id != targetDevice.id) {
                    audioManager.setCommunicationDevice(targetDevice)
                }
            }
        } catch (_: Exception) {
            // Algunos fabricantes restringen setCommunicationDevice fuera de foco de audio.
        }
    }

    private fun enforceLegacyRoute(preference: CastAudioOutputPreference) {
        try {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = (preference == CastAudioOutputPreference.SPEAKER)
        } catch (_: Exception) {
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun pickPreferredExternalDevice(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
        return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET && it.isSink }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET && it.isSink }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES && it.isSink }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE && it.isSink }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET && it.isSink }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.isSink }
    }

    private fun hasExternalHeadsetOutput(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { isExternalHeadsetOutput(it) }
    }

    private fun isExternalHeadsetOutput(device: AudioDeviceInfo): Boolean {
        if (!device.isSink) return false
        return when (device.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            -> true

            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                } else {
                    false
                }
            }
        }
    }

    private fun resolveOutputLabel(
        outputs: Array<out AudioDeviceInfo>,
        preference: CastAudioOutputPreference,
        hasExternalHeadset: Boolean,
        hasUsbMic: Boolean,
    ): String {
        val outputName = if (preference == CastAudioOutputPreference.SPEAKER) {
            context.getString(R.string.audio_route_speaker)
        } else {
            when {
                outputs.any { it.isSink && it.type == AudioDeviceInfo.TYPE_USB_HEADSET } ->
                    context.getString(R.string.audio_route_usb_headset)

                outputs.any {
                    it.isSink && (
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        )
                } -> context.getString(R.string.audio_route_wired_headset)

                outputs.any { it.isSink && it.type == AudioDeviceInfo.TYPE_USB_DEVICE } ->
                    context.getString(R.string.audio_route_usb_audio)

                outputs.any {
                    it.isSink && (
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                            (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                                )
                        )
                } -> context.getString(R.string.audio_route_bluetooth)

                hasExternalHeadset -> context.getString(R.string.audio_route_wired_headset)
                else -> context.getString(R.string.audio_output_headphones)
            }
        }

        return if (hasUsbMic) {
            context.getString(R.string.audio_route_with_usb_mic_format, outputName)
        } else {
            outputName
        }
    }

    /**
     * Libera listeners y restaura el estado de [AudioManager].
     * Llamar después de cerrar/liberar la sala LiveKit.
     */
    fun stop() {
        if (registered) {
            registered = false
            try {
                audioManager.unregisterAudioDeviceCallback(deviceCallback)
            } catch (_: Exception) {
            }
        }

        try {
            audioSwitchHandler?.selectDevice(null)
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = previousSpeakerphoneOn ?: false
            } catch (_: Exception) {
            }
        }

        previousAudioMode?.let { savedMode ->
            try {
                audioManager.mode = savedMode
            } catch (_: Exception) {
            }
        }

        previousAudioMode = null
        previousSpeakerphoneOn = null
        outputPreference = null
        audioSwitchHandler = null
    }
}
