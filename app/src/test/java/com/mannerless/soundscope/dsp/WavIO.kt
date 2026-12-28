package com.mannerless.soundscope.dsp

import java.io.File
import javax.sound.sampled.AudioSystem

/** WAV reader for JVM unit tests only (javax.sound.sampled isn't available on
 * Android at runtime - the app's real capture path never reads a WAV file). */
object WavIO {
    fun readMono(file: File): Pair<DoubleArray, Int> {
        AudioSystem.getAudioInputStream(file).use { ais ->
            val format = ais.format
            val sr = format.sampleRate.toInt()
            val channels = format.channels
            val bytesPerSample = format.sampleSizeInBits / 8
            val bytes = ais.readAllBytes()
            val frameCount = bytes.size / (bytesPerSample * channels)
            val out = DoubleArray(frameCount)
            var p = 0
            for (i in 0 until frameCount) {
                var sum = 0.0
                for (c in 0 until channels) {
                    val lo = bytes[p].toInt() and 0xFF
                    val hi = bytes[p + 1].toInt()
                    val sample = (hi shl 8) or lo
                    sum += sample / 32768.0
                    p += bytesPerSample
                }
                out[i] = sum / channels
            }
            return out to sr
        }
    }
}
