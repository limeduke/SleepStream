package com.limeduke.sleepstream

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** Used when "Headphones only" is on. Bluetooth speakers and cars can't be told apart from headphones here. */
object Headphones {
    private val TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
    )
    private val MEDIA = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    /** True if media would currently play through headphones, not just if a pair is connected. */
    fun active(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val route = audio.getAudioDevicesForAttributes(MEDIA)
            return route.isNotEmpty() && route.all { it.type in TYPES }
        }
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in TYPES }
    }
}
