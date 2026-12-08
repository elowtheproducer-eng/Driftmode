package com.driftmode.stream

import android.content.Context
import android.media.AudioAttributes
import org.webrtc.audio.JavaAudioDeviceModule

object AudioSetup {
    fun createAudioDeviceModule(context: Context): JavaAudioDeviceModule {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        return JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioAttributes(attrs)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseLowLatency(true)
            .createAudioDeviceModule()
    }
}
