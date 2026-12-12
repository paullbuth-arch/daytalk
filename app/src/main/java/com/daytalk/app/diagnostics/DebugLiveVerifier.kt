package com.daytalk.app.diagnostics

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.daytalk.app.AppContainer
import com.daytalk.app.asr.LocalAsrModelCatalog
import com.daytalk.app.asr.LocalAsrService
import com.daytalk.app.audio.SileroVadEngine
import com.daytalk.app.core.AsrDailyProfile
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.llm.LocalLlmModelRegistry
import com.daytalk.app.llm.LocalLlmService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-only 真机全链路实测验证器（验证 QNN NPU、GTCRN、Fun-ASR-Nano、Qwen3-ASR-1.7B、Pyannote 3.0 与 Qwen3.5-9B 实测峰值内存）。
 */
object DebugLiveVerifier {
    private const val TAG = "DayTalkVerify"

    suspend fun runAll(context: Context, container: AppContainer, setTier9B: Boolean) = withContext(Dispatchers.IO) {
        Log.i(TAG, "=== START LIVE VERIFICATION ON GT8 ===")
        if (setTier9B) {
            container.preferences.setLocalModelTier(LocalModelTier.ULTRA_9B)
            container.preferences.setPreferQnnNpu(true)
            container.preferences.setAsrDailyProfile(AsrDailyProfile.ECO_NPU)
            container.preferences.setGtcrnDenoiseEnabled(true)
            container.preferences.setDiarizationEnabled(true)
            Log.i(TAG, "Updated preferences: tier=ULTRA_9B, preferQnnNpu=true, profile=ECO_NPU, gtcrn=true, diarize=true")
        }

        // 0) Verify Silero VAD (uses Maven libonnxruntime.so) coexists cleanly
        runCatching {
            SileroVadEngine(context).use { vad ->
                val p = vad.inferFrame(ShortArray(SileroVadEngine.FRAME_SAMPLES))
                Log.i(TAG, "[0/6] SileroVAD (libonnxruntime.so) OK: silentProb=$p")
            }
        }.onFailure { e ->
            Log.e(TAG, "[0/6] SileroVAD FAILED: ${e.message}", e)
        }

        val yueWav = File(LocalAsrModelCatalog.modelsDir(context), "funasr-nano-int8/test_wavs/dia_yue.wav")
        val farWav = File(LocalAsrModelCatalog.modelsDir(context), "funasr-nano-int8/test_wavs/far_3.wav")
        val testWav = if (yueWav.exists()) yueWav else farWav
        Log.i(TAG, "Test wav=${testWav.absolutePath} exists=${testWav.exists()} bytes=${testWav.length()}")

        verifyAsrService(context, testWav, if (farWav.exists()) farWav else testWav)
        verifyLlm9B(context)
        Log.i(TAG, "=== END LIVE VERIFICATION ON GT8 ===")
    }

    private suspend fun verifyAsrService(context: Context, yueWav: File, longWav: File) {
        val thread = HandlerThread("verify-asr-reply").apply { start() }
        val pending = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
        val seq = AtomicLong(900_000L)
        val probeDeferred = CompletableDeferred<Bundle>()
        val replyMessenger = Messenger(
            Handler(thread.looper) { msg ->
                when (msg.what) {
                    LocalAsrService.MSG_PROBE_RESULT -> {
                        probeDeferred.complete(Bundle(msg.data))
                        true
                    }
                    LocalAsrService.MSG_TRANSCRIBE_RESULT -> {
                        pending.remove(msg.data.getLong("chunkId", -1L))?.complete(Bundle(msg.data))
                        true
                    }
                    LocalAsrService.MSG_DIARIZE_RESULT -> {
                        pending.remove(msg.data.getLong("reqId", -1L))?.complete(Bundle(msg.data))
                        true
                    }
                    else -> false
                }
            },
        )
        val connected = CompletableDeferred<Messenger?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connected.complete(Messenger(service))
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        try {
            val bound = context.bindService(Intent(context, LocalAsrService::class.java), conn, Context.BIND_AUTO_CREATE)
            val remote = if (bound) withTimeoutOrNull(10_000L) { connected.await() } else null
            if (remote == null) {
                Log.e(TAG, "Failed to bind LocalAsrService")
                return
            }

            // Probe
            remote.send(Message.obtain(null, LocalAsrService.MSG_PROBE_CAPABILITIES).apply { replyTo = replyMessenger })
            val probe = withTimeoutOrNull(10_000L) { probeDeferred.await() }
            val asrPid = probe?.getInt("pid", -1) ?: -1
            Log.i(
                TAG,
                "[PROBE] pid=$asrPid soc=${probe?.getString("socModel")} htp=${probe?.getString("htpArch")} " +
                    "cdsprpc=${probe?.getBoolean("hasCdsprpc")} qnnRuntime=${probe?.getBoolean("hasQnnRuntime")} " +
                    "qnnModel=${probe?.getBoolean("qnnModelInstalled")} gtcrn=${probe?.getBoolean("gtcrnInstalled")} " +
                    "pyannote=${probe?.getBoolean("pyannoteInstalled")}",
            )

            suspend fun runTranscribe(
                label: String,
                wav: File,
                profile: AsrDailyProfile,
                preferNpu: Boolean,
                gtcrn: Boolean,
                forceRefine: Boolean,
                lang: String = "auto",
            ) {
                val id = seq.getAndIncrement()
                val def = CompletableDeferred<Bundle>()
                pending[id] = def
                val msg = Message.obtain(null, LocalAsrService.MSG_TRANSCRIBE_CHUNK).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putLong("chunkId", id)
                        putString("filePath", wav.absolutePath)
                        putString("hotwordsCsv", "")
                        putString("languageCode", lang)
                        putString("dailyProfile", profile.name)
                        putBoolean("preferQnnNpu", preferNpu)
                        putBoolean("gtcrnDenoiseEnabled", gtcrn)
                        putBoolean("forceRefineTier", forceRefine)
                    }
                }
                remote.send(msg)
                val res = withTimeoutOrNull(180_000L) { def.await() }
                if (res == null) {
                    Log.e(TAG, "[$label] TIMEOUT")
                    return
                }
                val ok = res.getBoolean("ok", false)
                Log.i(
                    TAG,
                    "[$label] ok=$ok engine=${res.getString("engineName")} npuActive=${res.getBoolean("npuActive")} " +
                        "denoised=${res.getBoolean("denoised")} durMs=${res.getLong("audioDurationMs")} " +
                        "elapsedMs=${res.getLong("elapsedMs")} rtf=${"%.3f".format(res.getFloat("rtf"))} " +
                        "err=${res.getString("error")} segs=${res.getString("segmentsJson")}",
                )
            }

            // 1) SenseVoice QNN NPU (cold: creates context binary) + GTCRN
            runTranscribe("1a-NPU-COLD+GTCRN", yueWav, AsrDailyProfile.ECO_NPU, preferNpu = true, gtcrn = true, forceRefine = false, lang = "yue")
            // 1b) SenseVoice QNN NPU (warm: cached / loaded)
            runTranscribe("1b-NPU-WARM+GTCRN", yueWav, AsrDailyProfile.ECO_NPU, preferNpu = true, gtcrn = true, forceRefine = false, lang = "yue")
            // 2) SenseVoice CPU toggle
            runTranscribe("2-CPU-TOGGLE+GTCRN", yueWav, AsrDailyProfile.ECO_NPU, preferNpu = false, gtcrn = true, forceRefine = false, lang = "yue")
            // 3) Fun-ASR-Nano (Cantonese dialect tier)
            runTranscribe("3-FUNASR-NANO-YUE", yueWav, AsrDailyProfile.DIALECT_FUNASR, preferNpu = false, gtcrn = true, forceRefine = false, lang = "yue")
            // 4) Qwen3-ASR-1.7B (local refine tier)
            runTranscribe("4-QWEN3-ASR-1.7B", yueWav, AsrDailyProfile.QUALITY_QWEN3, preferNpu = false, gtcrn = false, forceRefine = true, lang = "auto")

            // 5) Pyannote 3.0 + CAM++ diarization
            val dId = seq.getAndIncrement()
            val dDef = CompletableDeferred<Bundle>()
            pending[dId] = dDef
            remote.send(
                Message.obtain(null, LocalAsrService.MSG_DIARIZE_CHUNK).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putLong("reqId", dId)
                        putString("filePath", longWav.absolutePath)
                    }
                },
            )
            val dRes = withTimeoutOrNull(60_000L) { dDef.await() }
            Log.i(
                TAG,
                "[5-PYANNOTE] ok=${dRes?.getBoolean("ok")} multi=${dRes?.getBoolean("multiSpeaker")} " +
                    "turns=${dRes?.getString("turnsJson")} err=${dRes?.getString("error")}",
            )
            if (asrPid > 0) {
                Log.i(TAG, "[ASR-MEM] ${readProcMemorySummary(asrPid)}")
            }
        } finally {
            runCatching { context.unbindService(conn) }
            thread.quitSafely()
        }
    }

    private suspend fun verifyLlm9B(context: Context) {
        val modelFile = LocalLlmModelRegistry.fileForTier(context, LocalModelTier.ULTRA_9B)
        if (!modelFile.exists()) {
            Log.e(TAG, "[6-LLM-9B] model missing: ${modelFile.absolutePath}")
            return
        }
        val thread = HandlerThread("verify-llm-reply").apply { start() }
        val pingDef = CompletableDeferred<Bundle>()
        val genDef = CompletableDeferred<Bundle>()
        val replyMessenger = Messenger(
            Handler(thread.looper) { msg ->
                when (msg.what) {
                    LocalLlmService.MSG_HEALTH_PONG -> {
                        pingDef.complete(Bundle(msg.data))
                        true
                    }
                    LocalLlmService.MSG_GENERATE_RESULT -> {
                        genDef.complete(Bundle(msg.data))
                        true
                    }
                    else -> false
                }
            },
        )
        val connected = CompletableDeferred<Messenger?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connected.complete(Messenger(service))
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        try {
            val bound = context.bindService(Intent(context, LocalLlmService::class.java), conn, Context.BIND_AUTO_CREATE)
            val remote = if (bound) withTimeoutOrNull(10_000L) { connected.await() } else null
            if (remote == null) {
                Log.e(TAG, "[6-LLM-9B] Failed to bind LocalLlmService")
                return
            }
            remote.send(Message.obtain(null, LocalLlmService.MSG_HEALTH_PING).apply { replyTo = replyMessenger })
            val pong = withTimeoutOrNull(10_000L) { pingDef.await() }
            val llmPid = pong?.getInt("pid", -1) ?: -1
            Log.i(TAG, "[6-LLM-9B] Bound :local_llm pid=$llmPid file=${modelFile.name} sizeMB=${modelFile.length() / (1024 * 1024)}")

            val req = Message.obtain(null, LocalLlmService.MSG_GENERATE).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putLong("requestId", 999_001L)
                    putString("modelPath", modelFile.absolutePath)
                    putString("systemPrompt", "你是DayTalk本地生活记录助手，请用简短中文输出JSON。")
                    putString("userPrompt", "今天下午三点我答应张三周五前发完DayTalk架构文档。请用一行JSON输出{\"todo\":\"...\",\"owner\":\"...\"}。")
                    putBoolean("enableThinking", false)
                    putInt("maxTokens", 80)
                    putInt("contextSize", 4096)
                    putFloat("temperature", 0.2f)
                }
            }
            remote.send(req)
            val res = withTimeoutOrNull(240_000L) { genDef.await() }
            if (llmPid > 0) {
                Log.i(TAG, "[6-LLM-9B-MEM] ${readProcMemorySummary(llmPid)}")
            }
            Log.i(
                TAG,
                "[6-LLM-9B] ok=${res?.getBoolean("ok")} elapsedMs=${res?.getLong("elapsedMs")} " +
                    "backend=${res?.getString("backend")} err=${res?.getString("error")} text=${res?.getString("text")}",
            )
        } finally {
            runCatching { context.unbindService(conn) }
            thread.quitSafely()
        }
    }

    private fun readProcMemorySummary(pid: Int): String = runCatching {
        val lines = File("/proc/$pid/status").readLines()
        lines.filter {
            it.startsWith("VmHWM:") || it.startsWith("VmRSS:") || it.startsWith("RssAnon:") || it.startsWith("RssFile:")
        }.joinToString(" | ") { it.trim().replace(Regex("\\s+"), " ") }
    }.getOrElse { "read /proc/$pid/status failed: ${it.message}" }
}
