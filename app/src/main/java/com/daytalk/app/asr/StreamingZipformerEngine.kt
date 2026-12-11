package com.daytalk.app.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * 纯 JVM 可测的双语流式文本清洗工具：
 * Zipformer 中英混合模型偶尔在汉字间输出空格或多余全大写英文，统一做自然中文排版归一化。
 */
object StreamingTextFormatter {
    private val cjkOrPunctBetweenSpaceRegex =
        Regex("([\\u4e00-\\u9fff，。！？、；：（）《》“”])\\s+([\\u4e00-\\u9fff，。！？、；：（）《》“”])")
    private val multiSpaceRegex = Regex("\\s{2,}")

    fun cleanBilingualText(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        // 连续消除汉字与中文标点之间的多余空格（x-asr-480ms 会在中文逗号/句号后吐空格）
        var prev: String
        do {
            prev = s
            s = cjkOrPunctBetweenSpaceRegex.replace(s, "$1$2")
        } while (s != prev)
        return multiSpaceRegex.replace(s, " ").trim()
    }
}

data class StreamingCaptionState(
    val partialText: String = "",
    val recentSentences: List<String> = emptyList(),
) {
    val displayLine: String
        get() = buildString {
            if (recentSentences.isNotEmpty()) {
                append(recentSentences.last())
                if (partialText.isNotEmpty()) append(" · ")
            }
            append(partialText)
        }.trim()
}

/**
 * 引擎 A：100% 离线实时流式转译引擎（优先 2026.06 x-asr-480ms 带标点流式 Zipformer2 int8，
 * 若未安装则自动回退旧版 Streaming Zipformer zh-en int8，全 Apache-2.0）。
 * - 专为「边说边跳字」体验设计，内置平滑弱音 AGC 增益，单线程顺序喂入 16 kHz PCM；
 * - 仅在前台亮屏 / 专注会议 / 说话期间按需驻留，切后台 15s 自动释放原生内存。
 */
class StreamingZipformerEngine(private val context: Context) {

    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var loadedSpecId: String? = null
    private val recentCommitted = ArrayDeque<String>(4)
    private var lastPartial: String = ""
    private var runningGain: Float = 1.0f

    fun isModelAvailable(): Boolean =
        LocalAsrModelCatalog.resolveStreamingSpec(context) != null

    fun isLoaded(): Boolean = recognizer != null && stream != null

    fun ensureLoaded(): Boolean {
        val spec = LocalAsrModelCatalog.resolveStreamingSpec(context) ?: return false
        if (recognizer != null && stream != null && loadedSpecId == spec.id) return true
        release()

        val dir = LocalAsrModelCatalog.modelsDir(context)
        val tokens = "${dir.absolutePath}/${spec.dirName}/tokens.txt"
        val (encoder, decoder, joiner, modelType) = if (spec.id == LocalAsrModelCatalog.X_ASR_480MS_PUNCT.id) {
            ModelPaths(
                encoder = "${dir.absolutePath}/${spec.dirName}/encoder.int8.onnx",
                decoder = "${dir.absolutePath}/${spec.dirName}/decoder.onnx",
                joiner = "${dir.absolutePath}/${spec.dirName}/joiner.int8.onnx",
                modelType = "", // ONNX 元数据自动识别 zipformer2
            )
        } else {
            ModelPaths(
                encoder = "${dir.absolutePath}/${spec.dirName}/encoder-epoch-99-avg-1.int8.onnx",
                decoder = "${dir.absolutePath}/${spec.dirName}/decoder-epoch-99-avg-1.onnx",
                joiner = "${dir.absolutePath}/${spec.dirName}/joiner-epoch-99-avg-1.int8.onnx",
                modelType = "zipformer",
            )
        }

        return runCatching {
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder,
                        decoder = decoder,
                        joiner = joiner,
                    ),
                    tokens = tokens,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                    modelType = modelType,
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0.0f),
                    rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.1f, minUtteranceLength = 0.0f),
                    rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0.0f, minUtteranceLength = 18.0f),
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
            )
            val rec = OnlineRecognizer(assetManager = null, config = config)
            val st = rec.createStream()
            recognizer = rec
            stream = st
            loadedSpecId = spec.id
            runningGain = 1.0f
            true
        }.getOrDefault(false)
    }

    /**
     * 喂入 16 kHz PCM16 并立即推进流式解码（附带防泵噪的平滑弱音 AGC），返回当前实时字幕快照。
     */
    fun acceptPcm16(samples: ShortArray, length: Int): StreamingCaptionState? {
        if (length <= 0) return null
        if (!ensureLoaded()) return null
        val rec = recognizer ?: return null
        val st = stream ?: return null

        val floats = applySmoothedOnlineAgc(samples, length)
        st.acceptWaveform(floats, 16_000)
        while (rec.isReady(st)) {
            rec.decode(st)
        }
        val cleaned = StreamingTextFormatter.cleanBilingualText(rec.getResult(st).text)
        val endpoint = rec.isEndpoint(st)

        if (endpoint) {
            if (cleaned.isNotEmpty()) {
                if (recentCommitted.size >= 3) recentCommitted.removeFirst()
                recentCommitted.addLast(cleaned)
            }
            lastPartial = ""
            rec.reset(st)
        } else {
            lastPartial = cleaned
        }

        return StreamingCaptionState(
            partialText = lastPartial,
            recentSentences = recentCommitted.toList(),
        )
    }

    /**
     * 轻量在线平滑 AGC：仅对有效语音帧（> -46 dBFS）平滑抬升至目标 -20 dBFS（上限 +12 dB），
     * 静音期间缓慢回落，避免把环境底噪泵大。
     */
    private fun applySmoothedOnlineAgc(samples: ShortArray, length: Int): FloatArray {
        val len = length.coerceAtMost(samples.size)
        val floats = FloatArray(len)
        var sumSq = 0.0
        for (i in 0 until len) {
            val v = samples[i] / 32768.0f
            floats[i] = v
            sumSq += v * v
        }
        val rms = kotlin.math.sqrt(sumSq / len).toFloat()
        val targetGain = if (rms >= 0.005f && rms < 0.10f) {
            (0.10f / rms).coerceIn(1.0f, 4.0f)
        } else if (rms >= 0.10f) {
            1.0f
        } else {
            runningGain * 0.9f + 0.1f // 静音期缓慢回落至 1.0
        }
        val alpha = if (targetGain < runningGain) 0.45f else 0.18f
        runningGain = (runningGain + alpha * (targetGain - runningGain)).coerceIn(1.0f, 4.0f)

        if (runningGain > 1.03f) {
            for (i in 0 until len) {
                val b = floats[i] * runningGain
                floats[i] = if (kotlin.math.abs(b) > 0.85f) {
                    kotlin.math.tanh(b.toDouble()).toFloat()
                } else {
                    b
                }
            }
        }
        return floats
    }

    private data class ModelPaths(
        val encoder: String,
        val decoder: String,
        val joiner: String,
        val modelType: String,
    )

    fun resetStream() {
        val rec = recognizer
        val st = stream
        if (rec != null && st != null) {
            val cleaned = StreamingTextFormatter.cleanBilingualText(rec.getResult(st).text)
            if (cleaned.isNotEmpty()) {
                if (recentCommitted.size >= 3) recentCommitted.removeFirst()
                recentCommitted.addLast(cleaned)
            }
            lastPartial = ""
            runCatching { rec.reset(st) }
        }
    }

    fun clearHistory() {
        recentCommitted.clear()
        lastPartial = ""
    }

    fun release() {
        runCatching { stream?.release() }
        runCatching { recognizer?.release() }
        stream = null
        recognizer = null
        loadedSpecId = null
        lastPartial = ""
        runningGain = 1.0f
    }
}
