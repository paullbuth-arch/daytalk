package com.daytalk.app.asr

import android.content.Context
import android.os.Looper
import com.daytalk.app.core.AsrDailyProfile
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * 说话人无关的 20~28s 停顿切块器（PauseChunker）：
 * - 优先在 [15s..20s] 向后找最后一个 ≥200ms 停顿（20ms 帧 RMS < 0.006）；
 * - 否则在 [20s..28s] 向前找首个停顿；
 * - 若持续无停顿则在 [23s..28s] 最轻声处硬切，并在下一块开头携带 1.0s 重叠防断字；
 * - 严格保留内部停顿不做远场静音裁剪（避免远场 CER 从 25.6% 暴跌到 36.9%）；
 * - 上限 28s 为高通 QNN HTP 30s 静态窗口预留 2s 安全裕度。
 */
object PauseChunker {
    const val SAMPLE_RATE = 16_000
    const val TARGET_SAMPLES = 20 * SAMPLE_RATE     // 20s
    const val LIMIT_SAMPLES = 28 * SAMPLE_RATE      // 28s
    const val BACK_WINDOW_SAMPLES = 5 * SAMPLE_RATE // 15s..20s
    const val OVERLAP_SAMPLES = 1 * SAMPLE_RATE     // 1.0s
    const val FRAME_SAMPLES = 320                   // 20ms @ 16 kHz
    const val MIN_PAUSE_FRAMES = 10                 // 200ms
    const val PAUSE_RMS_THRESHOLD = 0.006f

    data class ChunkSpan(
        val startSample: Int,
        val endSample: Int,
        val hasOverlapWithPrev: Boolean,
    ) {
        val sampleCount: Int get() = endSample - startSample
    }

    fun split(pcm: ShortArray): List<ChunkSpan> {
        val total = pcm.size
        if (total == 0) return emptyList()
        if (total <= LIMIT_SAMPLES) {
            return listOf(ChunkSpan(0, total, hasOverlapWithPrev = false))
        }

        val out = mutableListOf<ChunkSpan>()
        val pauseThreshold = computeAdaptivePauseThreshold(pcm)
        var cursor = 0
        var prevHardCut = false

        while (cursor < total) {
            val remaining = total - cursor
            if (remaining <= LIMIT_SAMPLES) {
                out.add(ChunkSpan(cursor, total, hasOverlapWithPrev = prevHardCut))
                break
            }

            // 1) 在 [cursor+15s .. cursor+20s] 找最后一个 ≥200ms 停顿（基于当前录音自适应底噪阈值）
            val backStart = cursor + (TARGET_SAMPLES - BACK_WINDOW_SAMPLES)
            val targetEnd = cursor + TARGET_SAMPLES
            val backPause = findLastPauseMid(pcm, backStart, targetEnd, pauseThreshold)
            if (backPause != null) {
                out.add(ChunkSpan(cursor, backPause, hasOverlapWithPrev = prevHardCut))
                cursor = backPause
                prevHardCut = false
                continue
            }

            // 2) 在 [cursor+20s .. cursor+28s] 找第一个 ≥200ms 停顿
            val limitEnd = cursor + LIMIT_SAMPLES
            val fwdPause = findFirstPauseMid(pcm, targetEnd, limitEnd, pauseThreshold)
            if (fwdPause != null) {
                out.add(ChunkSpan(cursor, fwdPause, hasOverlapWithPrev = prevHardCut))
                cursor = fwdPause
                prevHardCut = false
                continue
            }

            // 3) 无停顿则在 [cursor+23s .. cursor+28s] 最轻帧硬切，下一块携带 1.0s 重叠
            val hardCut = findQuietestFrameMid(pcm, cursor + 23 * SAMPLE_RATE, limitEnd)
            out.add(ChunkSpan(cursor, hardCut, hasOverlapWithPrev = prevHardCut))
            cursor = (hardCut - OVERLAP_SAMPLES).coerceAtLeast(cursor + SAMPLE_RATE)
            prevHardCut = true
        }
        return out
    }

    /**
     * 基于整段音频 15 分位底噪动态估算停顿阈值：
     * 安静室内保持 0.006 基准，空调/办公室/街边环境自动抬升至底噪 × 1.65（上限 0.035），
     * 避免背景底噪略高就永远找不到停顿、被迫在句中硬切导致断字。
     */
    fun computeAdaptivePauseThreshold(pcm: ShortArray): Float {
        val frameCount = pcm.size / FRAME_SAMPLES
        if (frameCount < 10) return PAUSE_RMS_THRESHOLD
        val step = (frameCount / 250).coerceAtLeast(1)
        val sampled = ArrayList<Float>(minOf(frameCount, 260))
        var idx = 0
        while (idx < frameCount) {
            sampled.add(frameRms(pcm, idx * FRAME_SAMPLES))
            idx += step
        }
        sampled.sort()
        val p15 = sampled[((sampled.size - 1) * 0.15f).toInt().coerceIn(0, sampled.lastIndex)]
        return maxOf(PAUSE_RMS_THRESHOLD, p15 * 1.65f).coerceAtMost(0.035f)
    }

    private fun findLastPauseMid(pcm: ShortArray, from: Int, to: Int, threshold: Float): Int? {
        var runStart = -1
        var runFrames = 0
        var bestMid: Int? = null
        var pos = from
        while (pos + FRAME_SAMPLES <= to) {
            if (frameRms(pcm, pos) < threshold) {
                if (runStart < 0) runStart = pos
                runFrames++
                if (runFrames >= MIN_PAUSE_FRAMES) {
                    bestMid = (runStart + pos + FRAME_SAMPLES) / 2
                }
            } else {
                runStart = -1
                runFrames = 0
            }
            pos += FRAME_SAMPLES
        }
        return bestMid
    }

    private fun findFirstPauseMid(pcm: ShortArray, from: Int, to: Int, threshold: Float): Int? {
        var runStart = -1
        var runFrames = 0
        var pos = from
        while (pos + FRAME_SAMPLES <= to) {
            if (frameRms(pcm, pos) < threshold) {
                if (runStart < 0) runStart = pos
                runFrames++
                if (runFrames >= MIN_PAUSE_FRAMES) {
                    return (runStart + pos + FRAME_SAMPLES) / 2
                }
            } else {
                runStart = -1
                runFrames = 0
            }
            pos += FRAME_SAMPLES
        }
        return null
    }

    private fun findQuietestFrameMid(pcm: ShortArray, from: Int, to: Int): Int {
        var bestRms = Float.MAX_VALUE
        var bestMid = to
        var pos = from
        while (pos + FRAME_SAMPLES <= to) {
            val r = frameRms(pcm, pos)
            if (r < bestRms) {
                bestRms = r
                bestMid = pos + FRAME_SAMPLES / 2
            }
            pos += FRAME_SAMPLES
        }
        return bestMid
    }

    private fun frameRms(pcm: ShortArray, start: Int): Float {
        var sumSq = 0.0
        for (i in start until start + FRAME_SAMPLES) {
            val v = pcm[i] / 32768.0
            sumSq += v * v
        }
        return sqrt(sumSq / FRAME_SAMPLES).toFloat()
    }
}

/**
 * 100% 本地 ASR 模型目录清单（存于 noBackupFilesDir/asr-models，零云备份泄露）。
 */
enum class AsrModelUiTier {
    BUNDLED,
    RECOMMENDED,
    ADVANCED,
    EXPERIMENTAL,
}

data class ModelFileEntry(
    val relativePath: String,
    val primaryUrl: String,
    val mirrorUrl: String,
    val minBytes: Long,
    val extraMirrorUrls: List<String> = emptyList(),
    val bundledAssetPath: String? = null,
) {
    fun candidateUrls(): List<String> = buildList {
        if (mirrorUrl.isNotBlank()) add(mirrorUrl)
        for (u in extraMirrorUrls) {
            if (u.isNotBlank()) add(u)
        }
        if (primaryUrl.isNotBlank()) add(primaryUrl)
    }.distinct()
}

data class LocalAsrModelSpec(
    val id: String,
    val displayName: String,
    val roleLabel: String,
    val dirName: String,
    val approxSizeLabel: String,
    val licenseLabel: String,
    val downloadable: Boolean = true,
    val bundled: Boolean = false,
    val uiTier: AsrModelUiTier = AsrModelUiTier.ADVANCED,
    val files: List<ModelFileEntry> = emptyList(),
)

object LocalAsrModelCatalog {
    private const val ZF_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main"
    private const val ZF_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main"
    private const val ZF_MS = "https://modelscope.cn/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/master"
    private const val SV_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"
    private const val SV_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"
    private const val SV_MS = "https://modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/master"
    private const val VP_HF = "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/main"
    private const val VP_MIRROR = "https://hf-mirror.com/csukuangfj/speaker-embedding-models/resolve/main"
    private const val XASR_MS = "https://modelscope.cn/models/bujidc/sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05/resolve/master"
    private const val QWEN3_ASR_HF = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main"
    private const val QWEN3_ASR_MS = "https://modelscope.cn/models/bujidc/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/master"
    private const val QWEN3_ASR_1_7B_HF = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-1.7B-int8-2026-03-25/resolve/main"
    private const val QWEN3_ASR_1_7B_MS = "https://modelscope.cn/models/vivibit/v-voice-qwen3-asr-1.7b-int8/resolve/master"
    private const val FUNASR_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-funasr-nano-int8-2025-12-30/resolve/main"
    private const val FUNASR_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-funasr-nano-int8-2025-12-30/resolve/main"
    private const val FUNASR_MS = "https://modelscope.cn/models/lorneluo/sherpa-onnx-funasr-nano-int8-2025-12-30/resolve/master"
    private const val PYANNOTE_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/resolve/main"
    private const val PYANNOTE_MS = "https://modelscope.cn/models/pengzhendong/sherpa-onnx-pyannote-segmentation-3-0/resolve/master"
    private const val GTCRN_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-speech-enhancement-gtcrn/resolve/main"
    private const val GTCRN_MS = "https://modelscope.cn/models/zyaztec/sherpa-onnx-gtcrn-simple/resolve/master"
    private const val FIRERED_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-fire-red-asr-large-zh_en-2025-02-16/resolve/main"
    private const val FIRERED_MS = "https://modelscope.cn/models/csukuangfj/sherpa-onnx-fire-red-asr-large-zh_en-2025-02-16/resolve/master"
    private const val GH_ASSETS = "https://github.com/paullbuth-arch/daytalk/releases/download/models-assets-v1"
    private const val GH_ASSETS_CN1 = "https://gh-proxy.com/$GH_ASSETS"
    private const val GH_ASSETS_CN2 = "https://ghfast.top/$GH_ASSETS"
    private const val SHERPA_DENOISE_CN = "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models"

    /**
     * 引擎 A（2026 主力）：X-ASR 480ms 带标点双语流式 Zipformer2 int8（Apache-2.0）。
     */
    val X_ASR_480MS_PUNCT = LocalAsrModelSpec(
        id = "x-asr-480ms-punct",
        displayName = "实时双语字幕引擎 (2026 带标点)",
        roleLabel = "引擎 A · 边说边出字 + 实时标点",
        dirName = "x-asr-480ms-punct",
        approxSizeLabel = "162 MB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/tokens.txt",
                primaryUrl = "$XASR_MS/tokens.txt",
                mirrorUrl = "$XASR_MS/tokens.txt",
                minBytes = 10_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/joiner.int8.onnx",
                primaryUrl = "$XASR_MS/joiner.int8.onnx",
                mirrorUrl = "$XASR_MS/joiner.int8.onnx",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/decoder.onnx",
                primaryUrl = "$XASR_MS/decoder.onnx",
                mirrorUrl = "$XASR_MS/decoder.onnx",
                minBytes = 5_000_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/encoder.int8.onnx",
                primaryUrl = "$XASR_MS/encoder.int8.onnx",
                mirrorUrl = "$XASR_MS/encoder.int8.onnx",
                minBytes = 80_000_000L,
            ),
        ),
    )

    /**
     * 引擎 A（旧版回退）：Zipformer 双语流式 int8（Apache-2.0）。
     */
    val STREAMING_ZIPFORMER_ZH_EN = LocalAsrModelSpec(
        id = "streaming-zipformer-zh-en",
        displayName = "Zipformer 双语流式 (兼容)",
        roleLabel = "引擎 A · 轻量实时字幕",
        dirName = "streaming-zipformer-zh-en",
        approxSizeLabel = "190 MB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/tokens.txt",
                primaryUrl = "$ZF_HF/tokens.txt",
                mirrorUrl = "$ZF_MS/tokens.txt",
                extraMirrorUrls = listOf("$ZF_MIRROR/tokens.txt"),
                minBytes = 10_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/joiner-epoch-99-avg-1.int8.onnx",
                primaryUrl = "$ZF_HF/joiner-epoch-99-avg-1.int8.onnx",
                mirrorUrl = "$ZF_MS/joiner-epoch-99-avg-1.int8.onnx",
                extraMirrorUrls = listOf("$ZF_MIRROR/joiner-epoch-99-avg-1.int8.onnx"),
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/decoder-epoch-99-avg-1.onnx",
                primaryUrl = "$ZF_HF/decoder-epoch-99-avg-1.onnx",
                mirrorUrl = "$ZF_MS/decoder-epoch-99-avg-1.onnx",
                extraMirrorUrls = listOf("$ZF_MIRROR/decoder-epoch-99-avg-1.onnx"),
                minBytes = 5_000_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/encoder-epoch-99-avg-1.int8.onnx",
                primaryUrl = "$ZF_HF/encoder-epoch-99-avg-1.int8.onnx",
                mirrorUrl = "$ZF_MS/encoder-epoch-99-avg-1.int8.onnx",
                extraMirrorUrls = listOf("$ZF_MIRROR/encoder-epoch-99-avg-1.int8.onnx"),
                minBytes = 50_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（2026 主力）：Qwen3-ASR-0.6B int8（Apache-2.0，语义级高精度定稿 + 原生热词 + 标点）。
     */
    val QWEN3_ASR_0_6B = LocalAsrModelSpec(
        id = "qwen3-asr-0.6b-int8",
        displayName = "Qwen3-ASR 语义高精度引擎 (int8)",
        roleLabel = "引擎 B · 日常口语/远场高精度定稿 + 原生热词",
        dirName = "qwen3-asr-0.6b",
        approxSizeLabel = "940 MB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/vocab.json",
                primaryUrl = "$QWEN3_ASR_HF/tokenizer/vocab.json",
                mirrorUrl = "$QWEN3_ASR_MS/tokenizer/vocab.json",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/merges.txt",
                primaryUrl = "$QWEN3_ASR_HF/tokenizer/merges.txt",
                mirrorUrl = "$QWEN3_ASR_MS/tokenizer/merges.txt",
                minBytes = 500_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/tokenizer_config.json",
                primaryUrl = "$QWEN3_ASR_HF/tokenizer/tokenizer_config.json",
                mirrorUrl = "$QWEN3_ASR_MS/tokenizer/tokenizer_config.json",
                minBytes = 2_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/conv_frontend.onnx",
                primaryUrl = "$QWEN3_ASR_HF/conv_frontend.onnx",
                mirrorUrl = "$QWEN3_ASR_MS/conv_frontend.onnx",
                minBytes = 20_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/encoder.int8.onnx",
                primaryUrl = "$QWEN3_ASR_HF/encoder.int8.onnx",
                mirrorUrl = "$QWEN3_ASR_MS/encoder.int8.onnx",
                minBytes = 100_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/decoder.int8.onnx",
                primaryUrl = "$QWEN3_ASR_HF/decoder.int8.onnx",
                mirrorUrl = "$QWEN3_ASR_MS/decoder.int8.onnx",
                minBytes = 500_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（推荐必装主力）：SenseVoice-Small int8（MIT / Apache-2.0，国内优先 ModelScope 10MB/s+ 高速直连）。
     */
    val SENSEVOICE_CPU = LocalAsrModelSpec(
        id = "sensevoice-cpu-int8",
        displayName = "SenseVoice 离线语音引擎 (推荐)",
        roleLabel = "必装主力 · 全天省电离线转写（中/粤/英，ModelScope 直连）",
        dirName = "sensevoice-cpu",
        approxSizeLabel = "229 MB",
        licenseLabel = "MIT / Apache-2.0",
        downloadable = true,
        uiTier = AsrModelUiTier.RECOMMENDED,
        files = listOf(
            ModelFileEntry(
                relativePath = "sensevoice-cpu/tokens.txt",
                primaryUrl = "$SV_HF/tokens.txt",
                mirrorUrl = "$SV_MS/tokens.txt",
                extraMirrorUrls = listOf("$SV_MIRROR/tokens.txt"),
                minBytes = 50_000L,
            ),
            ModelFileEntry(
                relativePath = "sensevoice-cpu/model.int8.onnx",
                primaryUrl = "$SV_HF/model.int8.onnx",
                mirrorUrl = "$SV_MS/model.int8.onnx",
                extraMirrorUrls = listOf("$SV_MIRROR/model.int8.onnx"),
                minBytes = 100_000_000L,
            ),
        ),
    )

    /**
     * 本机声纹认人模型：CAM++ 3D-Speaker 中文/通用 16k（Apache-2.0，仅 ~28 MB，认出「我」与熟人）。
     */
    val CAMPPLUS_VOICEPRINT = LocalAsrModelSpec(
        id = "campplus-voiceprint-zh",
        displayName = "CAM++ 本机声纹认人模型",
        roleLabel = "推荐必装 · 离线区分「我」与熟人，配合内置 Pyannote 切分多人",
        dirName = "voiceprint-campplus",
        approxSizeLabel = "28 MB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        uiTier = AsrModelUiTier.RECOMMENDED,
        files = listOf(
            ModelFileEntry(
                relativePath = "voiceprint-campplus/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                primaryUrl = "$GH_ASSETS/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                mirrorUrl = "$GH_ASSETS_CN1/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                extraMirrorUrls = listOf(
                    "$GH_ASSETS_CN2/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                    "$VP_MIRROR/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                    "$VP_HF/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
                ),
                minBytes = 15_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（实验性 NPU 加速）：SenseVoice-Small QNN HTP 30s 静态窗口 int8（托管于 DayTalk GitHub Releases + 国内加速镜）。
     */
    val SENSEVOICE_QNN_30S = LocalAsrModelSpec(
        id = "sensevoice-qnn-30s",
        displayName = "SenseVoice NPU 加速引擎 (QNN 30s)",
        roleLabel = "实验性 · 骁龙 Hexagon HTP NPU 加速（开放 DSP 权限的 ROM 可用）",
        dirName = "sensevoice-qnn-30s",
        approxSizeLabel = "228 MB",
        licenseLabel = "MIT / Apache-2.0",
        downloadable = true,
        uiTier = AsrModelUiTier.EXPERIMENTAL,
        files = listOf(
            ModelFileEntry(
                relativePath = "sensevoice-qnn-30s/tokens.txt",
                primaryUrl = "$GH_ASSETS/sensevoice-qnn-30s-tokens.txt",
                mirrorUrl = "$GH_ASSETS_CN1/sensevoice-qnn-30s-tokens.txt",
                extraMirrorUrls = listOf(
                    "$GH_ASSETS_CN2/sensevoice-qnn-30s-tokens.txt",
                    "$SV_MS/tokens.txt",
                ),
                minBytes = 50_000L,
            ),
            ModelFileEntry(
                relativePath = "sensevoice-qnn-30s/libmodel.so",
                primaryUrl = "$GH_ASSETS/sensevoice-qnn-30s-libmodel.so",
                mirrorUrl = "$GH_ASSETS_CN1/sensevoice-qnn-30s-libmodel.so",
                extraMirrorUrls = listOf(
                    "$GH_ASSETS_CN2/sensevoice-qnn-30s-libmodel.so",
                ),
                minBytes = 100_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（粤语 & 多方言主力）：Fun-ASR-Nano int8（Apache-2.0，粤语 + 7 大方言 + 26 口音 + 原生热词，ModelScope 直连）。
     */
    val FUNASR_NANO_INT8 = LocalAsrModelSpec(
        id = "funasr-nano-int8",
        displayName = "Fun-ASR-Nano 粤语/多方言引擎 (int8)",
        roleLabel = "引擎 B 方言档 · 粤语/7大方言/26口音 + 原生热词",
        dirName = "funasr-nano-int8",
        approxSizeLabel = "950 MB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "funasr-nano-int8/Qwen3-0.6B/vocab.json",
                primaryUrl = "$FUNASR_HF/Qwen3-0.6B/vocab.json",
                mirrorUrl = "$FUNASR_MS/Qwen3-0.6B/vocab.json",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/Qwen3-0.6B/vocab.json"),
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "funasr-nano-int8/Qwen3-0.6B/merges.txt",
                primaryUrl = "$FUNASR_HF/Qwen3-0.6B/merges.txt",
                mirrorUrl = "$FUNASR_MS/Qwen3-0.6B/merges.txt",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/Qwen3-0.6B/merges.txt"),
                minBytes = 500_000L,
            ),
            ModelFileEntry(
                relativePath = "funasr-nano-int8/Qwen3-0.6B/tokenizer.json",
                primaryUrl = "$FUNASR_HF/Qwen3-0.6B/tokenizer.json",
                mirrorUrl = "$FUNASR_MS/Qwen3-0.6B/tokenizer.json",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/Qwen3-0.6B/tokenizer.json"),
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "funasr-nano-int8/embedding.int8.onnx",
                primaryUrl = "$FUNASR_HF/embedding.int8.onnx",
                mirrorUrl = "$FUNASR_MS/embedding.int8.onnx",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/embedding.int8.onnx"),
                minBytes = 80_000_000L,
            ),
            ModelFileEntry(
                relativePath = "funasr-nano-int8/encoder_adaptor.int8.onnx",
                primaryUrl = "$FUNASR_HF/encoder_adaptor.int8.onnx",
                mirrorUrl = "$FUNASR_MS/encoder_adaptor.int8.onnx",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/encoder_adaptor.int8.onnx"),
                minBytes = 100_000_000L,
            ),
            ModelFileEntry(
                relativePath = "funasr-nano-int8/llm.int8.onnx",
                primaryUrl = "$FUNASR_HF/llm.int8.onnx",
                mirrorUrl = "$FUNASR_MS/llm.int8.onnx",
                extraMirrorUrls = listOf("$FUNASR_MIRROR/llm.int8.onnx"),
                minBytes = 300_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（按需单句深度精校）：Qwen3-ASR-1.7B int8（Apache-2.0，22 种方言 + 专业术语深度精校）。
     */
    val QWEN3_ASR_1_7B = LocalAsrModelSpec(
        id = "qwen3-asr-1.7b-int8",
        displayName = "Qwen3-ASR-1.7B 深度精校引擎 (int8)",
        roleLabel = "精校专用 · 时间轴单句按需深度重转 + 22种方言",
        dirName = "qwen3-asr-1.7b",
        approxSizeLabel = "2.4 GB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/tokenizer/vocab.json",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/tokenizer/vocab.json",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/tokenizer/vocab.json",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/tokenizer/merges.txt",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/tokenizer/merges.txt",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/tokenizer/merges.txt",
                minBytes = 500_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/tokenizer/tokenizer_config.json",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/tokenizer/tokenizer_config.json",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/tokenizer/tokenizer_config.json",
                minBytes = 2_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/conv_frontend.onnx",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/conv_frontend.onnx",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/conv_frontend.onnx",
                minBytes = 20_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/encoder.int8.onnx",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/encoder.int8.onnx",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/encoder.int8.onnx",
                minBytes = 150_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-1.7b/decoder.int8.onnx",
                primaryUrl = "$QWEN3_ASR_1_7B_HF/decoder.int8.onnx",
                mirrorUrl = "$QWEN3_ASR_1_7B_MS/decoder.int8.onnx",
                minBytes = 1_000_000_000L,
            ),
        ),
    )

    /**
     * 多人说话人分离模型：Pyannote Segmentation 3.0 int8（MIT，仅 1.5 MB，已内置进 APK 免下载）。
     */
    val PYANNOTE_SEG_3_0 = LocalAsrModelSpec(
        id = "pyannote-seg-3.0",
        displayName = "Pyannote 3.0 多人说话人分离",
        roleLabel = "内置组件 · 联合 CAM++ 自动切分多人会议发言",
        dirName = "pyannote-seg-3.0",
        approxSizeLabel = "1.5 MB",
        licenseLabel = "MIT",
        downloadable = true,
        bundled = true,
        uiTier = AsrModelUiTier.BUNDLED,
        files = listOf(
            ModelFileEntry(
                relativePath = "pyannote-seg-3.0/model.int8.onnx",
                primaryUrl = "$PYANNOTE_HF/model.int8.onnx",
                mirrorUrl = "$PYANNOTE_MS/model.int8.onnx",
                minBytes = 500_000L,
                bundledAssetPath = "models/pyannote_seg_3_0.int8.onnx",
            ),
        ),
    )

    /**
     * 引擎 B（普通话/中英旗舰）：FireRedASR-AED-L 1.1B int8（Apache-2.0，普通话与中英混读低幻觉高准率，ModelScope 直连）。
     */
    val FIRERED_ASR_L = LocalAsrModelSpec(
        id = "firered-asr-large-zh-en",
        displayName = "FireRedASR-L 普通话/中英旗舰 (int8)",
        roleLabel = "普通话旗舰 · 1.1B AED，低幻觉高准率（普通话 + 中英混读）",
        dirName = "firered-asr-large",
        approxSizeLabel = "1.6 GB",
        licenseLabel = "Apache-2.0",
        downloadable = true,
        uiTier = AsrModelUiTier.ADVANCED,
        files = listOf(
            ModelFileEntry(
                relativePath = "firered-asr-large/tokens.txt",
                primaryUrl = "$FIRERED_HF/tokens.txt",
                mirrorUrl = "$FIRERED_MS/tokens.txt",
                minBytes = 30_000L,
            ),
            ModelFileEntry(
                relativePath = "firered-asr-large/encoder.int8.onnx",
                primaryUrl = "$FIRERED_HF/encoder.int8.onnx",
                mirrorUrl = "$FIRERED_MS/encoder.int8.onnx",
                minBytes = 800_000_000L,
            ),
            ModelFileEntry(
                relativePath = "firered-asr-large/decoder.int8.onnx",
                primaryUrl = "$FIRERED_HF/decoder.int8.onnx",
                mirrorUrl = "$FIRERED_MS/decoder.int8.onnx",
                minBytes = 250_000_000L,
            ),
        ),
    )

    /**
     * 进阶远场降噪与去混响器：DPDFNet-4（仅 11 MB，比 GTCRN 更擅长远场轻声与会议室混响增强）。
     */
    val DPDFNET_DENOISER = LocalAsrModelSpec(
        id = "dpdfnet4-denoiser",
        displayName = "DPDFNet-4 远场去混响降噪器",
        roleLabel = "进阶降噪 · 11 MB，低信噪比自动启用（替代 GTCRN 提升远场清晰度）",
        dirName = "dpdfnet-denoiser",
        approxSizeLabel = "11 MB",
        licenseLabel = "MIT / Apache-2.0",
        downloadable = true,
        uiTier = AsrModelUiTier.ADVANCED,
        files = listOf(
            ModelFileEntry(
                relativePath = "dpdfnet-denoiser/dpdfnet4.onnx",
                primaryUrl = "$GH_ASSETS/dpdfnet4.onnx",
                mirrorUrl = "$GH_ASSETS_CN1/dpdfnet4.onnx",
                extraMirrorUrls = listOf(
                    "$GH_ASSETS_CN2/dpdfnet4.onnx",
                    "$SHERPA_DENOISE_CN/dpdfnet4.onnx",
                ),
                minBytes = 8_000_000L,
            ),
        ),
    )

    /**
     * 前端远场语音降噪器：GTCRN Simple（MIT，仅 535 KB，已内置进 APK 免下载）。
     */
    val GTCRN_DENOISER = LocalAsrModelSpec(
        id = "gtcrn-denoiser",
        displayName = "GTCRN 远场语音降噪器",
        roleLabel = "内置组件 · 535 KB 轻量去底噪，提升远场/街边识别率",
        dirName = "gtcrn-denoiser",
        approxSizeLabel = "0.5 MB",
        licenseLabel = "MIT",
        downloadable = true,
        bundled = true,
        uiTier = AsrModelUiTier.BUNDLED,
        files = listOf(
            ModelFileEntry(
                relativePath = "gtcrn-denoiser/gtcrn_simple.onnx",
                primaryUrl = "$GTCRN_HF/gtcrn_simple.onnx",
                mirrorUrl = "$GTCRN_MS/gtcrn_simple.onnx",
                minBytes = 200_000L,
                bundledAssetPath = "models/gtcrn_simple.onnx",
            ),
        ),
    )

    fun hasQnnRuntimeLibs(context: Context): Boolean {
        val nativeDir = context.applicationInfo?.nativeLibraryDir ?: return false
        return File(nativeDir, "libQnnHtp.so").exists() &&
            File(nativeDir, "libQnnSystem.so").exists() &&
            LocalAsrService.hasSystemLib("libcdsprpc.so")
    }

    fun selectDailyOfflineSpecId(
        profile: AsrDailyProfile,
        preferQnnNpu: Boolean,
        hasQnnRuntime: Boolean,
        installedIds: Set<String>,
        npuFallbackDisabled: Boolean = false,
    ): String? {
        val allowNpu = preferQnnNpu && hasQnnRuntime && !npuFallbackDisabled
        val priority = when (profile) {
            AsrDailyProfile.ECO_NPU -> if (allowNpu) {
                listOf(
                    SENSEVOICE_QNN_30S.id,
                    SENSEVOICE_CPU.id,
                    QWEN3_ASR_0_6B.id,
                    FUNASR_NANO_INT8.id,
                    QWEN3_ASR_1_7B.id,
                )
            } else {
                listOf(
                    SENSEVOICE_CPU.id,
                    QWEN3_ASR_0_6B.id,
                    FUNASR_NANO_INT8.id,
                    QWEN3_ASR_1_7B.id,
                )
            }
            AsrDailyProfile.DIALECT_FUNASR -> buildList {
                add(FUNASR_NANO_INT8.id)
                if (allowNpu) add(SENSEVOICE_QNN_30S.id)
                add(QWEN3_ASR_0_6B.id)
                add(SENSEVOICE_CPU.id)
                add(QWEN3_ASR_1_7B.id)
            }
            AsrDailyProfile.QUALITY_QWEN3 -> buildList {
                add(QWEN3_ASR_0_6B.id)
                add(FIRERED_ASR_L.id)
                add(FUNASR_NANO_INT8.id)
                if (allowNpu) add(SENSEVOICE_QNN_30S.id)
                add(SENSEVOICE_CPU.id)
                add(QWEN3_ASR_1_7B.id)
            }
            AsrDailyProfile.MANDARIN_FIRERED -> buildList {
                add(FIRERED_ASR_L.id)
                add(QWEN3_ASR_0_6B.id)
                add(QWEN3_ASR_1_7B.id)
                add(FUNASR_NANO_INT8.id)
                if (allowNpu) add(SENSEVOICE_QNN_30S.id)
                add(SENSEVOICE_CPU.id)
            }
        }
        return priority.firstOrNull { it in installedIds }
    }

    fun selectLocalRefineSpecId(installedIds: Set<String>): String? {
        val priority = listOf(
            QWEN3_ASR_1_7B.id,
            FIRERED_ASR_L.id,
            FUNASR_NANO_INT8.id,
            QWEN3_ASR_0_6B.id,
            SENSEVOICE_CPU.id,
            SENSEVOICE_QNN_30S.id,
        )
        return priority.firstOrNull { it in installedIds }
    }

    fun specById(id: String): LocalAsrModelSpec? = allSpecs().firstOrNull { it.id == id }

    fun resolveStreamingSpec(context: Context): LocalAsrModelSpec? = when {
        isInstalled(context, X_ASR_480MS_PUNCT) -> X_ASR_480MS_PUNCT
        isInstalled(context, STREAMING_ZIPFORMER_ZH_EN) -> STREAMING_ZIPFORMER_ZH_EN
        else -> null
    }

    fun resolveDailyOfflineSpec(
        context: Context,
        profile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
        preferQnnNpu: Boolean = true,
        npuFallbackDisabled: Boolean = false,
    ): LocalAsrModelSpec? {
        val offlineSpecs = listOf(
            SENSEVOICE_QNN_30S,
            FIRERED_ASR_L,
            FUNASR_NANO_INT8,
            QWEN3_ASR_0_6B,
            QWEN3_ASR_1_7B,
            SENSEVOICE_CPU,
        )
        val installedIds = offlineSpecs.filter { isInstalled(context, it) }.map { it.id }.toSet()
        val chosenId = selectDailyOfflineSpecId(
            profile = profile,
            preferQnnNpu = preferQnnNpu,
            hasQnnRuntime = hasQnnRuntimeLibs(context),
            installedIds = installedIds,
            npuFallbackDisabled = npuFallbackDisabled,
        )
        return chosenId?.let { specById(it) }
    }

    fun resolveLocalRefineSpec(context: Context): LocalAsrModelSpec? {
        val offlineSpecs = listOf(
            QWEN3_ASR_1_7B,
            FIRERED_ASR_L,
            FUNASR_NANO_INT8,
            QWEN3_ASR_0_6B,
            SENSEVOICE_CPU,
            SENSEVOICE_QNN_30S,
        )
        val installedIds = offlineSpecs.filter { isInstalled(context, it) }.map { it.id }.toSet()
        return selectLocalRefineSpecId(installedIds)?.let { specById(it) }
    }

    fun resolveOfflineSpec(context: Context): LocalAsrModelSpec? =
        resolveDailyOfflineSpec(context, AsrDailyProfile.ECO_NPU, preferQnnNpu = true)

    fun activeDualSpecs(): List<LocalAsrModelSpec> = listOf(X_ASR_480MS_PUNCT, QWEN3_ASR_0_6B)

    fun bundledSpecs(): List<LocalAsrModelSpec> = listOf(
        GTCRN_DENOISER,
        PYANNOTE_SEG_3_0,
    )

    fun recommendedSpecs(): List<LocalAsrModelSpec> = listOf(
        SENSEVOICE_CPU,
        CAMPPLUS_VOICEPRINT,
    )

    fun advancedSpecs(): List<LocalAsrModelSpec> = listOf(
        DPDFNET_DENOISER,
        FIRERED_ASR_L,
        FUNASR_NANO_INT8,
        QWEN3_ASR_0_6B,
        QWEN3_ASR_1_7B,
        X_ASR_480MS_PUNCT,
        STREAMING_ZIPFORMER_ZH_EN,
    )

    fun experimentalSpecs(): List<LocalAsrModelSpec> = listOf(
        SENSEVOICE_QNN_30S,
    )

    fun allSpecs(): List<LocalAsrModelSpec> =
        recommendedSpecs() + bundledSpecs() + advancedSpecs() + experimentalSpecs()

    fun modelsDir(context: Context): File = File(context.noBackupFilesDir, "asr-models").apply { mkdirs() }

    fun fileFor(context: Context, relativePath: String): File = File(modelsDir(context), relativePath)

    /**
     * 将内置在 APK `assets/models/` 中的极轻量模型（GTCRN 0.5MB、Pyannote 1.5MB）一次性原子释放到私有目录，
     * 避免新用户首次安装还要手动下载小组件。
     */
    fun ensureBundledExtracted(context: Context, spec: LocalAsrModelSpec) {
        if (!spec.bundled) return
        for (entry in spec.files) {
            val assetPath = entry.bundledAssetPath ?: continue
            val dest = fileFor(context, entry.relativePath)
            if (dest.exists() && dest.length() >= entry.minBytes) continue
            runCatching {
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, "${dest.name}.${Thread.currentThread().id}.asset.tmp")
                context.assets.open(assetPath).use { ins ->
                    FileOutputStream(tmp).use { out -> ins.copyTo(out, 32 * 1024) }
                }
                if (tmp.length() >= entry.minBytes) {
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                } else {
                    tmp.delete()
                }
            }
        }
    }

    fun ensureAllBundledExtracted(context: Context) {
        for (spec in bundledSpecs()) {
            ensureBundledExtracted(context, spec)
        }
    }

    fun isInstalled(context: Context, spec: LocalAsrModelSpec): Boolean {
        if (spec.files.isEmpty()) return false
        val readyOnDisk = spec.files.all { entry ->
            val f = fileFor(context, entry.relativePath)
            f.exists() && f.length() >= entry.minBytes
        }
        if (readyOnDisk) return true
        if (spec.bundled) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                ensureBundledExtracted(context, spec)
                return spec.files.all { entry ->
                    val f = fileFor(context, entry.relativePath)
                    f.exists() && f.length() >= entry.minBytes
                }
            }
            // 主线程 UI 渲染时避免同步文件拷贝阻塞帧率，由后台初始化异步释放
            return spec.files.all { !it.bundledAssetPath.isNullOrBlank() }
        }
        return false
    }
}
