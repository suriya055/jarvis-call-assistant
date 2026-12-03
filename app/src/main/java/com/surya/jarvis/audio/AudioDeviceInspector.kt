package com.surya.jarvis.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

object AudioDeviceInspector {

    fun formatAllDevices(context: Context): String {
        val am = context.getSystemService(AudioManager::class.java) ?: return "AudioManager unavailable"
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)

        return buildString {
            appendLine("=== OUTPUT DEVICES (${outputs.size}) ===")
            for (d in outputs) {
                appendLine(formatDevice(d))
            }
            appendLine("=== INPUT DEVICES (${inputs.size}) ===")
            for (d in inputs) {
                appendLine(formatDevice(d))
            }
        }
    }

    fun findTelephonyOutput(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(AudioManager::class.java) ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }

    fun formatDevice(d: AudioDeviceInfo?): String {
        if (d == null) return "null"
        val rates = if (d.sampleRates.isEmpty()) "any" else d.sampleRates.joinToString(",")
        val masks = if (d.channelMasks.isEmpty()) "any" else d.channelMasks.joinToString(",") { "0x${it.toString(16)}" }
        return "id=${d.id} type=${typeName(d.type)}(${d.type}) name=${d.productName} rates=[$rates] ch=[$masks]"
    }

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_BUS -> "BUS"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "SPEAKER_SAFE"
        else -> "TYPE_$type"
    }
}
