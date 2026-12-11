package com.daytalk.app.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.sqrt

/**
 * 零分配热路径 Silero VAD v5/v6 推理引擎：
 * - 实测校准门限：RMS_GATE = 0.002f（≈ -54 dBFS），低于此值直接跳过 ONNX 并清零 RNN 状态
 *   （避免 -42 dBFS 误砍近场轻声人声）；
 * - 预分配 Direct FloatBuffer 与输入 OnnxTensor，热路径接近零 GC 压力；
 * - 固定 16 kHz / 512 samples (32ms) + 64-sample context 滑窗。
 */
class SileroVadEngine(
    context: Context,
    private val assetModelPath: String = DEFAULT_ASSET_PATH,
    val rmsGate: Float = DEFAULT_RMS_GATE,
    val speechThreshold: Float = DEFAULT_SPEECH_THRESHOLD,
) : Closeable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    private val inputFloatBuf: FloatBuffer
    private val stateFloatBuf: FloatBuffer
    private val srLongBuf: LongBuffer

    private val inputTensor: OnnxTensor
    private val stateTensor: OnnxTensor
    private val srTensor: OnnxTensor

    private val contextTail = FloatArray(CONTEXT_SAMPLES)
    private val stateArray = FloatArray(STATE_SIZE)
    private val inputWindow = FloatArray(WINDOW_SAMPLES)

    private val pendingPcm = ShortArray(FRAME_SAMPLES)
    private var pendingFill = 0
    private var pendingStartEpochMs = 0L

    private var closed = false

    init {
        val modelBytes = context.assets.open(assetModelPath).use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        session = env.createSession(modelBytes, opts)

        inputFloatBuf = allocateDirectFloat(WINDOW_SAMPLES)
        stateFloatBuf = allocateDirectFloat(STATE_SIZE)
        srLongBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer().apply {
            put(0, SAMPLE_RATE_HZ.toLong())
        }

        inputTensor = OnnxTensor.createTensor(env, inputFloatBuf, longArrayOf(1L, WINDOW_SAMPLES.toLong()))
        stateTensor = OnnxTensor.createTensor(env, stateFloatBuf, longArrayOf(2L, 1L, 128L))

        val srInfo = session.inputInfo["sr"]?.info as? TensorInfo
        val srShape = if (srInfo != null && srInfo.shape.isEmpty()) longArrayOf() else longArrayOf(1L)
        srTensor = OnnxTensor.createTensor(env, srLongBuf, srShape)
    }

    /**
     * 喂入任意长度的 16 kHz 单声道 PCM16 批次，每凑满 512 样本 (32ms) 触发一次推理与回调。
     */
    fun processBatch(
        samples: ShortArray,
        offset: Int,
        length: Int,
        batchStartEpochMs: Long,
        onFrame: (framePcm: ShortArray, frameStartMs: Long, prob: Float, rms: Float, isSpeech: Boolean) -> Unit,
    ) {
        if (closed || length <= 0) return
        var cursor = offset
        var remaining = length
        var consumedFromBatch = 0

        while (remaining > 0) {
            if (pendingFill == 0) {
                pendingStartEpochMs = batchStartEpochMs + (consumedFromBatch * 1000L) / SAMPLE_RATE_HZ
            }
            val need = FRAME_SAMPLES - pendingFill
            val take = minOf(need, remaining)
            System.arraycopy(samples, cursor, pendingPcm, pendingFill, take)
            pendingFill += take
            cursor += take
            remaining -= take
            consumedFromBatch += take

            if (pendingFill == FRAME_SAMPLES) {
                val rms = computeRms(pendingPcm, FRAME_SAMPLES)
                val prob = inferFrame(pendingPcm, rms)
                val isSpeech = prob >= speechThreshold
                onFrame(pendingPcm, pendingStartEpochMs, prob, rms, isSpeech)
                pendingFill = 0
            }
        }
    }

    /**
     * 直接对单个 512-sample (32ms) 帧打分，便于 M0 门禁基准测试。
     */
    fun inferFrame(framePcm: ShortArray, precomputedRms: Float = computeRms(framePcm, FRAME_SAMPLES)): Float {
        if (closed) return 0f
        if (precomputedRms < rmsGate) {
            resetRnnState()
            return 0f
        }

        // 拼接 64 样本上下文 + 512 新样本 = 576 floats
        System.arraycopy(contextTail, 0, inputWindow, 0, CONTEXT_SAMPLES)
        for (i in 0 until FRAME_SAMPLES) {
            inputWindow[CONTEXT_SAMPLES + i] = framePcm[i] / 32768.0f
        }
        System.arraycopy(inputWindow, WINDOW_SAMPLES - CONTEXT_SAMPLES, contextTail, 0, CONTEXT_SAMPLES)

        inputFloatBuf.clear()
        inputFloatBuf.put(inputWindow)
        inputFloatBuf.rewind()

        stateFloatBuf.clear()
        stateFloatBuf.put(stateArray)
        stateFloatBuf.rewind()

        val inputs = mapOf(
            "input" to inputTensor,
            "state" to stateTensor,
            "sr" to srTensor,
        )
        session.run(inputs).use { results ->
            val outTensor = results.get("output").orElse(null) as? OnnxTensor
            val stateNTensor = results.get("stateN").orElse(null) as? OnnxTensor
            val prob = outTensor?.floatBuffer?.get(0) ?: 0f
            stateNTensor?.floatBuffer?.let { sb ->
                sb.rewind()
                sb.get(stateArray, 0, minOf(STATE_SIZE, sb.remaining()))
            }
            return prob
        }
    }

    fun resetRnnState() {
        stateArray.fill(0f)
        contextTail.fill(0f)
    }

    fun resetAll() {
        resetRnnState()
        pendingFill = 0
        pendingStartEpochMs = 0L
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { inputTensor.close() }
        runCatching { stateTensor.close() }
        runCatching { srTensor.close() }
        runCatching { session.close() }
    }

    companion object {
        const val DEFAULT_ASSET_PATH = "models/silero_vad.onnx"
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 512
        const val CONTEXT_SAMPLES = 64
        const val WINDOW_SAMPLES = FRAME_SAMPLES + CONTEXT_SAMPLES // 576
        const val STATE_SIZE = 2 * 1 * 128 // 256
        const val DEFAULT_RMS_GATE = 0.002f // ≈ -54 dBFS
        const val DEFAULT_SPEECH_THRESHOLD = 0.50f

        fun computeRms(samples: ShortArray, count: Int): Float {
            if (count <= 0) return 0f
            var sumSq = 0.0
            for (i in 0 until count) {
                val v = samples[i] / 32768.0
                sumSq += v * v
            }
            return sqrt(sumSq / count).toFloat()
        }

        private fun allocateDirectFloat(size: Int): FloatBuffer =
            ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
