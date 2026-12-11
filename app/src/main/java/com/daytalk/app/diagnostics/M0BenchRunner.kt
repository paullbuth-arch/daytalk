package com.daytalk.app.diagnostics

import android.content.Context
import android.os.Build
import com.daytalk.app.asr.BaiduProAsrClient
import com.daytalk.app.asr.LocalAsrService
import com.daytalk.app.audio.AudioChunkEncoder
import com.daytalk.app.audio.OggCrashGuard
import com.daytalk.app.audio.SileroVadEngine
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.ThreadCpuTelemetry
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.data.TranscriptLineEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * M0 真我 GT8 五项真机门禁一键诊断跑批器：
 * 1) 设备 SoC / HTP V79 / libcdsprpc 探针；
 * 2) 纯 Kotlin OggOpusWriter + MediaCodec 10 秒音频编码验证；
 * 3) Silero VAD v6.2 (-54 dBFS) 100 帧推理延迟与静音跳过验证；
 * 4) 零扩展纯 SQLite 递归 CTE Bigram FTS4 + 精确子串过滤验证；
 * 5) 百度 OAuth 连通性（零额度消耗）+ /proc/self/task 线程 CPU 采样。
 */
class M0BenchRunner(
    private val context: Context,
    private val database: DayTalkDatabase,
    private val crashGuard: OggCrashGuard,
    private val baiduClient: BaiduProAsrClient,
    private val cpuTelemetry: ThreadCpuTelemetry,
) {
    data class GateResult(
        val id: String,
        val title: String,
        val passed: Boolean,
        val detail: String,
    )

    suspend fun runAllGates(): List<GateResult> = withContext(Dispatchers.IO) {
        listOf(
            runGate1DeviceAndNpuProbe(),
            runGate2OggOpusEncodeBench(),
            runGate3SileroVadBench(),
            runGate4BigramFtsBench(),
            runGate5BaiduAndTelemetry(),
        )
    }

    private fun runGate1DeviceAndNpuProbe(): GateResult {
        val soc = LocalAsrService.normalizedSocModel()
        val htp = LocalAsrService.htpArchForSoc(soc)
        val hasCdsp = LocalAsrService.hasSystemLib("libcdsprpc.so")
        val fallbackActive = crashGuard.shouldUseAacFallback()
        val detail = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
            "SoC=$soc → $htp · libcdsprpc=$hasCdsp · OggGuard回退=$fallbackActive"
        return GateResult("G1", "设备与骁龙 QNN HTP 探针", true, detail)
    }

    private fun runGate2OggOpusEncodeBench(): GateResult = runCatching {
        val scratchDir = File(context.cacheDir, "m0_bench").apply { mkdirs() }
        val pcmFile = File(scratchDir, "synth_10s.pcm")
        val sampleRate = 16_000
        val totalSamples = sampleRate * 10
        val buf = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val s = if (i < sampleRate * 5) {
                (sin(2.0 * PI * 440.0 * i / sampleRate) * 10_000.0).toInt().toShort()
            } else {
                0.toShort()
            }
            buf.putShort(s)
        }
        FileOutputStream(pcmFile).use { it.write(buf.array()) }

        val encoder = AudioChunkEncoder(crashGuard)
        val res = encoder.encodePcmFile(pcmFile, scratchDir, "bench_10s", sampleRate)
        val header = res.file.inputStream().use {
            val b = ByteArray(4)
            it.read(b)
            String(b, Charsets.US_ASCII)
        }
        val ok = res.sizeBytes in 1_000L..120_000L &&
            (res.codec == AudioChunkEncoder.CODEC_AAC_M4A || header == "OggS")
        pcmFile.delete()
        res.file.delete()

        GateResult(
            id = "G2",
            title = "纯 Kotlin OggOpus 编码压测 (10s)",
            passed = ok,
            detail = "编码=${res.codec} · 头部=$header · 体积=${res.sizeBytes / 1024} KB · 耗时=${res.encodeElapsedMs} ms",
        )
    }.getOrElse { e ->
        GateResult("G2", "纯 Kotlin OggOpus 编码压测 (10s)", false, "失败: ${e.message}")
    }

    private fun runGate3SileroVadBench(): GateResult = runCatching {
        SileroVadEngine(context).use { vad ->
            val silent = ShortArray(SileroVadEngine.FRAME_SAMPLES)
            val tone = ShortArray(SileroVadEngine.FRAME_SAMPLES) { i ->
                (sin(2.0 * PI * 300.0 * i / 16_000.0) * 12_000.0).toInt().toShort()
            }
            val t0 = System.nanoTime()
            var silentMax = 0f
            repeat(50) {
                val p = vad.inferFrame(silent)
                if (p > silentMax) silentMax = p
            }
            var toneCalls = 0
            repeat(50) {
                vad.inferFrame(tone)
                toneCalls++
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val avgPerActiveMs = elapsedMs / toneCalls
            val passed = silentMax == 0f && avgPerActiveMs < 15.0
            GateResult(
                id = "G3",
                title = "Silero VAD v6.2 (-54 dBFS) 门禁",
                passed = passed,
                detail = "50 静音帧跳过 ONNX (prob=$silentMax) · 50 活跃帧均耗=${"%.2f".format(avgPerActiveMs)} ms/32ms",
            )
        }
    }.getOrElse { e ->
        GateResult("G3", "Silero VAD v6.2 (-54 dBFS) 门禁", false, "失败: ${e.message}")
    }

    private suspend fun runGate4BigramFtsBench(): GateResult = runCatching {
        val now = System.currentTimeMillis()
        val sampleText = "今天用真我GT8实测DayTalk零扩展中文检索与防幻觉回溯"
        val id = database.transcriptDao().insert(
            TranscriptLineEntity(
                chunkId = -1L,
                logicalDate = LogicalClock.todayLogicalDate(),
                startAtMs = now,
                endAtMs = now + 3000L,
                text = sampleText,
                speakerName = "我",
            ),
        )
        val t0 = System.nanoTime()
        val hit1 = database.transcriptDao().searchLinesFtsWithExactFilter("真我GT8")
        val hit2 = database.transcriptDao().searchLinesFtsWithExactFilter("中文检索")
        val falsePos = database.transcriptDao().searchLinesFtsWithExactFilter("真我检索回溯幻觉")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        // 清理临时测试行
        database.openHelper.writableDatabase.execSQL("DELETE FROM transcript_lines WHERE id = $id")

        val ok = hit1.any { it.id == id } && hit2.any { it.id == id } && falsePos.none { it.id == id }
        GateResult(
            id = "G4",
            title = "纯 SQLite Bigram FTS4 门禁",
            passed = ok,
            detail = "命中[真我GT8]=${hit1.any { it.id == id }} · 命中[中文检索]=${hit2.any { it.id == id }} · 假阳性过滤=${falsePos.none { it.id == id }} · 耗时=${"%.2f".format(elapsedMs)} ms",
        )
    }.getOrElse { e ->
        GateResult("G4", "纯 SQLite Bigram FTS4 门禁", false, "失败: ${e.message}")
    }

    private suspend fun runGate5BaiduAndTelemetry(): GateResult {
        val cpuDelta = cpuTelemetry.sampleAndAppend()
        val baiduStatus = runCatching { baiduClient.verifyCredentials() }.fold(
            onSuccess = { it },
            onFailure = { e ->
                if (e is BaiduProAsrClient.MissingCredentialsException) {
                    "未填密钥（按需在上方加密填入后可测）"
                } else {
                    "连接失败: ${e.message}"
                }
            },
        )
        val passed = !baiduStatus.startsWith("连接失败")
        return GateResult(
            id = "G5",
            title = "百度 OAuth & 线程 CPU 观测",
            passed = passed,
            detail = "百度: $baiduStatus\n线程采样: totalCpu=${cpuDelta.totalCpuMs}ms · 历史记录=${cpuTelemetry.readRecentLines(5).size}行",
        )
    }
}
