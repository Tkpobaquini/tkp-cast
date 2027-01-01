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

data class AudioRouteInfo(
    val outputLabel: String = "",
    val hasHeadsetConnected: Boolean = false,
    val hasUsbMicConnected: Boolean = false,
)

/**
 * Gestiona el enrutamiento de audio para cabina (Caster / Co-Caster):
 * - Prioriza audífonos con cable / USB-C y Bluetooth sobre el altavoz.
 * - Soporta micrófonos USB-C (lavalier) sin desviar la salida al altavoz.
 * - No se instancia en Modo Jugador para no alterar el audio del juego.
 */
class CastAudioRouter(
    private val context: Context,
    private val onRouteChanged: (AudioRouteInfo) -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var registered = false
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneOn: Boolean? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            enforcePreferredRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            enforcePreferredRoute()
        }
    }

    /**
     * Crea un [AudioSwitchHandler] configurado antes de conectar la sala LiveKit.
     */
    fun createAudioSwitchHandler(): AudioSwitchHandler {
        return AudioSwitchHandler(context).apply {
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
    }

    fun start() {
        if (registered) return
        registered = true
        previousAudioMode = audioManager.mode
        @Suppress("DEPRECATION")
        previousSpeakerphoneOn = audioManager.isSpeakerphoneOn

        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        enforcePreferredRoute()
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            enforceCommunicationDeviceApi31()
        } else {
            enforceLegacyRoute(hasExternalHeadset)
        }

        val label = resolveOutputLabel(outputs, hasExternalHeadset, hasUsbMic)
        onRouteChanged(
            AudioRouteInfo(
                outputLabel = label,
                hasHeadsetConnected = hasExternalHeadset,
                hasUsbMicConnected = hasUsbMic,
            ),
        )
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun enforceCommunicationDeviceApi31() {
        try {
            val candidates = audioManager.availableCommunicationDevices
            val preferredExternal = pickPreferredExternalDevice(candidates)
            val current = audioManager.communicationDevice

            if (preferredExternal != null) {
                if (current?.id != preferredExternal.id) {
                    audioManager.setCommunicationDevice(preferredExternal)
                }
            } else if (current != null && isExternalHeadsetOutput(current)) {
                audioManager.clearCommunicationDevice()
            }
        } catch (_: Exception) {
            // Algunos fabricantes restringen setCommunicationDevice fuera de foco de audio.
        }
    }

    private fun enforceLegacyRoute(hasExternalHeadset: Boolean) {
        try {
            if (hasExternalHeadset) {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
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
        hasExternalHeadset: Boolean,
        hasUsbMic: Boolean,
    ): String {
        val outputName = when {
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
            else -> context.getString(R.string.audio_route_speaker)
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
    }
}
