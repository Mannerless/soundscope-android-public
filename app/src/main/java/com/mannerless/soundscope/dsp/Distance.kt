package com.mannerless.soundscope.dsp

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class DistanceMetrics(
    val rmsDbfs: Double,
    val peakDbfs: Double,
    val crestDb: Double,
    val snrDb: Double,
    val hfLfRatioDb: Double,
    val centroidHz: Double,
    val rolloff85Hz: Double,
    val flatness: Double,
    val spreadOctaves: Double,
    val broadband: Double,
    val attackMs: Double,
    val decayT60Ms: Double,
    val drrProxyDb: Double,
    val distanceScore: Double,
    val distanceVerdict: String,
    val subscores: Map<String, Double>,
    val weights: Map<String, Double>,
)

/**
 * Distance and level cues for a detected event, ported from distance.py.
 * See that file's module docstring for the acoustic rationale behind each cue
 * (level, hf/lf treble loss, direct-to-reverberant ratio, decay tail, attack
 * smearing) - this is a direct numerical port, not a redesign.
 */
object Distance {

    private fun bandEnergy(s2: DoubleArray, f: DoubleArray, lo: Double, hi: Double): Double {
        var sum = 0.0
        for (i in f.indices) if (f[i] >= lo && f[i] < hi) sum += s2[i]
        return sum
    }

    private fun envelope(x: DoubleArray, sr: Int, hop: Int = 64): Pair<DoubleArray, DoubleArray> {
        val n = max(1, x.size / hop)
        val e = DoubleArray(n)
        val t = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            val start = i * hop
            val end = min(start + hop, x.size)
            for (j in start until end) sum += x[j] * x[j]
            val count = max(end - start, 1)
            e[i] = sqrt(sum / count + EPS)
            t[i] = i * hop / sr.toDouble()
        }
        return e to t
    }

    private fun lin(v: Double, lo: Double, hi: Double): Double {
        if (hi == lo) return 0.0
        return ((v - lo) / (hi - lo)).coerceIn(0.0, 1.0)
    }

    /** Least-squares slope of y against x (numpy.polyfit(x, y, 1)[0]). */
    private fun linregressSlope(x: DoubleArray, y: DoubleArray): Double {
        val n = x.size
        if (n < 2) return 0.0
        var sx = 0.0; var sy = 0.0
        for (i in 0 until n) { sx += x[i]; sy += y[i] }
        val mx = sx / n; val my = sy / n
        var num = 0.0; var den = 0.0
        for (i in 0 until n) {
            val dx = x[i] - mx
            num += dx * (y[i] - my)
            den += dx * dx
        }
        return if (den == 0.0) 0.0 else num / den
    }

    fun analyse(
        segIn: DoubleArray,
        sr: Int,
        snrDb: Double,
        nFft: Int = Config.N_FFT,
        excess: DoubleArray? = null,
        envSignal: DoubleArray? = null,
    ): DistanceMetrics {
        val seg = if (segIn.size < 64) segIn.copyOf(64) else segIn
        val f = Dsp.freqs(nFft, sr)

        val s2: DoubleArray = if (excess != null && excess.any { it > 0 }) {
            excess
        } else {
            val spec = Dsp.stft(seg, nFft, Config.HOP)
            val mag = spec.magnitude()
            DoubleArray(mag.size) { b -> var s = 0.0; for (t in mag[b].indices) s += mag[b][t] * mag[b][t]; s }
        }
        val total = s2.sum() + EPS

        val lf = bandEnergy(s2, f, 200.0, 1000.0)
        val hf = bandEnergy(s2, f, 2000.0, 6000.0)
        val hfLfDb = 10.0 * log10((hf + EPS) / (lf + EPS))

        var weightedFreq = 0.0
        for (i in f.indices) weightedFreq += f[i] * s2[i]
        val centroid = weightedFreq / total

        var cumsum = 0.0
        val csum = DoubleArray(s2.size)
        for (i in s2.indices) { cumsum += s2[i]; csum[i] = cumsum }
        val rollTarget = 0.85 * csum[csum.size - 1]
        var rollIdx = csum.size - 1
        if (csum[csum.size - 1] > 0) {
            rollIdx = 0
            while (rollIdx < csum.size && csum[rollIdx] < rollTarget) rollIdx++
            if (rollIdx >= csum.size) rollIdx = csum.size - 1
        }
        val roll = if (csum[csum.size - 1] > 0) f[rollIdx] else 0.0

        var logSum = 0.0
        for (v in s2) logSum += ln(v + EPS)
        val gmean = exp(logSum / s2.size)
        var meanS2 = 0.0; for (v in s2) meanS2 += v; meanS2 /= s2.size
        val flatness = gmean / (meanS2 + EPS)

        var octaves = 0.0
        if (total > EPS && centroid > 0) {
            var varSum = 0.0
            for (i in f.indices) { val d = f[i] - centroid; varSum += d * d * s2[i] }
            val variance = varSum / total
            val spreadHz = sqrt(max(variance, 0.0))
            octaves = log2(1.0 + spreadHz / max(centroid, 1.0))
        }
        val broadband = (octaves / 0.8).coerceIn(0.0, 1.0)

        val (env, et) = envelope(envSignal ?: seg, sr)
        var pk = 0; var pkv = env[0]
        for (i in env.indices) if (env[i] > pkv) { pkv = env[i]; pk = i }

        var aHi = pk
        for (i in pk downTo 0) { if (env[i] <= 0.9 * pkv) { aHi = i; break } }
        var aLo = 0
        for (i in aHi downTo 0) { if (env[i] <= 0.1 * pkv) { aLo = i; break } }
        val attackMs = max(0.0, (et[aHi] - et[aLo]) * 1000.0)

        var decayMs = 0.0
        if (pk < env.size - 3) {
            val tailLen = env.size - pk
            val tailDb = DoubleArray(tailLen) { i -> 20.0 * log10(max(env[pk + i], EPS) / max(pkv, EPS)) }
            val tt = DoubleArray(tailLen) { i -> et[pk + i] - et[pk] }
            val useIdx = (0 until tailLen).filter { tailDb[it] > -40.0 }
            if (useIdx.size >= 3) {
                val xs = DoubleArray(useIdx.size) { tt[useIdx[it]] }
                val ys = DoubleArray(useIdx.size) { tailDb[useIdx[it]] }
                val slope = linregressSlope(xs, ys)
                if (slope < -1e-6) decayMs = min(-60.0 / slope, 10.0) * 1000.0
            }
        }

        val dEnd = pk + max(1, (0.030 * sr / 64).toInt())
        var direct = 0.0
        for (i in pk until min(dEnd, env.size)) direct += env[i] * env[i]
        var revb = 0.0
        for (i in min(dEnd, env.size) until env.size) revb += env[i] * env[i]
        val drrDb = 10.0 * log10((direct + EPS) / (revb + EPS))

        val rms = Dsp.dbfs(seg)
        val pkdb = Dsp.peakDbfs(seg)
        val crest = pkdb - rms

        val sLevel = lin(-rms, 25.0, 65.0)
        val sTone = lin(-hfLfDb, 0.0, 30.0)
        val sDrr = lin(-drrDb, -5.0, 20.0)
        val sDecay = lin(decayMs, 150.0, 1500.0)
        val sAttack = lin(attackMs, 5.0, 120.0)

        val rawWeights = linkedMapOf(
            "tone" to 0.34 * broadband, "drr" to 0.24, "level" to 0.18,
            "decay" to 0.14, "attack" to 0.10,
        )
        val wsum = rawWeights.values.sum()
        val weights = rawWeights.mapValues { it.value / wsum }

        val score = weights["tone"]!! * sTone + weights["drr"]!! * sDrr +
            weights["level"]!! * sLevel + weights["decay"]!! * sDecay +
            weights["attack"]!! * sAttack

        val verdict = when {
            score < 0.33 -> "near"
            score < 0.60 -> "mid"
            else -> "distant"
        }

        return DistanceMetrics(
            rmsDbfs = round2(rms), peakDbfs = round2(pkdb), crestDb = round2(crest),
            snrDb = round2(snrDb), hfLfRatioDb = round2(hfLfDb), centroidHz = round1(centroid),
            rolloff85Hz = round1(roll), flatness = round4(flatness), spreadOctaves = round3(octaves),
            broadband = round3(broadband), attackMs = round1(attackMs), decayT60Ms = round1(decayMs),
            drrProxyDb = round2(drrDb), distanceScore = round3(score), distanceVerdict = verdict,
            subscores = mapOf(
                "tone" to round3(sTone), "drr" to round3(sDrr), "level" to round3(sLevel),
                "decay" to round3(sDecay), "attack" to round3(sAttack),
            ),
            weights = weights.mapValues { round3(it.value) },
        )
    }

    private fun round1(v: Double) = Math.round(v * 10.0) / 10.0
    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
    private fun round3(v: Double) = Math.round(v * 1000.0) / 1000.0
    private fun round4(v: Double) = Math.round(v * 10000.0) / 10000.0
}
