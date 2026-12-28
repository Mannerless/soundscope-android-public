package com.mannerless.soundscope.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class DspTest {

    private fun sine(freqHz: Double, amp: Double, sr: Int, n: Int): DoubleArray =
        DoubleArray(n) { i -> amp * sin(2.0 * PI * freqHz * i / sr) }

    @Test
    fun `dbfs of full-scale sine is -3_01`() {
        val x = sine(1000.0, 1.0, 16000, 16000)
        assertEquals(-3.01, Dsp.dbfs(x), 0.01)
    }

    @Test
    fun `dbfs of half-amplitude 1kHz tone matches soundscope golden overall_dbfs (-9_03)`() {
        // Same signal as goldens/tone_1khz.wav: 0.5*sin(2*pi*1000*t), 1s @ 16kHz.
        // Python reference (pipeline analyse_file -> "overall_dbfs"): -9.03
        val x = sine(1000.0, 0.5, 16000, 16000)
        assertEquals(-9.03, Dsp.dbfs(x), 0.01)
    }

    @Test
    fun `dbfs of a zero-filled buffer hits the EPS floor, matching soundscope golden silence_json (-240)`() {
        // DoubleArray(1000) is 1000 zeros, not an empty array - dbfs floors at
        // EPS (1e-12) rather than returning -Inf, same as Python's dsp.dbfs().
        // Python reference (goldens/silence.json): "overall_dbfs": -240.0
        assertEquals(-240.0, Dsp.dbfs(DoubleArray(1000)), 1e-9)
    }

    @Test
    fun `dbfs of a truly empty array is negative infinity`() {
        assertTrue(Dsp.dbfs(DoubleArray(0)) == Double.NEGATIVE_INFINITY)
    }

    @Test
    fun `freqs bin 64 is exactly 1000 Hz at 16kHz 1024-fft`() {
        val f = Dsp.freqs(1024, 16000)
        assertEquals(1000.0, f[64], 1e-9)
        assertEquals(513, f.size) // n_fft/2 + 1
    }

    @Test
    fun `stft peak bin for a pure 1kHz tone is bin 64`() {
        val x = sine(1000.0, 0.5, 16000, 16000)
        val spec = Dsp.stft(x, 1024, 256)
        val mag = spec.magnitude()
        // sum energy per bin across all frames, find the argmax
        var bestBin = -1
        var bestEnergy = -1.0
        for (b in mag.indices) {
            var e = 0.0
            for (t in mag[b].indices) e += mag[b][t] * mag[b][t]
            if (e > bestEnergy) { bestEnergy = e; bestBin = b }
        }
        assertEquals(64, bestBin)
    }

    @Test
    fun `istft round-trip reconstructs the original signal`() {
        val rng = Random(42)
        val n = 20000
        val x = DoubleArray(n) { rng.nextDouble(-1.0, 1.0) }
        val spec = Dsp.stft(x, 1024, 256)
        val y = Dsp.istft(spec, 256, length = n)
        var maxErr = 0.0
        for (i in 0 until n) maxErr = maxOf(maxErr, abs(x[i] - y[i]))
        assertTrue("max reconstruction error was $maxErr", maxErr < 1e-6)
    }

    @Test
    fun `convolveSame matches hand-checked box average`() {
        val a = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0)
        val out = Dsp.convolveSame(a, 3)
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 3.0), out.toList())
    }
}
