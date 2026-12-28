package com.mannerless.soundscope.dsp

import kotlin.math.max
import kotlin.math.min

data class Result(
    val source: String,
    val duration: Double,
    val sr: Int,
    val floorDbfs: Double,
    val overallDbfs: Double,
    val noiseReductionDb: Double,
    val sensitivity: String,
    val zOn: Double,
    val events: List<Event>,
    val clips: Map<Int, Pair<Int, Int>>,
    val rawAudio: DoubleArray,
    val enhancedAudio: DoubleArray?,
)

/**
 * The analysis pipeline, ported from pipeline.py: raw audio in, described
 * events out. Wires noise-floor estimation, multi-band/scale detection,
 * spectral-gate enhancement and per-event distance cues together.
 */
object Pipeline {
    val SENSITIVITY: Map<String, Pair<Double, Double>> = mapOf(
        "low" to (8.0 to 4.0),
        "normal" to (6.0 to 3.0),
        "high" to (4.5 to 2.5),
        "max" to (3.5 to 2.0),
    )

    /** Simple linear-interpolation resampler. Only exercised by the 48kHz
     * AudioRecord fallback path - the primary capture path is native 16kHz
     * and never calls this. Not a polyphase filter like scipy's
     * resample_poly, so it is not bit-exact with the Python reference; the
     * golden tests below are all natively 16kHz and don't exercise this. */
    fun resampleTo(x: DoubleArray, srIn: Int, srOut: Int): DoubleArray {
        if (srIn == srOut || x.isEmpty()) return x
        val n = ((x.size.toLong() * srOut) / srIn).toInt()
        val out = DoubleArray(n)
        val ratio = srIn.toDouble() / srOut
        for (i in 0 until n) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, x.size - 1)
            val i1 = min(i0 + 1, x.size - 1)
            val frac = pos - i0
            out[i] = x[i0] * (1 - frac) + x[i1] * frac
        }
        return out
    }

    fun analyse(
        x: DoubleArray, sr: Int, source: String = "live",
        sensitivity: String = "normal",
        identifyEvents: Boolean = true,
        enhanceAudio: Boolean = true,
        identifier: Identifier? = null,
    ): Result {
        val (zOn, zOff) = SENSITIVITY[sensitivity]
            ?: throw IllegalArgumentException("sensitivity must be one of ${SENSITIVITY.keys.sorted()}")

        val y = resampleTo(x, sr, Config.ANALYSIS_SR)
        val asr = Config.ANALYSIS_SR
        val mag = Dsp.stft(y, Config.N_FFT, Config.HOP).magnitude()

        val floorDb = NoiseFloor.floorLevelDbfs(mag, Config.N_FFT, asr, Config.HOP)
        val det = Events.detect(mag, asr, Config.HOP, Config.N_FFT, zOn = zOn, zOff = zOff)

        val enh = if (enhanceAudio) Enhance.enhance(y, asr) else null

        val npow = NoiseFloor.noisePower(mag, asr, Config.HOP, Config.N_FFT)
        val excessFull = Array(mag.size) { b -> DoubleArray(mag[b].size) { t -> max(mag[b][t] * mag[b][t] - npow[b][t], 0.0) } }
        val nFrames = if (mag.isEmpty()) 0 else mag[0].size

        val pad = (Config.CLIP_PAD_SEC * asr).toInt()
        val clips = LinkedHashMap<Int, Pair<Int, Int>>()
        for ((i, ev) in det.withIndex()) {
            val a = max(0, (ev.start * asr).toInt() - pad)
            val b = min(y.size, (ev.end * asr).toInt() + pad)
            val seg = y.copyOfRange(a, b)
            val segEnh = enh?.signal?.copyOfRange(a, min(b, enh.signal.size))
            val f0 = max(0, (ev.start * asr / Config.HOP).toInt())
            val f1 = min(nFrames, max(f0 + 1, (ev.end * asr / Config.HOP).toInt()))
            val excess = DoubleArray(excessFull.size) { bIdx ->
                var s = 0.0
                for (t in f0 until f1) s += excessFull[bIdx][t]
                s
            }
            val metrics = Distance.analyse(seg, asr, ev.snrDb, excess = excess, envSignal = segEnh)
            ev.metrics = distanceToMap(metrics)
            if (identifyEvents && identifier != null && identifier.available()) {
                val (tags, used) = identifier.classifyBest(seg, segEnh, asr)
                ev.metrics["identified_from"] = used
                ev.metrics["tags"] = tags
            }
            clips[i] = a to b
        }

        return Result(
            source = source, duration = y.size / asr.toDouble(), sr = asr,
            floorDbfs = round2(floorDb), overallDbfs = round2(Dsp.dbfs(y)),
            noiseReductionDb = round2(enh?.noiseReductionDb ?: 0.0),
            sensitivity = sensitivity, zOn = zOn, events = det, clips = clips,
            rawAudio = y, enhancedAudio = enh?.signal,
        )
    }

    private fun distanceToMap(m: DistanceMetrics): MutableMap<String, Any?> = mutableMapOf(
        "rms_dbfs" to m.rmsDbfs, "peak_dbfs" to m.peakDbfs, "crest_db" to m.crestDb,
        "snr_db" to m.snrDb, "hf_lf_ratio_db" to m.hfLfRatioDb, "centroid_hz" to m.centroidHz,
        "rolloff85_hz" to m.rolloff85Hz, "flatness" to m.flatness, "spread_octaves" to m.spreadOctaves,
        "broadband" to m.broadband, "attack_ms" to m.attackMs, "decay_t60_ms" to m.decayT60Ms,
        "drr_proxy_db" to m.drrProxyDb, "distance_score" to m.distanceScore, "distance_verdict" to m.distanceVerdict,
        "subscores" to m.subscores, "weights" to m.weights,
    )

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
}

/** Tag = (label, score). Implemented by the YAMNet/TFLite identifier (task 6). */
interface Identifier {
    fun available(): Boolean
    fun classifyBest(seg: DoubleArray, segEnh: DoubleArray?, sr: Int): Pair<List<Map<String, Any>>, String>
}
