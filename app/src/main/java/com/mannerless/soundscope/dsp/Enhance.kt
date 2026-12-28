package com.mannerless.soundscope.dsp

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class Enhanced(
    val signal: DoubleArray,
    val mag: Array<DoubleArray>,
    val magEnh: Array<DoubleArray>,
    val floor: Array<DoubleArray>,
    val gain: Array<DoubleArray>,
    val sr: Int,
    val nFft: Int,
    val hop: Int,
) {
    /** How far the background was pushed down, in dB. */
    val noiseReductionDb: Double by lazy {
        val q = ArrayList<Double>()
        for (row in gain) for (v in row) if (v < 0.9) q.add(v)
        if (q.isEmpty()) return@lazy 0.0
        val sorted = q.toDoubleArray().also { it.sort() }
        val med = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        -20.0 * log10(max(med, EPS))
    }
}

/**
 * Spectral-gating enhancement ported from enhance.py: decision-directed a
 * priori SNR (Ephraim-Malah style) feeding a Wiener gain, with
 * over-subtraction, a gain floor, and 2-D mask smoothing to avoid musical
 * noise.
 */
object Enhance {
    fun enhance(
        x: DoubleArray, sr: Int,
        nFft: Int = Config.N_FFT, hop: Int = Config.HOP,
        oversub: Double = Config.OVERSUB,
        gainFloorDb: Double = Config.GAIN_FLOOR_DB,
        alpha: Double = Config.DD_ALPHA,
    ): Enhanced {
        val spec = Dsp.stft(x, nFft, hop)
        val mag = spec.magnitude()
        val nBins = mag.size
        val nFrames = if (nBins == 0) 0 else mag[0].size

        val floor = NoiseFloor.adaptive(mag, sr, hop, nFft)
        val gFloor = 10.0.pow(gainFloorDb / 20.0)

        val gain = Array(nBins) { DoubleArray(nFrames) }
        val prevPost = DoubleArray(nBins)
        var hasPrev = false

        for (t in 0 until nFrames) {
            for (b in 0 until nBins) {
                val noisePow = max(floor[b][t], EPS).let { it * it }
                val sigPow = mag[b][t] * mag[b][t]
                val gamma = max(sigPow / noisePow, EPS)
                val ml = max(gamma - oversub, 0.0)
                val xiT = if (!hasPrev) ml else alpha * prevPost[b] + (1 - alpha) * ml
                val xiTf = max(xiT, EPS)
                val gT = xiTf / (1.0 + xiTf)
                gain[b][t] = gT
                prevPost[b] = gT * gT * gamma
            }
            hasPrev = true
        }

        val smoothed = Dsp.smooth2d(gain, Config.SMOOTH_FREQ_BINS, Config.SMOOTH_TIME_FRAMES)
        val clipped = Array(nBins) { b -> DoubleArray(nFrames) { t -> smoothed[b][t].coerceIn(gFloor, 1.0) } }

        val magEnh = Array(nBins) { b -> DoubleArray(nFrames) { t -> mag[b][t] * clipped[b][t] } }
        val outReal = Array(nBins) { DoubleArray(nFrames) }
        val outImag = Array(nBins) { DoubleArray(nFrames) }
        for (b in 0 until nBins) {
            for (t in 0 until nFrames) {
                val re = spec.real[b][t]; val im = spec.imag[b][t]
                val magOrig = Math.sqrt(re * re + im * im)
                val scale = if (magOrig > 0) magEnh[b][t] / magOrig else 0.0
                outReal[b][t] = re * scale
                outImag[b][t] = im * scale
            }
        }
        val enhSpec = Spectrogram(outReal, outImag, nFft, nFrames)
        val y = Dsp.istft(enhSpec, hop, length = x.size)

        return Enhanced(signal = y, mag = mag, magEnh = magEnh, floor = floor, gain = clipped, sr = sr, nFft = nFft, hop = hop)
    }
}
