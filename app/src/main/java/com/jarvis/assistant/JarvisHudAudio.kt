package com.jarvis.assistant

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

object JarvisHudAudio {
    private const val RATE = 22050

    fun play(type: String, enabled: Boolean = true) {
        if (!enabled) return
        Thread {
            try {
                val tones: List<Triple<Double, Double, Int>> = when (type) {
                    "startup" -> listOf(Triple(330.0, 520.0, 120), Triple(520.0, 880.0, 180))
                    "listen" -> listOf(Triple(660.0, 990.0, 90))
                    "ok" -> listOf(Triple(580.0, 740.0, 70), Triple(880.0, 1080.0, 95))
                    "alert" -> listOf(Triple(780.0, 620.0, 110), Triple(780.0, 620.0, 110))
                    "error" -> listOf(Triple(320.0, 170.0, 210))
                    "done" -> listOf(Triple(523.0, 523.0, 90), Triple(659.0, 659.0, 90), Triple(784.0, 1046.0, 200))
                    else -> listOf(Triple(920.0, 1120.0, 45))
                }
                val totalMs = tones.sumOf { it.third }
                val totalSamples = (RATE * totalMs) / 1000
                val pcm = ShortArray(totalSamples)
                var pos = 0
                for ((f1, f2, ms) in tones) {
                    val count = (RATE * ms) / 1000
                    var phase = 0.0
                    for (i in 0 until count) {
                        if (pos >= pcm.size) break
                        val t = i.toDouble() / count
                        val freq = f1 + (f2 - f1) * t
                        phase += 2.0 * PI * freq / RATE
                        val env = sin(PI * t) * exp(-1.2 * t)
                        val wave = sin(phase) + 0.18 * sin(phase * 2.0)
                        pcm[pos++] = (wave * env * 12000.0).toInt().coerceIn(-32767, 32767).toShort()
                    }
                }
                val bytes = pcm.size * 2
                if (bytes <= 0) return@Thread
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(totalMs + 90L)
                track.stop()
                track.release()
            } catch (_: Exception) { }
        }.start()
    }
}
