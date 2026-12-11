package com.daytalk.app.asr

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.File

/**
 * 纯 JVM 可测的离线 ASR 输出净化、防复读幻觉与重叠边界合并工具：
 * - 去除可能残留的 `<|zh|><|NEUTRAL|><|Speech|>` 及 `<asr_text>` 控制标签；
 * - 拦截自回归 LLM-ASR（Qwen3-ASR）在纯底噪/远场模糊音频上偶发的连续复读死循环；
 * - 对 PauseChunker 硬切带来的 1.0s 重叠边界做最长后缀-前缀去重拼接，避免断字与重复字。
 */
object SenseVoiceTextCleaner {
    private val specialTagRegex = Regex("<\\|[^|>]+\\|>")
    private val asrTextPrefixRegex = Regex("^.*?<asr_text>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val multiSpaceRegex = Regex("\\s{2,}")
    private val shortNoiseFillers = setOf(
        "yeah", "yes", "okay", "ok", "the", "oh", "uh", "um", "mm", "hmm", "ah", "a", "i",
        "嗯", "啊", "哦", "呃", "唉", "ooo",
    )

    fun clean(raw: String, spanDurationMs: Long = Long.MAX_VALUE): String {
        val withoutPrefix = asrTextPrefixRegex.replace(raw, "")
        val noTags = specialTagRegex.replace(withoutPrefix, " ")
        val normalized = StreamingTextFormatter.cleanBilingualText(multiSpaceRegex.replace(noTags, " "))
        val deduped = stripRepetitionLoop(normalized)
        if (deduped.isEmpty()) return ""
        // 丢弃纯标点/空白幻觉（如底噪段常吐出的单个 "。" 或 "."）
        val bare = deduped.filter { it.isLetterOrDigit() }
        if (bare.isEmpty()) return ""
        // 丢弃独立单字底噪幻觉（如远场噪声常误触发的单个 "我。" / "啊。"）
        if (bare.length <= 1) return ""
        // 丢弃超短噪声段 (<1.5s) 上的单字英语/语气幻觉（如 "Yeah." / "The." / "Okay."）
        if (spanDurationMs < 1_500L && bare.lowercase() in shortNoiseFillers) {
            return ""
        }
        // 丢弃纯重复单字母/字符幻觉（如 "OOO。"）
        if (bare.lowercase().toSet().size == 1 && bare.length >= 2) {
            return ""
        }
        return deduped
    }

    /**
     * 自回归 ASR 复读死循环拦截器：
     * - 检测任意长度 2..24 字符的词组连续重复 ≥3 次（2 字词要求 ≥4 次以避开自然叠词）；
     * - 若复读区间占整段字符数 ≥55% 或从句首即开始死循环，判定该段为纯底噪幻觉并整段丢弃；
     * - 否则精准截断尾部的复读垃圾，保留前面真实有效的说话内容。
     */
    fun stripRepetitionLoop(text: String): String {
        val s = text.trim()
        if (s.length < 8) return s
        val n = s.length
        for (start in 0..(n - 6)) {
            val maxU = minOf(24, (n - start) / 3)
            for (u in 2..maxU) {
                var repeats = 1
                var pos = start + u
                while (pos + u <= n && s.regionMatches(pos, s, start, u)) {
                    repeats++
                    pos += u
                }
                val isLoop = (u >= 3 && repeats >= 3) || (u == 2 && repeats >= 4)
                if (!isLoop) continue

                val unit = s.substring(start, start + u)
                if (unit.none { it.isLetterOrDigit() }) continue

                // 吞并末尾被 maxNewTokens 截断的半截复读尾巴（如 "嗯，有三五"）
                var tailPos = pos
                var unitIdx = 0
                while (tailPos < n && unitIdx < u && s[tailPos] == unit[unitIdx]) {
                    tailPos++
                    unitIdx++
                }
                val loopChars = tailPos - start
                if (start == 0 || loopChars * 100 >= n * 55) {
                    return ""
                }
                val keepEnd = if (repeats >= 4) start else start + u
                return s.substring(0, keepEnd).trimEnd(' ', '，', ',', '、', '；', ';')
            }
        }
        return s
    }

    /**
     * 当两块之间存在硬切 1s 重叠时，检测前块尾部与后块头部 1..6 字符的最大重合并去重。
     */
    fun trimLeadingOverlap(prevText: String, nextText: String): String {
        val prev = prevText.trim()
        val next = nextText.trim()
        if (prev.isEmpty() || next.isEmpty()) return next
        val maxCheck = minOf(6, prev.length, next.length)
        for (len in maxCheck downTo 2) {
            val suffix = prev.substring(prev.length - len)
            if (next.startsWith(suffix)) {
                return next.substring(len).trimStart()
            }
        }
        return next
    }
}

data class TranscribedSegment(
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val text: String,
    val lang: String,
    val emotion: String,
)

data class FileTranscriptionResult(
    val segments: List<TranscribedSegment>,
    val audioDurationMs: Long,
    val elapsedMs: Long,
    val engineName: String = "",
) {
    val rtf: Float
        get() = if (audioDurationMs > 0L) elapsedMs.toFloat() / audioDurationMs.toFloat() else 0f
}

/**
 * 引擎 B：100% 离线整段高精度定稿引擎（运行在独立隔离进程 android:process=":local_asr"）：
 * - 2026 主力：Qwen3-ASR-0.6B (int8, Apache-2.0) — 语义级大模型转写 + 自动标点 + 原生个人热词注入；
 * - 轻量回退：SenseVoice-Small (int8, MIT/Apache-2.0) — 当 Qwen3-ASR 尚未安装时无缝接管；
 * - 前端配合 AudioFileDecoder (48k→16k) + PauseChunker (20~28s) + 能量语音门限 + -20 dBFS RMS 归一化 + 复读幻觉拦截；
 * - 进程空闲 360 秒后由 LocalAsrService 硬回收，归还 100% 原生堆。
 */
class SenseVoiceOfflineEngine(private val context: Context) {

    private var recognizer: OfflineRecognizer? = null
    private var loadedSpecId: String? = null
    private var loadedHotwordsCsv: String = ""

    fun isModelAvailable(): Boolean =
        LocalAsrModelCatalog.resolveOfflineSpec(context) != null

    fun activeEngineName(): String = when (LocalAsrModelCatalog.resolveOfflineSpec(context)?.id) {
        LocalAsrModelCatalog.QWEN3_ASR_0_6B.id -> "Qwen3-ASR-0.6B"
        LocalAsrModelCatalog.SENSEVOICE_CPU.id -> "SenseVoice-Small"
        else -> "未安装"
    }

    fun ensureLoaded(hotwordsCsv: String = ""): Boolean {
        val spec = LocalAsrModelCatalog.resolveOfflineSpec(context) ?: return false
        val normalizedHotwords = if (spec.id == LocalAsrModelCatalog.QWEN3_ASR_0_6B.id) {
            hotwordsCsv.trim()
        } else {
            ""
        }
        if (recognizer != null && loadedSpecId == spec.id && loadedHotwordsCsv == normalizedHotwords) {
            return true
        }
        release()

        val dir = LocalAsrModelCatalog.modelsDir(context)
        val modelDir = "${dir.absolutePath}/${spec.dirName}"

        return runCatching {
            val config = if (spec.id == LocalAsrModelCatalog.QWEN3_ASR_0_6B.id) {
                OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        qwen3Asr = OfflineQwen3AsrModelConfig(
                            convFrontend = "$modelDir/conv_frontend.onnx",
                            encoder = "$modelDir/encoder.int8.onnx",
                            decoder = "$modelDir/decoder.int8.onnx",
                            tokenizer = "$modelDir/tokenizer",
                            maxTotalLen = 512,
                            maxNewTokens = 160,
                            temperature = 0.0f,
                            topP = 1.0f,
                            seed = 42,
                            hotwords = normalizedHotwords,
                        ),
                        tokens = "",
                        numThreads = 4,
                        debug = false,
                        provider = "cpu",
                    ),
                )
            } else {
                OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = "$modelDir/model.int8.onnx",
                            language = "zh",
                            useInverseTextNormalization = true,
                        ),
                        tokens = "$modelDir/tokens.txt",
                        numThreads = 4,
                        debug = false,
                        provider = "cpu",
                    ),
                )
            }
            recognizer = OfflineRecognizer(assetManager = null, config = config)
            loadedSpecId = spec.id
            loadedHotwordsCsv = normalizedHotwords
            true
        }.getOrDefault(false)
    }

    fun transcribeAudioFile(file: File, hotwordsCsv: String = ""): FileTranscriptionResult {
        val t0 = SystemClock.elapsedRealtime()
        require(ensureLoaded(hotwordsCsv)) { "本地高精度转写模型尚未就绪" }
        val rec = recognizer!!
        val engineName = if (loadedSpecId == LocalAsrModelCatalog.QWEN3_ASR_0_6B.id) {
            "Qwen3-ASR-0.6B"
        } else {
            "SenseVoice-Small"
        }

        val pcm16 = AudioFileDecoder.decodeToMono16k(file)
        val audioDurationMs = (pcm16.size * 1000L) / PauseChunker.SAMPLE_RATE
        if (pcm16.size < PauseChunker.SAMPLE_RATE / 4) {
            return FileTranscriptionResult(emptyList(), audioDurationMs, SystemClock.elapsedRealtime() - t0, engineName)
        }

        val spans = PauseChunker.split(pcm16)
        val out = mutableListOf<TranscribedSegment>()
        var lastCleanText = ""

        for (span in spans) {
            // 能量语音门限：过滤纯环境底噪段，彻底杜绝自回归 ASR 复读幻觉并节省算力
            if (!PcmResampler.hasUsableSpeech(pcm16, span.startSample, span.sampleCount)) {
                continue
            }
            // -20 dBFS 自适应 RMS 归一化 + tanh 软限幅，显著提升远场/轻声普通话清晰度
            val floats = PcmResampler.normalizeSpeechForAsr(pcm16, span.startSample, span.sampleCount)
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(floats, PauseChunker.SAMPLE_RATE)
                rec.decode(stream)
                val res = rec.getResult(stream)
                val spanDurationMs = (span.sampleCount * 1000L) / PauseChunker.SAMPLE_RATE
                var cleaned = SenseVoiceTextCleaner.clean(res.text, spanDurationMs)
                if (span.hasOverlapWithPrev && lastCleanText.isNotEmpty()) {
                    cleaned = SenseVoiceTextCleaner.trimLeadingOverlap(lastCleanText, cleaned)
                }
                if (cleaned.isNotEmpty()) {
                    val startOffMs = (span.startSample * 1000L) / PauseChunker.SAMPLE_RATE
                    val endOffMs = (span.endSample * 1000L) / PauseChunker.SAMPLE_RATE
                    out.add(
                        TranscribedSegment(
                            startOffsetMs = startOffMs,
                            endOffsetMs = endOffMs,
                            text = cleaned,
                            lang = res.lang.orEmpty(),
                            emotion = res.emotion.orEmpty(),
                        ),
                    )
                    lastCleanText = cleaned
                }
            } finally {
                runCatching { stream.release() }
            }
        }

        val elapsed = SystemClock.elapsedRealtime() - t0
        return FileTranscriptionResult(out, audioDurationMs, elapsed, engineName)
    }

    fun release() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedSpecId = null
        loadedHotwordsCsv = ""
    }
}
