package com.daytalk.app.asr

import android.content.Context
import java.io.File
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
        var cursor = 0
        var prevHardCut = false

        while (cursor < total) {
            val remaining = total - cursor
            if (remaining <= LIMIT_SAMPLES) {
                out.add(ChunkSpan(cursor, total, hasOverlapWithPrev = prevHardCut))
                break
            }

            // 1) 在 [cursor+15s .. cursor+20s] 找最后一个 ≥200ms 停顿
            val backStart = cursor + (TARGET_SAMPLES - BACK_WINDOW_SAMPLES)
            val targetEnd = cursor + TARGET_SAMPLES
            val backPause = findLastPauseMid(pcm, backStart, targetEnd)
            if (backPause != null) {
                out.add(ChunkSpan(cursor, backPause, hasOverlapWithPrev = prevHardCut))
                cursor = backPause
                prevHardCut = false
                continue
            }

            // 2) 在 [cursor+20s .. cursor+28s] 找第一个 ≥200ms 停顿
            val limitEnd = cursor + LIMIT_SAMPLES
            val fwdPause = findFirstPauseMid(pcm, targetEnd, limitEnd)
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

    private fun findLastPauseMid(pcm: ShortArray, from: Int, to: Int): Int? {
        var runStart = -1
        var runFrames = 0
        var bestMid: Int? = null
        var pos = from
        while (pos + FRAME_SAMPLES <= to) {
            if (frameRms(pcm, pos) < PAUSE_RMS_THRESHOLD) {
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

    private fun findFirstPauseMid(pcm: ShortArray, from: Int, to: Int): Int? {
        var runStart = -1
        var runFrames = 0
        var pos = from
        while (pos + FRAME_SAMPLES <= to) {
            if (frameRms(pcm, pos) < PAUSE_RMS_THRESHOLD) {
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
data class ModelFileEntry(
    val relativePath: String,
    val primaryUrl: String,
    val mirrorUrl: String,
    val minBytes: Long,
)

data class LocalAsrModelSpec(
    val id: String,
    val displayName: String,
    val roleLabel: String,
    val dirName: String,
    val approxSizeLabel: String,
    val licenseLabel: String,
    val downloadable: Boolean = true,
    val files: List<ModelFileEntry> = emptyList(),
)

object LocalAsrModelCatalog {
    private const val ZF_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main"
    private const val ZF_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main"
    private const val SV_HF = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"
    private const val SV_MIRROR = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"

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
        downloadable = false,
        files = listOf(
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/tokens.txt",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 10_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/joiner.int8.onnx",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/decoder.onnx",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 5_000_000L,
            ),
            ModelFileEntry(
                relativePath = "x-asr-480ms-punct/encoder.int8.onnx",
                primaryUrl = "",
                mirrorUrl = "",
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
                mirrorUrl = "$ZF_MIRROR/tokens.txt",
                minBytes = 10_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/joiner-epoch-99-avg-1.int8.onnx",
                primaryUrl = "$ZF_HF/joiner-epoch-99-avg-1.int8.onnx",
                mirrorUrl = "$ZF_MIRROR/joiner-epoch-99-avg-1.int8.onnx",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/decoder-epoch-99-avg-1.onnx",
                primaryUrl = "$ZF_HF/decoder-epoch-99-avg-1.onnx",
                mirrorUrl = "$ZF_MIRROR/decoder-epoch-99-avg-1.onnx",
                minBytes = 5_000_000L,
            ),
            ModelFileEntry(
                relativePath = "streaming-zipformer-zh-en/encoder-epoch-99-avg-1.int8.onnx",
                primaryUrl = "$ZF_HF/encoder-epoch-99-avg-1.int8.onnx",
                mirrorUrl = "$ZF_MIRROR/encoder-epoch-99-avg-1.int8.onnx",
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
        downloadable = false,
        files = listOf(
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/vocab.json",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 1_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/merges.txt",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 500_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/tokenizer/tokenizer_config.json",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 2_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/conv_frontend.onnx",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 20_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/encoder.int8.onnx",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 100_000_000L,
            ),
            ModelFileEntry(
                relativePath = "qwen3-asr-0.6b/decoder.int8.onnx",
                primaryUrl = "",
                mirrorUrl = "",
                minBytes = 500_000_000L,
            ),
        ),
    )

    /**
     * 引擎 B（轻量备选）：SenseVoice-Small int8（MIT / Apache-2.0，适合 8GB/小存储机型）。
     */
    val SENSEVOICE_CPU = LocalAsrModelSpec(
        id = "sensevoice-cpu-int8",
        displayName = "SenseVoice 轻量转写 (备选)",
        roleLabel = "引擎 B 轻量档 · 小内存机型自动回退",
        dirName = "sensevoice-cpu",
        approxSizeLabel = "229 MB",
        licenseLabel = "MIT / Apache-2.0",
        downloadable = true,
        files = listOf(
            ModelFileEntry(
                relativePath = "sensevoice-cpu/tokens.txt",
                primaryUrl = "$SV_HF/tokens.txt",
                mirrorUrl = "$SV_MIRROR/tokens.txt",
                minBytes = 50_000L,
            ),
            ModelFileEntry(
                relativePath = "sensevoice-cpu/model.int8.onnx",
                primaryUrl = "$SV_HF/model.int8.onnx",
                mirrorUrl = "$SV_MIRROR/model.int8.onnx",
                minBytes = 100_000_000L,
            ),
        ),
    )

    fun resolveStreamingSpec(context: Context): LocalAsrModelSpec? = when {
        isInstalled(context, X_ASR_480MS_PUNCT) -> X_ASR_480MS_PUNCT
        isInstalled(context, STREAMING_ZIPFORMER_ZH_EN) -> STREAMING_ZIPFORMER_ZH_EN
        else -> null
    }

    fun resolveOfflineSpec(context: Context): LocalAsrModelSpec? = when {
        isInstalled(context, QWEN3_ASR_0_6B) -> QWEN3_ASR_0_6B
        isInstalled(context, SENSEVOICE_CPU) -> SENSEVOICE_CPU
        else -> null
    }

    fun activeDualSpecs(): List<LocalAsrModelSpec> = listOf(X_ASR_480MS_PUNCT, QWEN3_ASR_0_6B)

    fun allSpecs(): List<LocalAsrModelSpec> = listOf(X_ASR_480MS_PUNCT, QWEN3_ASR_0_6B, SENSEVOICE_CPU)

    fun modelsDir(context: Context): File = File(context.noBackupFilesDir, "asr-models").apply { mkdirs() }

    fun fileFor(context: Context, relativePath: String): File = File(modelsDir(context), relativePath)

    fun isInstalled(context: Context, spec: LocalAsrModelSpec): Boolean {
        if (spec.files.isEmpty()) return false
        return spec.files.all { entry ->
            val f = fileFor(context, entry.relativePath)
            f.exists() && f.length() >= entry.minBytes
        }
    }
}
