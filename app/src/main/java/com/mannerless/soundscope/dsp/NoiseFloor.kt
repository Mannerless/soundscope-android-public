package com.mannerless.soundscope.dsp

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Noise-floor estimation, ported from noisefloor.py.
 *
 * Works in power (not magnitude) to avoid the Rayleigh-distribution bias a raw
 * low percentile would have, smooths over time to cut variance, then applies a
 * bias correction calibrated against synthetic Gaussian noise of known power
 * (same idea as the Python version's `_bias` - here memoised per (winSec,
 * percentile) since sr/hop/nFft are fixed to Config's constants in this app).
 */
object NoiseFloor {
    private const val SMOOTH_TAU = 0.15
    private const val WIN_SEC = 8.0
    private const val PERCENTILE = 25.0

    private val biasCache = HashMap<Pair<Double, Double>, Double>()

    /** First-order recursive smoothing of power along time, both directions
     * (so the estimate isn't delayed relative to the signal). */
    private fun smoothPower(p: Array<DoubleArray>, sr: Int, hop: Int, tau: Double = SMOOTH_TAU): Array<DoubleArray> {
        val nFrames = if (p.isEmpty()) 0 else p[0].size
        if (nFrames == 0) return p
        val a = exp(-hop / (tau * sr))
        val out = Array(p.size) { DoubleArray(nFrames) }
        for (b in p.indices) {
            var acc = p[b][0]
            for (t in 0 until nFrames) {
                acc = a * acc + (1 - a) * p[b][t]
                out[b][t] = acc
            }
            acc = out[b][nFrames - 1]
            for (t in nFrames - 1 downTo 0) {
                acc = a * acc + (1 - a) * out[b][t]
                out[b][t] = acc
            }
        }
        return out
    }

    private fun percentile(sorted: DoubleArray, pct: Double): Double {
        // numpy.percentile default: linear interpolation between closest ranks.
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = pct / 100.0 * (sorted.size - 1)
        val lo = rank.toInt()
        val hi = min(lo + 1, sorted.size - 1)
        val frac = rank - lo
        return sorted[lo] * (1 - frac) + sorted[hi] * frac
    }

    /** Percentile of smoothed power over a sliding window, computed on
     * overlapping blocks and linearly interpolated back onto the frame grid. */
    private fun rawPercentile(p: Array<DoubleArray>, sr: Int, hop: Int, winSec: Double, pct: Double): Array<DoubleArray> {
        val ps = smoothPower(p, sr, hop)
        val nBins = ps.size
        val nFrames = if (nBins == 0) 0 else ps[0].size
        if (nFrames == 0) return ps

        val win = max(3, Math.round(winSec * sr / hop).toInt())
        if (nFrames <= win) {
            val out = Array(nBins) { DoubleArray(nFrames) }
            for (b in 0 until nBins) {
                val v = percentile(ps[b].copyOf().also { it.sort() }, pct)
                for (t in 0 until nFrames) out[b][t] = v
            }
            return out
        }

        val step = max(1, win / 2)
        val starts = ArrayList<Int>()
        var s = 0
        while (s <= nFrames - win) { starts.add(s); s += step }
        if (starts.isEmpty() || starts.last() + win < nFrames) starts.add(nFrames - win)

        val centres = DoubleArray(starts.size) { starts[it] + win / 2.0 }
        val vals = Array(nBins) { DoubleArray(starts.size) }
        for ((i, st) in starts.withIndex()) {
            for (b in 0 until nBins) {
                val block = ps[b].copyOfRange(st, st + win)
                block.sort()
                vals[b][i] = percentile(block, pct)
            }
        }
        if (starts.size == 1) {
            val out = Array(nBins) { DoubleArray(nFrames) }
            for (b in 0 until nBins) for (t in 0 until nFrames) out[b][t] = vals[b][0]
            return out
        }
        val out = Array(nBins) { DoubleArray(nFrames) }
        for (b in 0 until nBins) {
            out[b] = interp(DoubleArray(nFrames) { it.toDouble() }, centres, vals[b])
        }
        return out
    }

    /** numpy.interp: linear interpolation, clamped to the first/last value
     * outside [xp.first, xp.last]. xp assumed sorted ascending. */
    private fun interp(x: DoubleArray, xp: DoubleArray, fp: DoubleArray): DoubleArray {
        val out = DoubleArray(x.size)
        for (i in x.indices) {
            val xi = x[i]
            when {
                xi <= xp[0] -> out[i] = fp[0]
                xi >= xp[xp.size - 1] -> out[i] = fp[fp.size - 1]
                else -> {
                    var lo = 0
                    var hi = xp.size - 1
                    while (hi - lo > 1) {
                        val mid = (lo + hi) / 2
                        if (xp[mid] <= xi) lo = mid else hi = mid
                    }
                    val frac = (xi - xp[lo]) / (xp[hi] - xp[lo])
                    out[i] = fp[lo] + frac * (fp[hi] - fp[lo])
                }
            }
        }
        return out
    }

    /** Correction turning the smoothed percentile into an unbiased mean-power
     * estimate, calibrated on synthetic white Gaussian noise of known power. */
    private fun bias(sr: Int, hop: Int, nFft: Int, winSec: Double, pct: Double): Double {
        val key = winSec to pct
        biasCache[key]?.let { return it }
        val rng = Random(12345)
        val n = (sr * max(12.0, winSec + 4.0)).toInt()
        val x = DoubleArray(n) { gaussian(rng) }
        val mag = Dsp.stft(x, nFft, hop).magnitude()
        val p = Array(mag.size) { b -> DoubleArray(mag[b].size) { t -> mag[b][t] * mag[b][t] } }
        val est = rawPercentile(p, sr, hop, winSec, pct)
        // ratio = median(truth[:,None] / max(est, EPS)) over the full (bins,
        // frames) grid, where truth is each bin's mean power over all frames.
        val nBins = p.size
        val allRatios = ArrayList<Double>(nBins * (if (nBins > 0) est[0].size else 0))
        for (b in 0 until nBins) {
            var sum = 0.0
            for (t in p[b].indices) sum += p[b][t]
            val truth = sum / p[b].size
            for (t in est[b].indices) allRatios.add(truth / max(est[b][t], EPS))
        }
        allRatios.sort()
        val ratio = if (allRatios.isEmpty()) 1.0 else percentile(allRatios.toDoubleArray(), 50.0)
        biasCache[key] = ratio
        return ratio
    }

    private fun gaussian(rng: Random): Double {
        // Box-Muller; matches the statistical distribution numpy's randn draws
        // from (calibration only needs the same distribution, not bit-identical
        // values - the bias ratio converges regardless of the exact RNG stream).
        var u1: Double
        do { u1 = rng.nextDouble() } while (u1 <= 1e-12)
        val u2 = rng.nextDouble()
        return Math.sqrt(-2.0 * Math.log(u1)) * Math.cos(2.0 * Math.PI * u2)
    }

    /** Unbiased per-bin, per-frame noise power estimate, shape of `mag`. */
    fun noisePower(
        mag: Array<DoubleArray>, sr: Int = Config.ANALYSIS_SR, hop: Int = Config.HOP,
        nFft: Int = Config.N_FFT, winSec: Double = WIN_SEC, pct: Double = PERCENTILE,
    ): Array<DoubleArray> {
        val p = Array(mag.size) { b -> DoubleArray(mag[b].size) { t -> mag[b][t] * mag[b][t] } }
        val est = rawPercentile(p, sr, hop, winSec, pct)
        val b = bias(sr, hop, nFft, winSec, pct)
        return Array(est.size) { bi -> DoubleArray(est[bi].size) { t -> est[bi][t] * b } }
    }

    /** Noise floor as a magnitude, same shape as `mag`. */
    fun adaptive(
        mag: Array<DoubleArray>, sr: Int = Config.ANALYSIS_SR, hop: Int = Config.HOP,
        nFft: Int = Config.N_FFT,
    ): Array<DoubleArray> {
        val p = noisePower(mag, sr, hop, nFft)
        return Array(p.size) { b -> DoubleArray(p[b].size) { t -> Math.sqrt(max(p[b][t], 0.0)) } }
    }

    /** Scalar describing how quiet the background is, in dBFS RMS. */
    fun floorLevelDbfs(
        mag: Array<DoubleArray>, nFft: Int = Config.N_FFT, sr: Int = Config.ANALYSIS_SR, hop: Int = Config.HOP,
    ): Double {
        val p = noisePower(mag, sr, hop, nFft)
        val winGain = 0.375 // mean of hann^2
        if (p.isEmpty() || p[0].isEmpty()) return 10.0 * log10(EPS)
        val nFrames = p[0].size
        val perFrameSum = DoubleArray(nFrames)
        for (t in 0 until nFrames) {
            var s = 0.0
            for (b in p.indices) s += p[b][t]
            perFrameSum[t] = s
        }
        val sorted = perFrameSum.copyOf().also { it.sort() }
        val med = percentile(sorted, 50.0)
        val total = med * 2.0 / (nFft.toDouble() * nFft * winGain)
        return 10.0 * log10(max(total, EPS))
    }
}
