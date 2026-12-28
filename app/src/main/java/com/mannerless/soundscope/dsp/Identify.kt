package com.mannerless.soundscope.dsp

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max

/**
 * YAMNet (AudioSet, 521 classes) via TF Lite - the native-Android counterpart
 * to soundscope's identify.py (which uses the same model family via ONNX
 * Runtime, unavailable on Android). Same contract: classify() takes a mono
 * 16kHz waveform in [-1,1], pads short clips to one 0.96s patch, aggregates
 * per-class scores across patches by mean (ranking) and max (kept alongside),
 * and classifyBest() picks whichever of (raw, enhanced) scores higher rather
 * than assuming enhancement always helps.
 *
 * The TFLite model's input/output tensor shapes are read from the loaded
 * interpreter rather than hard-coded, since the ONNX export used for
 * cross-checking (identify.py, verified: 1kHz tone -> 92.85% "Beep, bleep")
 * showed input ["waveform"] as a single dynamic dimension - this defends
 * against the TFLite export using a different rank (e.g. a batch dimension)
 * without silently mis-shaping tensors.
 */
class Identify(context: Context) : Identifier {
    companion object {
        /** YAMNet's canonical patch length: 0.975s @ 16kHz. See the class doc. */
        private const val MIN_PATCH_SAMPLES = 15600
    }

    private var interpreter: Interpreter? = null
    private var labelList: List<String> = emptyList()
    private val ignoreLabels = setOf("Silence")
    private var inputRank: Int = 1

    init {
        try {
            val model = loadModelFile(context)
            // XNNPack fails to reshape when the same interpreter is resized to a
            // different input length between calls ("failed to reshape runtime
            // Node ... TfLiteXNNPackDelegate failed to prepare") - hit this for
            // real on-device (second event, different clip length than the
            // first). Every classify() call here uses a distinct clip length
            // (event duration + padding varies per event), so XNNPack's static
            // planning assumption doesn't hold; disable it and use TFLite's
            // default CPU kernels, which reshape per-call without issue.
            val options = Interpreter.Options().setUseXNNPACK(false)
            val interp = Interpreter(model, options)
            labelList = context.assets.open("yamnet_labels.txt").bufferedReader().readLines()
                .map { it.trim() }.filter { it.isNotEmpty() }
            inputRank = interp.getInputTensor(0).shape().size
            interpreter = interp
        } catch (e: Exception) {
            // Model missing/corrupt: identification degrades gracefully to
            // "unavailable" (matches identify.py's available()==False path)
            // rather than crashing capture/detection, which must keep working.
            interpreter = null
        }
    }

    private fun loadModelFile(context: Context): MappedByteBuffer {
        val afd = context.assets.openFd("yamnet.tflite")
        FileInputStream(afd.fileDescriptor).use { input ->
            val channel = input.channel
            return channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        }
    }

    override fun available(): Boolean = interpreter != null

    fun classify(xIn: DoubleArray, sr: Int = Config.ANALYSIS_SR, topK: Int = Config.TOP_K): List<Map<String, Any>> {
        val interpreter = this.interpreter ?: return emptyList()
        require(sr == Config.ANALYSIS_SR) { "YAMNet needs ${Config.ANALYSIS_SR} Hz, got $sr" }

        var x = xIn
        // config.MIN_CLIP_SEC (0.96s = 15360 samples) is identify.py's minimum
        // for the ONNX export, which tolerates shorter input. This TFLite
        // export does not: hit "num_input_elements != num_output_elements
        // (15360 != 15600)" on-device from a real detected event's clip - its
        // first RESHAPE node requires >=15600 samples (0.975s), YAMNet's
        // documented canonical patch length. 16000 samples (a full second)
        // already worked in the same on-device test, so the constraint is a
        // minimum, not an exact-multiple requirement.
        val need = MIN_PATCH_SAMPLES
        if (x.size < need) x = x.copyOf(need) // zero-pads, matching np.pad

        var peak = 0.0
        for (v in x) { val a = abs(v); if (a > peak) peak = a }
        val norm = if (peak > 1.0) peak else 1.0

        val n = x.size
        val inputShape = if (inputRank >= 2) intArrayOf(1, n) else intArrayOf(n)
        synchronized(interpreter) {
            interpreter.resizeInput(0, inputShape)
            interpreter.allocateTensors()

            val inputBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            val fb = inputBuffer.asFloatBuffer()
            for (i in 0 until n) fb.put((x[i] / norm).toFloat())
            inputBuffer.rewind()

            val outTensor = interpreter.getOutputTensor(0)
            val outShape = outTensor.shape() // e.g. [patches, 521] or [1, patches, 521]
            val numClasses = outShape[outShape.size - 1]
            var numPatches = 1
            for (i in 0 until outShape.size - 1) numPatches *= max(1, outShape[i])

            val outputBuffer = ByteBuffer.allocateDirect(numPatches * numClasses * 4).order(ByteOrder.nativeOrder())
            interpreter.run(inputBuffer, outputBuffer)
            outputBuffer.rewind()
            val fOut = outputBuffer.asFloatBuffer()

            val mean = DoubleArray(numClasses)
            val mx = DoubleArray(numClasses) { Double.NEGATIVE_INFINITY }
            for (p in 0 until numPatches) {
                for (c in 0 until numClasses) {
                    val v = fOut.get(p * numClasses + c).toDouble()
                    mean[c] += v
                    if (v > mx[c]) mx[c] = v
                }
            }
            for (c in 0 until numClasses) mean[c] /= numPatches

            val order = (0 until numClasses).sortedByDescending { mean[it] }
            val out = ArrayList<Map<String, Any>>(topK)
            for (i in order) {
                val name = labelList.getOrElse(i) { "class_$i" }
                if (name in ignoreLabels) continue
                out.add(mapOf("label" to name, "score" to round4(mean[i]), "score_max" to round4(mx[i])))
                if (out.size >= topK) break
            }
            return out
        }
    }

    override fun classifyBest(seg: DoubleArray, segEnh: DoubleArray?, sr: Int): Pair<List<Map<String, Any>>, String> {
        val r = classify(seg, sr)
        if (segEnh == null) return r to "raw"
        val e = classify(segEnh, sr)
        val rs = (r.firstOrNull()?.get("score") as? Double) ?: 0.0
        val es = (e.firstOrNull()?.get("score") as? Double) ?: 0.0
        return if (es > rs) e to "enhanced" else r to "raw"
    }

    private fun round4(v: Double) = Math.round(v * 10000.0) / 10000.0
}
