package com.driftmode.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Low-latency, zero-allocation soft mechanical click using a static PCM AudioTrack.
 * Fires on centre crossing and snap completion. No haptics.
 */
class CenterClickAudio {
    private var track: AudioTrack? = null
    private var lastVolume: Float = -1f

    fun init() {
        if (track != null) return
        runCatching {
            val sampleRate = 44100
            val durationSamples = (sampleRate * 0.014f).toInt() // 14 ms soft click
            val pcm = ShortArray(durationSamples)
            for (i in 0 until durationSamples) {
                val t = i.toFloat() / sampleRate
                val env = exp(-t * 320.0).toFloat()
                val tone = sin(2.0 * PI * 1450.0 * t).toFloat() * 0.6f +
                    sin(2.0 * PI * 720.0 * t).toFloat() * 0.4f
                pcm[i] = (tone * env * 14000f).toInt().coerceIn(-32767, 32767).toShort()
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            t.write(pcm, 0, pcm.size)
            track = t
        }
    }

    fun play(volume: Float) {
        val t = track ?: return
        val v = volume.coerceIn(0f, 1f)
        if (v <= 0.01f) return
        runCatching {
            if (v != lastVolume) {
                t.setVolume(v)
                lastVolume = v
            }
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                t.pause()
            }
            t.reloadStaticData()
            t.play()
        }
    }

    fun release() {
        runCatching {
            track?.stop()
            track?.release()
        }
        track = null
    }
}
