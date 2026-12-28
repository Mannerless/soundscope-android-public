package com.mannerless.soundscope.dsp

import org.jtransforms.fft.DoubleFFT_1D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

const val EPS = 1e-12

/** Complex spectrogram, [bin][frame] - mirrors numpy's (n_bins, n_frames) STFT layout. */
class Spectrogram(
    val real: Array<DoubleArray>,
    val imag: Array<DoubleArray>,
    val nFft: Int,
    val nFrames: Int,
) {
    val nBins get() = nFft / 2 + 1

    fun magnitude(): Array<DoubleArray> = Array(nBins) { b ->
        DoubleArray(nFrames) { t ->
            val re = real[b][t]; val im = imag[b][t]
            sqrt(re * re + im * im)
        }
    }
}

/**
 * Core DSP ported from soundscope's dsp.py: STFT/ISTFT with exact reconstruction,
 * band helpers, level metrics. FFT primitive is JTransforms (DoubleFFT_1D); its
 * `realForward`/`realInverse` pack the spectrum as
 *   a[0]=Re[0], a[1]=Re[n/2], a[2k]=Re[k], a[2k+1]=Im[k] for k=1..n/2-1
 * (n even) - unpacked/packed explicitly below into a plain (real,imag) pair per
 * bin, matching numpy.fft.rfft's bin layout (bins 0..n/2).
 */
object Dsp {

    fun dbfs(x: DoubleArray): Double {
        if (x.isEmpty()) return Double.NEGATIVE_INFINITY
        var sumSq = 0.0
        for (v in x) sumSq += v * v
        val rms = sqrt(sumSq / x.size)
        return 20.0 * log10(max(rms, EPS))
    }

    fun peakDbfs(x: DoubleArray): Double {
        if (x.isEmpty()) return Double.NEGATIVE_INFINITY
        var peak = 0.0
        for (v in x) { val a = abs(v); if (a > peak) peak = a }
        return 20.0 * log10(max(peak, EPS))
    }

    fun db(x: Double, ref: Double = 1.0): Double = 20.0 * log10(max(x, EPS) / ref)

    /** Periodic Hann window - scipy get_window("hann", n, fftbins=True). */
    fun hannWindow(n: Int): DoubleArray = DoubleArray(n) { i -> 0.5 - 0.5 * cos(2.0 * PI * i / n) }

    fun freqs(nFft: Int, sr: Int): DoubleArray {
        val nBins = nFft / 2 + 1
        return DoubleArray(nBins) { k -> k * sr.toDouble() / nFft }
    }

    fun bandMask(f: DoubleArray, lo: Double, hi: Double): BooleanArray =
        BooleanArray(f.size) { f[it] >= lo && f[it] < hi }

    /** numpy.pad(x, pad, mode="reflect"): odd-symmetric, edge sample not repeated. */
    private fun reflectPad(x: DoubleArray, pad: Int): DoubleArray {
        val n = x.size
        val out = DoubleArray(n + 2 * pad)
        for (i in 0 until pad) {
            out[pad - 1 - i] = x[min(i + 1, n - 1)]
            out[pad + n + i] = x[max(n - 2 - i, 0)]
        }
        System.arraycopy(x, 0, out, pad, n)
        return out
    }

    fun stft(x: DoubleArray, nFft: Int = Config.N_FFT, hop: Int = Config.HOP): Spectrogram {
        val nBins = nFft / 2 + 1
        if (x.isEmpty()) {
            return Spectrogram(Array(nBins) { DoubleArray(0) }, Array(nBins) { DoubleArray(0) }, nFft, 0)
        }
        val win = hannWindow(nFft)
        val pad = nFft / 2
        var xp = if (x.size > pad) reflectPad(x, pad) else {
            val out = DoubleArray(x.size + 2 * pad)
            System.arraycopy(x, 0, out, pad, x.size)
            out
        }
        var nFrames = 1 + (xp.size - nFft) / hop
        if (nFrames < 1) {
            val out = DoubleArray(nFft)
            System.arraycopy(xp, 0, out, 0, xp.size)
            xp = out
            nFrames = 1
        }
        val real = Array(nBins) { DoubleArray(nFrames) }
        val imag = Array(nBins) { DoubleArray(nFrames) }
        val fft = DoubleFFT_1D(nFft.toLong())
        val frame = DoubleArray(nFft)
        for (t in 0 until nFrames) {
            val start = t * hop
            for (i in 0 until nFft) frame[i] = xp[start + i] * win[i]
            fft.realForward(frame)
            real[0][t] = frame[0]; imag[0][t] = 0.0
            real[nBins - 1][t] = frame[1]; imag[nBins - 1][t] = 0.0
            for (k in 1 until nBins - 1) {
                real[k][t] = frame[2 * k]
                imag[k][t] = frame[2 * k + 1]
            }
        }
        return Spectrogram(real, imag, nFft, nFrames)
    }

    fun istft(spec: Spectrogram, hop: Int = Config.HOP, length: Int? = null): DoubleArray {
        val nFft = spec.nFft
        val nFrames = spec.nFrames
        if (nFrames == 0) return DoubleArray(length ?: 0)
        val win = hannWindow(nFft)
        val outLen = nFft + hop * (nFrames - 1)
        val out = DoubleArray(outLen)
        val wsum = DoubleArray(outLen)
        val fft = DoubleFFT_1D(nFft.toLong())
        val packed = DoubleArray(nFft)
        val nBins = spec.nBins
        for (t in 0 until nFrames) {
            packed[0] = spec.real[0][t]
            packed[1] = spec.real[nBins - 1][t]
            for (k in 1 until nBins - 1) {
                packed[2 * k] = spec.real[k][t]
                packed[2 * k + 1] = spec.imag[k][t]
            }
            fft.realInverse(packed, true)
            val s = t * hop
            for (i in 0 until nFft) {
                out[s + i] += packed[i] * win[i]
                wsum[s + i] += win[i] * win[i]
            }
        }
        for (i in 0 until outLen) out[i] /= max(wsum[i], 1e-8)
        val pad = nFft / 2
        val trimmed = if (outLen > pad) out.copyOfRange(pad, outLen) else DoubleArray(0)
        if (length == null) return trimmed
        if (trimmed.size >= length) return trimmed.copyOfRange(0, length)
        return trimmed.copyOf(length) // zero-pads the tail, matching np.pad
    }

    /** numpy.convolve(a, ones(k)/k, mode="same") - centered box average, zero
     * contribution (not renormalisation) for out-of-range taps. */
    fun convolveSame(a: DoubleArray, k: Int): DoubleArray {
        if (k <= 1) return a.copyOf()
        val n = a.size
        val off = (k - 1) / 2
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            for (j in 0 until k) {
                val idx = i + off - (k - 1) + j
                if (idx in 0 until n) sum += a[idx]
            }
            out[i] = sum / k
        }
        return out
    }

    /** Separable box smoothing over a [bins][frames]-shaped array. */
    fun smooth2d(m: Array<DoubleArray>, fBins: Int, tFrames: Int): Array<DoubleArray> {
        var out = Array(m.size) { m[it].copyOf() }
        if (fBins > 1 && out.isNotEmpty()) {
            val frames = out[0].size
            for (t in 0 until frames) {
                val col = DoubleArray(out.size) { b -> out[b][t] }
                val smoothed = convolveSame(col, fBins)
                for (b in out.indices) out[b][t] = smoothed[b]
            }
        }
        if (tFrames > 1) {
            for (b in out.indices) out[b] = convolveSame(out[b], tFrames)
        }
        return out
    }
}
