package com.mannerless.soundscope.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

private const val EPS = 1e-12

/** Mirrors soundscope's dsp.dbfs(): RMS level in dBFS, full-scale sine reads -3.01. */
fun dbfs(samples: ShortArray, count: Int): Double {
    if (count <= 0) return Double.NEGATIVE_INFINITY
    var sumSq = 0.0
    for (i in 0 until count) {
        val v = samples[i] / 32768.0
        sumSq += v * v
    }
    val rms = sqrt(sumSq / count)
    return 20.0 * log10(max(rms, EPS))
}

fun peakDbfs(samples: ShortArray, count: Int): Double {
    if (count <= 0) return Double.NEGATIVE_INFINITY
    var peak = 0.0
    for (i in 0 until count) {
        val v = kotlin.math.abs(samples[i] / 32768.0)
        if (v > peak) peak = v
    }
    return 20.0 * log10(max(peak, EPS))
}

data class CaptureSourceInfo(
    val audioSource: Int,
    val sourceName: String,
    val sampleRate: Int,
    val minBufferBytes: Int,
)

/**
 * Many devices apply AGC/noise-suppression on MediaRecorder.MIC, which fights
 * the noise-floor tracker and distance cues (both are designed around a raw,
 * unprocessed signal). UNPROCESSED bypasses that; not every device supports it,
 * so this checks the current device at runtime and falls back to
 * VOICE_RECOGNITION (still processing-light relative to MIC/CAMCORDER).
 *
 * Sample rate is likewise probed on the device rather than assumed: 16 kHz
 * matches ANALYSIS_SR when the hardware supports it; otherwise the device's
 * native output rate and common fallbacks are tried in order.
 */
object CaptureSourceSelector {
    fun choose(context: Context): CaptureSourceInfo {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val unprocessedSupported =
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

        val source = if (unprocessedSupported) {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val sourceName = if (unprocessedSupported) "UNPROCESSED" else "VOICE_RECOGNITION"

        val nativeRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
        val candidates = LinkedHashSet<Int>()
        candidates.add(16000)
        if (nativeRate != null && nativeRate > 0) candidates.add(nativeRate)
        candidates.addAll(listOf(48000, 44100, 22050, 32000, 8000))

        for (sampleRate in candidates) {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf != AudioRecord.ERROR_BAD_VALUE && minBuf != AudioRecord.ERROR && minBuf > 0) {
                return CaptureSourceInfo(source, sourceName, sampleRate, minBuf)
            }
        }
        throw AudioCaptureException(
            "No supported mono PCM 16-bit capture sample rate on this device"
        )
    }
}

class AudioCaptureException(message: String) : Exception(message)

/** Thin wrapper around AudioRecord: construct, verify init, start/stop/release. */
class AudioCapture(private val info: CaptureSourceInfo) {
    private var audioRecord: AudioRecord? = null

    val sampleRate: Int get() = info.sampleRate

    fun start(): AudioRecord {
        val bufBytes = max(info.minBufferBytes * 4, info.sampleRate * 2)
        val record = AudioRecord(
            info.audioSource,
            info.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw AudioCaptureException(
                "AudioRecord failed to initialize (source=${info.sourceName}, sr=${info.sampleRate})"
            )
        }
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            throw AudioCaptureException("AudioRecord.startRecording() did not enter RECORDING state")
        }
        audioRecord = record
        return record
    }

    fun stop() {
        audioRecord?.let {
            if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
            it.release()
        }
        audioRecord = null
    }
}
