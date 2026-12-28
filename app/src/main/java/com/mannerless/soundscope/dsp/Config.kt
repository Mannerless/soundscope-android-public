package com.mannerless.soundscope.dsp

/** Ported from soundscope's config.py. Values must match exactly - they are
 * baked into the calibration constants in NoiseFloor/Events. */
object Config {
    const val CAPTURE_SR = 48000
    const val ANALYSIS_SR = 16000

    const val N_FFT = 1024
    const val HOP = 256

    const val FLOOR_PERCENTILE = 20.0
    const val FLOOR_ADAPT_SEC = 3.0

    const val OVERSUB = 1.6
    const val GAIN_FLOOR_DB = -22.0
    const val SMOOTH_FREQ_BINS = 3
    const val SMOOTH_TIME_FRAMES = 5
    const val DD_ALPHA = 0.96

    val DETECT_BANDS_HZ: List<Pair<Double, Double>> = listOf(
        20.0 to 7800.0,
        20.0 to 1000.0, 500.0 to 3000.0, 2000.0 to 7800.0,
        20.0 to 250.0, 150.0 to 600.0, 400.0 to 1200.0,
        900.0 to 2500.0, 2000.0 to 4500.0, 4000.0 to 7800.0,
    )
    const val ONSET_SNR_DB = 6.0
    const val OFFSET_SNR_DB = 3.0
    const val MIN_EVENT_SEC = 0.12
    const val MERGE_GAP_SEC = 0.35
    const val MAX_EVENTS = 60
    const val BASELINE_WIN_SEC = 4.0

    const val RING_MAX_BYTES = 512L * 1024 * 1024
    const val CLIP_PAD_SEC = 0.25

    const val WATCH_RETENTION_DAYS = 14.0

    const val TOP_K = 5
    const val MIN_CLIP_SEC = 0.96
}
