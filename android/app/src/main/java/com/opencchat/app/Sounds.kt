package com.opencchat.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.RingtoneManager
import kotlin.math.PI
import kotlin.math.sin

/**
 * Notification tones synthesized in memory, same names/notes as OpenChat/Sounds.cs.
 * "Нет" disables sound; "Системный" plays the device notification tone.
 */
object Sounds {

    val names = listOf("Нет", "Капля", "Пинг", "Колокольчик", "Мелодия", "Звон", "Системный")
    const val DEFAULT = "Капля"

    private const val SAMPLE_RATE = 44100
    private val keep = ArrayDeque<AudioTrack>()

    fun play(context: Context, name: String) {
        if (name.isBlank() || name == "Нет") return
        try {
            if (name == "Системный") {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                RingtoneManager.getRingtone(context, uri)?.play()
                return
            }
            val samples = synthesize(name)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            synchronized(keep) {
                keep.addLast(track)
                while (keep.size > 6) {
                    try {
                        keep.removeFirst().release()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            // sound is cosmetic: never crash the chat because of it
        }
    }

    private fun synthesize(name: String): ShortArray {
        val freqs: IntArray
        val durs: IntArray
        when (name) {
            "Пинг" -> {
                freqs = intArrayOf(1200); durs = intArrayOf(90)
            }
            "Колокольчик" -> {
                freqs = intArrayOf(988, 1319); durs = intArrayOf(130, 220)
            }
            "Мелодия" -> {
                freqs = intArrayOf(523, 659, 784); durs = intArrayOf(120, 120, 220)
            }
            "Звон" -> {
                freqs = intArrayOf(1046, 0, 1046, 0, 1046); durs = intArrayOf(100, 60, 100, 60, 180)
            }
            else -> {
                freqs = intArrayOf(880, 1320); durs = intArrayOf(90, 130)
            }
        }

        var total = 0
        for (d in durs) total += (SAMPLE_RATE * d / 1000.0).toInt()

        val samples = ShortArray(total)
        var pos = 0
        for (s in freqs.indices) {
            val count = (SAMPLE_RATE * durs[s] / 1000.0).toInt()
            val freq = freqs[s].toDouble()
            for (i in 0 until count) {
                if (pos >= total) break
                if (freq <= 0.0) {
                    samples[pos++] = 0
                    continue
                }
                val t = i.toDouble() / SAMPLE_RATE
                var env = 1.0
                val edge = count / 8
                if (edge > 0) {
                    if (i < edge) env = i.toDouble() / edge
                    else if (i > count - edge) env = (count - i).toDouble() / edge
                }
                val v = sin(2.0 * PI * freq * t) * 0.4 * env
                samples[pos++] = (v * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return samples
    }
}
