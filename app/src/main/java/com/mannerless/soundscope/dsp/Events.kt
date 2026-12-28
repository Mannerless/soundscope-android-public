package com.mannerless.soundscope.dsp

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.random.Random

data class Event(
    var start: Double,
    var end: Double,
    var z: Double,
    var band: Pair<Double, Double>,
    var scale: Double,
    var snrDb: Double,
    var peakTime: Double = 0.0,
    var metrics: MutableMap<String, Any?> = mutableMapOf(),
) {
    val duration: Double get() = end - start
}

/** A minimal scipy.signal.find_peaks port: local maxima with a height floor,
 * topographic-prominence floor, and greedy min-distance suppression
 * (tallest peaks first). Plateau handling is the strict-inequality case only
 * (adequate here - inputs are smoothed floats, exact ties are not expected). */
private object FindPeaks {
    fun find(x: DoubleArray, height: Double, prominence: Double, distance: Int): IntArray {
        if (x.size < 3) return IntArray(0)
        val peaks = ArrayList<Int>()
        for (i in 1 until x.size - 1) {
            if (x[i] > x[i - 1] && x[i] > x[i + 1]) peaks.add(i)
        }
        val withHeight = peaks.filter { x[it] >= height }
        val withProminence = withHeight.filter { computeProminence(x, it) >= prominence }
        return suppressByDistance(x, withProminence.toIntArray(), max(1, distance))
    }

    private fun computeProminence(x: DoubleArray, peak: Int): Double {
        var leftMin = x[peak]
        var i = peak
        while (i > 0) {
            i--
            if (x[i] > x[peak]) break
            if (x[i] < leftMin) leftMin = x[i]
        }
        var rightMin = x[peak]
        var j = peak
        while (j < x.size - 1) {
            j++
            if (x[j] > x[peak]) break
            if (x[j] < rightMin) rightMin = x[j]
        }
        return x[peak] - max(leftMin, rightMin)
    }

    private fun suppressByDistance(x: DoubleArray, peaks: IntArray, distance: Int): IntArray {
        if (peaks.isEmpty()) return peaks
        val order = peaks.indices.sortedByDescending { x[peaks[it]] }
        val keep = BooleanArray(peaks.size) { true }
        for (oi in order) {
            if (!keep[oi]) continue
            var k = oi - 1
            while (k >= 0 && peaks[oi] - peaks[k] < distance) { keep[k] = false; k-- }
            k = oi + 1
            while (k < peaks.size && peaks[k] - peaks[oi] < distance) { keep[k] = false; k++ }
        }
        return peaks.filterIndexed { idx, _ -> keep[idx] }.sorted().toIntArray()
    }
}

/**
 * Event detection ported from events.py: with an unbiased noise-power
 * estimate, gamma = |X|^2 / noise_power has mean 1 under noise alone;
 * averaging over Nb bins and Nt frames gives z = (mean(gamma)-1)*sqrt(N_eff),
 * approximately standard-normal under the noise-only hypothesis. See that
 * file's docstring for the full rationale.
 */
object Events {
    val SCALES_SEC = doubleArrayOf(0.06, 0.15, 0.40, 1.00, 2.50, 6.00)
    const val FINE_SCALE_MAX = 0.40

    private var calibGamma: Array<DoubleArray>? = null
    private val zScaleCache = HashMap<Pair<Int, Int>, Double>()

    private fun movmean(v: DoubleArray, w: Int): DoubleArray = Dsp.convolveSame(v, max(1, w))

    private fun gaussian(rng: Random): Double {
        var u1: Double
        do { u1 = rng.nextDouble() } while (u1 <= 1e-12)
        val u2 = rng.nextDouble()
        return Math.sqrt(-2.0 * Math.log(u1)) * Math.cos(2.0 * Math.PI * u2)
    }

    private fun calibGamma(sr: Int, hop: Int, nFft: Int): Array<DoubleArray> {
        calibGamma?.let { return it }
        val rng = Random(4242)
        val n = sr * 25
        val x = DoubleArray(n) { gaussian(rng) }
        val mag = Dsp.stft(x, nFft, hop).magnitude()
        val npow = NoiseFloor.noisePower(mag, sr, hop, nFft)
        val g = Array(mag.size) { b -> DoubleArray(mag[b].size) { t -> mag[b][t] * mag[b][t] / max(npow[b][t], EPS) } }
        calibGamma = g
        return g
    }

    private fun zScale(nb: Int, w: Int, sr: Int, hop: Int, nFft: Int): Double {
        val key = nb to w
        zScaleCache[key]?.let { return it }
        val gamma = calibGamma(sr, hop, nFft)
        val lo = max(0, (gamma.size - nb) / 2)
        val nFrames = if (gamma.isEmpty()) 0 else gamma[0].size
        val g = DoubleArray(nFrames)
        for (t in 0 until nFrames) {
            var s = 0.0
            for (b in lo until min(lo + nb, gamma.size)) s += gamma[b][t]
            g[t] = s / nb
        }
        val gs = movmean(g, w)
        val trim = max(w, 8)
        val sd = if (gs.size > 2 * trim) stddev(gs, trim, gs.size - trim) else stddev(gs, 0, gs.size)
        val v = 1.0 / max(sd, 1e-9)
        zScaleCache[key] = v
        return v
    }

    private fun stddev(a: DoubleArray, from: Int, to: Int): Double {
        val n = to - from
        if (n <= 0) return 0.0
        var mean = 0.0
        for (i in from until to) mean += a[i]
        mean /= n
        var sq = 0.0
        for (i in from until to) { val d = a[i] - mean; sq += d * d }
        return Math.sqrt(sq / n)
    }

    data class DetectionField(
        val zMax: DoubleArray, val bIdx: IntArray, val sIdx: IntArray, val gamma: Array<DoubleArray>,
    )

    fun detectionField(
        mag: Array<DoubleArray>, sr: Int, hop: Int, nFft: Int,
        bands: List<Pair<Double, Double>> = Config.DETECT_BANDS_HZ,
        scales: DoubleArray = SCALES_SEC,
        onlyScalesUpto: Double? = null,
    ): DetectionField {
        val f = Dsp.freqs(nFft, sr)
        val npow = NoiseFloor.noisePower(mag, sr, hop, nFft)
        val gamma = Array(mag.size) { b -> DoubleArray(mag[b].size) { t -> mag[b][t] * mag[b][t] / max(npow[b][t], EPS) } }
        val nFrames = if (mag.isEmpty()) 0 else mag[0].size
        val zMax = DoubleArray(nFrames) { Double.NEGATIVE_INFINITY }
        val bIdx = IntArray(nFrames)
        val sIdx = IntArray(nFrames)

        for ((bi, band) in bands.withIndex()) {
            val (lo, hi) = band
            val bm = BooleanArray(f.size) { f[it] >= lo && f[it] < hi }
            val nb = bm.count { it }
            if (nb == 0) continue
            val g = DoubleArray(nFrames)
            for (t in 0 until nFrames) {
                var s = 0.0
                for (b in gamma.indices) if (bm[b]) s += gamma[b][t]
                g[t] = s / nb
            }
            for ((si, sc) in scales.withIndex()) {
                if (onlyScalesUpto != null && sc > onlyScalesUpto) continue
                val w = max(1, round(sc * sr / hop).toInt())
                if (w > nFrames) continue
                val zs = zScale(nb, w, sr, hop, nFft)
                val gmm = movmean(g, w)
                for (t in 0 until nFrames) {
                    val z = (gmm[t] - 1.0) * zs
                    if (z > zMax[t]) { zMax[t] = z; bIdx[t] = bi; sIdx[t] = si }
                }
            }
        }
        for (t in 0 until nFrames) if (!zMax[t].isFinite()) zMax[t] = 0.0
        return DetectionField(zMax, bIdx, sIdx, gamma)
    }

    private fun refine(
        gamma: Array<DoubleArray>, bm: BooleanArray, segS: Int, segE: Int, peak: Int,
        scale: Double, sr: Int, hop: Int, frac: Double = 0.3,
        boundLo: Int?, boundHi: Int?,
    ): Pair<Int, Int> {
        val n = if (gamma.isEmpty()) 0 else gamma[0].size
        val pad = round(max(1.5 * scale, 0.5) * sr / hop).toInt()
        val a = max(0, segS - pad)
        val b = min(n - 1, segE + pad)
        val loB = boundLo?.let { max(0, it) } ?: 0
        val hiB = boundHi?.let { min(n - 1, it) } ?: (n - 1)

        fun fallback(): Pair<Int, Int> {
            val half = max(1, round(0.5 * max(scale, 0.06) * sr / hop).toInt())
            return max(loB, peak - half) to min(hiB, peak + half)
        }

        if (b <= a) return fallback()
        val len = b - a + 1
        val gRaw = DoubleArray(len)
        for (t in 0 until len) {
            var s = 0.0; var cnt = 0
            for (bi in gamma.indices) if (bm[bi]) { s += gamma[bi][a + t]; cnt++ }
            gRaw[t] = if (cnt > 0) s / cnt else 0.0
        }
        val g = movmean(gRaw, max(1, round(0.05 * sr / hop).toInt()))

        val lead = max(0, segS - a)
        val trail = max(0, b - segE)
        val edges = ArrayList<Double>()
        if (lead >= 3) for (i in 0 until lead) edges.add(g[i])
        if (trail >= 3) for (i in g.size - trail until g.size) edges.add(g[i])
        val base = if (edges.isNotEmpty()) {
            val sorted = edges.toDoubleArray().also { it.sort() }
            percentileSorted(sorted, 50.0)
        } else {
            val sorted = g.copyOf().also { it.sort() }
            percentileSorted(sorted, 20.0)
        }

        val pk = (peak - a).coerceIn(0, g.size - 1)
        val excess = g[pk] - base
        if (excess <= 0) return fallback()
        val thr = base + frac * excess
        val iMin = boundLo?.let { max(0, it - a) } ?: 0
        val jMax = boundHi?.let { min(g.size - 1, it - a) } ?: (g.size - 1)
        var i = pk
        while (i > iMin && g[i] > thr) i--
        var j = pk
        while (j < jMax && g[j] > thr) j++
        return max(loB, a + i) to min(hiB, a + j)
    }

    private fun percentileSorted(sorted: DoubleArray, pct: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = pct / 100.0 * (sorted.size - 1)
        val lo = rank.toInt()
        val hi = min(lo + 1, sorted.size - 1)
        val frac = rank - lo
        return sorted[lo] * (1 - frac) + sorted[hi] * frac
    }

    fun detect(
        mag: Array<DoubleArray>, sr: Int, hop: Int, nFft: Int,
        zOn: Double = 6.0, zOff: Double = 3.0,
        minDur: Double = Config.MIN_EVENT_SEC,
        mergeGap: Double = Config.MERGE_GAP_SEC,
        maxEvents: Int = Config.MAX_EVENTS,
        bands: List<Pair<Double, Double>> = Config.DETECT_BANDS_HZ,
        scales: DoubleArray = SCALES_SEC,
    ): List<Event> {
        val (z, bIdx, sIdx, gamma) = detectionField(mag, sr, hop, nFft, bands, scales)
        val fine = detectionField(mag, sr, hop, nFft, bands, scales, onlyScalesUpto = FINE_SCALE_MAX)
        val zFine = fine.zMax; val bfIdx = fine.bIdx; val sfIdx = fine.sIdx
        val n = z.size
        if (n == 0) return emptyList()
        val spf = hop / sr.toDouble()

        val segs = ArrayList<Pair<Int, Int>>()
        var on = false; var start = 0
        for (i in 0 until n) {
            if (!on && z[i] >= zOn) { on = true; start = i }
            else if (on && z[i] < zOff) { segs.add(start to i); on = false }
        }
        if (on) segs.add(start to (n - 1))

        val merged = ArrayList<Pair<Int, Int>>()
        for ((s, e) in segs) {
            if (merged.isNotEmpty() && (s - merged.last().second) * spf <= mergeGap) {
                merged[merged.size - 1] = merged.last().first to e
            } else merged.add(s to e)
        }

        val f = Dsp.freqs(nFft, sr)
        val out = ArrayList<Event>()
        val minFrames = max(1, round(minDur / spf).toInt())

        for ((s, e) in merged) {
            if ((e - s + 1) * spf < minDur) continue
            val segZ = zFine.copyOfRange(s, e + 1)
            var pkRel: IntArray = if (segZ.size >= 3) {
                FindPeaks.find(segZ, height = max(zOff, 0.5 * zOn), prominence = 2.5, distance = max(1, minFrames))
            } else IntArray(0)
            if (pkRel.isEmpty()) {
                var best = s; var bestZ = z[s]
                for (i in s..e) if (z[i] > bestZ) { bestZ = z[i]; best = i }
                pkRel = intArrayOf(best - s)
            }
            pkRel = pkRel.sortedArray()

            val fences = ArrayList<Int>()
            fences.add(0)
            for (idx in 0 until pkRel.size - 1) {
                val u = pkRel[idx]; val v = pkRel[idx + 1]
                var minAt = u; var minV = segZ[u]
                for (k in u..v) if (segZ[k] < minV) { minV = segZ[k]; minAt = k }
                fences.add(minAt)
            }
            fences.add(segZ.size - 1)

            data class Span(val rs: Int, val re: Int, val pk: Int, val lo: Double, val hi: Double, val sc: Double, val z: Double)
            val spans = ArrayList<Span>()
            val multi = pkRel.size > 1
            for ((qi, k) in pkRel.withIndex()) {
                val pk = s + k
                val srcB = if (multi) bfIdx[pk] else bIdx[pk]
                val srcS = if (multi) sfIdx[pk] else sIdx[pk]
                val (lo, hi) = bands[srcB]
                val sc = scales[srcS]
                val bm = BooleanArray(f.size) { f[it] >= lo && f[it] < hi }
                var (rs, re) = refine(gamma, bm, s, e, pk, sc, sr, hop, boundLo = s + fences[qi], boundHi = s + fences[qi + 1])
                if (re - rs + 1 < minFrames) {
                    val c = (rs + re) / 2
                    val half = minFrames / 2
                    rs = max(0, c - half)
                    re = min(n - 1, rs + minFrames - 1)
                }
                spans.add(Span(rs, re, pk, lo, hi, sc, z[pk]))
            }

            val sortedSpans = spans.sortedBy { it.rs }
            for (sp in sortedSpans) {
                if (out.isNotEmpty() && sp.rs <= (out.last().end / spf).toInt()) {
                    val prev = out.last()
                    if (sp.z > prev.z) out.removeAt(out.size - 1) else continue
                }
                val bm = BooleanArray(f.size) { f[it] >= sp.lo && f[it] < sp.hi }
                var gSum = 0.0; var gCnt = 0
                for (b in gamma.indices) if (bm[b]) for (t in sp.rs..sp.re) { gSum += gamma[b][t]; gCnt++ }
                val gSeg = if (gCnt > 0) gSum / gCnt else EPS
                out.add(
                    Event(
                        start = sp.rs * spf, end = (sp.re + 1) * spf, z = sp.z,
                        band = sp.lo to sp.hi, scale = sp.sc,
                        snrDb = 10.0 * log10(max(gSeg, EPS)), peakTime = sp.pk * spf,
                    ),
                )
            }
        }

        out.sortBy { it.start }
        val stitched = ArrayList<Event>()
        for (ev in out) {
            if (stitched.isNotEmpty() && ev.start - stitched.last().end <= mergeGap) {
                val prev = stitched.last()
                prev.end = max(prev.end, ev.end)
                if (ev.z > prev.z) { prev.z = ev.z; prev.band = ev.band; prev.scale = ev.scale; prev.peakTime = ev.peakTime }
                prev.snrDb = max(prev.snrDb, ev.snrDb)
            } else stitched.add(ev)
        }
        stitched.sortByDescending { it.z }
        return stitched.take(maxEvents)
    }
}
