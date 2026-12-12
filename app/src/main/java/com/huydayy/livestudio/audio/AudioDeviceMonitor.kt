package com.huydayy.livestudio.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

data class StudioAudioDevice(
    val id: Int,
    val name: String,
    val type: String,
    val isInput: Boolean
)

class AudioDeviceMonitor(context: Context) {
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var onDevicesChanged: (() -> Unit)? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onDevicesChanged?.invoke()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onDevicesChanged?.invoke()
        }
    }

    fun start(onChanged: () -> Unit) {
        onDevicesChanged = onChanged
        audioManager.registerAudioDeviceCallback(callback, mainHandler)
    }

    fun stop() {
        audioManager.unregisterAudioDeviceCallback(callback)
        onDevicesChanged = null
    }

    fun readDevices(): List<StudioAudioDevice> {
        return audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            StudioAudioDevice(
                id = device.id,
                name = device.productName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "Thiết bị âm thanh",
                type = deviceTypeName(device.type),
                isInput = device.isSource
            )
        }
    }

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Microphone tích hợp"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Loa điện thoại"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Tai nghe dây có microphone"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Tai nghe dây"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "Tai nghe USB"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "Thiết bị USB"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset (SCO)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        else -> "Thiết bị âm thanh khác"
    }
}
