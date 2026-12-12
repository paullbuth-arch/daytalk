package com.daytalk.app.asr

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import com.daytalk.app.core.AsrDailyProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 端侧 ASR + GTCRN 降噪 + Pyannote 多人说话人分离 + CAM++ 声纹独立隔离进程（android:process=":local_asr"）：
 * - 空闲 60 秒后自毁并调用 Process.killProcess 归还 100% 原生堆内存；
 * - 统一承载 SenseVoice-NPU(QNN HTP) / Fun-ASR-Nano / Qwen3-ASR(0.6B/1.7B) / SenseVoice-CPU、
 *   GTCRN 远场降噪、Pyannote 3.0 说话人分离与 CAM++ 声纹提取。
 */
class LocalAsrService : Service() {

    private val workerThread = HandlerThread("daytalk-local-asr-worker").apply { start() }
    private val workerHandler by lazy { Handler(workerThread.looper) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var senseVoiceEngine: SenseVoiceOfflineEngine? = null
    private var voiceprintExtractor: CamPlusVoiceprintExtractor? = null
    private var speakerDiarizer: PyannoteSpeakerDiarizer? = null

    private val incomingHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_PROBE_CAPABILITIES -> {
                resetIdleTeardown()
                val reply = Message.obtain(null, MSG_PROBE_RESULT).apply {
                    data.putString("socModel", normalizedSocModel())
                    data.putString("htpArch", htpArchForSoc(normalizedSocModel()))
                    data.putBoolean("hasCdsprpc", hasSystemLib("libcdsprpc.so"))
                    data.putBoolean("hasQnnRuntime", LocalAsrModelCatalog.hasQnnRuntimeLibs(this@LocalAsrService))
                    data.putBoolean(
                        "qnnModelInstalled",
                        LocalAsrModelCatalog.isInstalled(this@LocalAsrService, LocalAsrModelCatalog.SENSEVOICE_QNN_30S),
                    )
                    data.putBoolean(
                        "gtcrnInstalled",
                        LocalAsrModelCatalog.isInstalled(this@LocalAsrService, LocalAsrModelCatalog.GTCRN_DENOISER),
                    )
                    data.putBoolean(
                        "pyannoteInstalled",
                        LocalAsrModelCatalog.isInstalled(this@LocalAsrService, LocalAsrModelCatalog.PYANNOTE_SEG_3_0),
                    )
                    data.putInt("pid", Process.myPid())
                    data.putBoolean(
                        "senseVoiceInstalled",
                        LocalAsrModelCatalog.resolveOfflineSpec(this@LocalAsrService) != null,
                    )
                    data.putBoolean(
                        "voiceprintInstalled",
                        LocalAsrModelCatalog.isInstalled(this@LocalAsrService, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT),
                    )
                    data.putString(
                        "offlineEngineName",
                        LocalAsrModelCatalog.resolveOfflineSpec(this@LocalAsrService)?.displayName ?: "未安装",
                    )
                }
                runCatching { msg.replyTo?.send(reply) }
                true
            }

            MSG_TRANSCRIBE_CHUNK -> {
                resetIdleTeardown()
                val chunkId = msg.data.getLong("chunkId", -1L)
                val filePath = msg.data.getString("filePath").orEmpty()
                val hotwordsCsv = msg.data.getString("hotwordsCsv").orEmpty()
                val languageCode = msg.data.getString("languageCode") ?: "auto"
                val dailyProfileName = msg.data.getString("dailyProfile") ?: AsrDailyProfile.ECO_NPU.name
                val dailyProfile = runCatching { AsrDailyProfile.valueOf(dailyProfileName) }
                    .getOrDefault(AsrDailyProfile.ECO_NPU)
                val preferQnnNpu = msg.data.getBoolean("preferQnnNpu", true)
                val gtcrnDenoiseEnabled = msg.data.getBoolean("gtcrnDenoiseEnabled", true)
                val forceRefineTier = msg.data.getBoolean("forceRefineTier", false)
                val replyTo = msg.replyTo
                workerHandler.post {
                    handleTranscribeChunk(
                        chunkId = chunkId,
                        filePath = filePath,
                        hotwordsCsv = hotwordsCsv,
                        languageCode = languageCode,
                        dailyProfile = dailyProfile,
                        preferQnnNpu = preferQnnNpu,
                        gtcrnDenoiseEnabled = gtcrnDenoiseEnabled,
                        forceRefineTier = forceRefineTier,
                        replyTo = replyTo,
                    )
                }
                true
            }

            MSG_EXTRACT_VOICEPRINT -> {
                resetIdleTeardown()
                val reqId = msg.data.getLong("reqId", -1L)
                val filePath = msg.data.getString("filePath").orEmpty()
                val startOffsetMs = msg.data.getLong("startOffsetMs", 0L)
                val endOffsetMs = msg.data.getLong("endOffsetMs", Long.MAX_VALUE)
                val replyTo = msg.replyTo
                workerHandler.post {
                    handleExtractVoiceprint(reqId, filePath, startOffsetMs, endOffsetMs, replyTo)
                }
                true
            }

            MSG_DIARIZE_CHUNK -> {
                resetIdleTeardown()
                val reqId = msg.data.getLong("reqId", -1L)
                val filePath = msg.data.getString("filePath").orEmpty()
                val replyTo = msg.replyTo
                workerHandler.post {
                    handleDiarizeChunk(reqId, filePath, replyTo)
                }
                true
            }

            else -> false
        }
    }

    private val messenger = Messenger(incomingHandler)
    private val idleTeardownRunnable = Runnable { stopSelf() }

    private fun handleTranscribeChunk(
        chunkId: Long,
        filePath: String,
        hotwordsCsv: String,
        languageCode: String,
        dailyProfile: AsrDailyProfile,
        preferQnnNpu: Boolean,
        gtcrnDenoiseEnabled: Boolean,
        forceRefineTier: Boolean,
        replyTo: Messenger?,
    ) {
        val bundle = Bundle().apply { putLong("chunkId", chunkId) }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DayTalk:LocalAsrChunk")?.apply {
                setReferenceCounted(false)
                acquire(240_000L)
            }
        }.getOrNull()
        try {
            val file = File(filePath)
            if (!file.exists()) {
                bundle.putBoolean("ok", false)
                bundle.putString("error", "FILE_MISSING")
            } else {
                val engine = senseVoiceEngine ?: SenseVoiceOfflineEngine(this).also { senseVoiceEngine = it }
                if (!engine.isModelAvailable(dailyProfile, preferQnnNpu) &&
                    LocalAsrModelCatalog.resolveLocalRefineSpec(this) == null
                ) {
                    bundle.putBoolean("ok", false)
                    bundle.putString("error", "MODEL_NOT_INSTALLED")
                } else {
                    val res = engine.transcribeAudioFile(
                        file = file,
                        hotwordsCsv = hotwordsCsv,
                        languageCode = languageCode,
                        dailyProfile = dailyProfile,
                        preferQnnNpu = preferQnnNpu,
                        gtcrnDenoiseEnabled = gtcrnDenoiseEnabled,
                        forceRefineTier = forceRefineTier,
                    )
                    val arr = JSONArray()
                    for (seg in res.segments) {
                        arr.put(
                            JSONObject().apply {
                                put("startOffsetMs", seg.startOffsetMs)
                                put("endOffsetMs", seg.endOffsetMs)
                                put("text", seg.text)
                                put("lang", seg.lang)
                                put("emotion", seg.emotion)
                            },
                        )
                    }
                    bundle.putBoolean("ok", true)
                    bundle.putString("segmentsJson", arr.toString())
                    bundle.putLong("audioDurationMs", res.audioDurationMs)
                    bundle.putLong("elapsedMs", res.elapsedMs)
                    bundle.putFloat("rtf", res.rtf)
                    bundle.putString("engineName", res.engineName)
                    bundle.putBoolean("npuActive", res.npuActive)
                    bundle.putBoolean("denoised", res.denoised)
                }
            }
        } catch (t: Throwable) {
            bundle.putBoolean("ok", false)
            bundle.putString("error", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }

        mainHandler.post { resetIdleTeardown() }
        val reply = Message.obtain(null, MSG_TRANSCRIBE_RESULT).apply { data = bundle }
        runCatching { replyTo?.send(reply) }
    }

    private fun handleExtractVoiceprint(
        reqId: Long,
        filePath: String,
        startOffsetMs: Long,
        endOffsetMs: Long,
        replyTo: Messenger?,
    ) {
        val bundle = Bundle().apply { putLong("reqId", reqId) }
        try {
            val file = File(filePath)
            if (!file.exists()) {
                bundle.putBoolean("ok", false)
                bundle.putString("error", "FILE_MISSING")
            } else {
                val ext = voiceprintExtractor ?: CamPlusVoiceprintExtractor(this).also { voiceprintExtractor = it }
                if (!ext.isModelAvailable()) {
                    bundle.putBoolean("ok", false)
                    bundle.putString("error", "VOICEPRINT_MODEL_NOT_INSTALLED")
                } else {
                    val vec = ext.extractFromAudioFile(file, startOffsetMs, endOffsetMs)
                    if (vec == null || vec.isEmpty()) {
                        bundle.putBoolean("ok", false)
                        bundle.putString("error", "SPEECH_TOO_SHORT")
                    } else {
                        bundle.putBoolean("ok", true)
                        bundle.putByteArray("embedding", VoiceprintMatcher.encodeEmbedding(vec))
                    }
                }
            }
        } catch (t: Throwable) {
            bundle.putBoolean("ok", false)
            bundle.putString("error", t.message ?: t.javaClass.simpleName)
        }
        mainHandler.post { resetIdleTeardown() }
        val reply = Message.obtain(null, MSG_EXTRACT_VOICEPRINT_RESULT).apply { data = bundle }
        runCatching { replyTo?.send(reply) }
    }

    private fun handleDiarizeChunk(
        reqId: Long,
        filePath: String,
        replyTo: Messenger?,
    ) {
        val bundle = Bundle().apply { putLong("reqId", reqId) }
        try {
            val file = File(filePath)
            if (!file.exists()) {
                bundle.putBoolean("ok", false)
                bundle.putString("error", "FILE_MISSING")
            } else {
                val ext = voiceprintExtractor ?: CamPlusVoiceprintExtractor(this).also { voiceprintExtractor = it }
                val diarizer = speakerDiarizer ?: PyannoteSpeakerDiarizer(this, ext).also { speakerDiarizer = it }
                if (!diarizer.isModelAvailable()) {
                    bundle.putBoolean("ok", false)
                    bundle.putString("error", "DIARIZATION_MODEL_NOT_INSTALLED")
                } else {
                    val res = diarizer.diarizeAudioFile(file)
                    if (res == null) {
                        bundle.putBoolean("ok", false)
                        bundle.putString("error", "DIARIZATION_FAILED")
                    } else {
                        val turnsArr = JSONArray()
                        for (t in res.turns) {
                            turnsArr.put(
                                JSONObject().apply {
                                    put("startMs", t.startMs)
                                    put("endMs", t.endMs)
                                    put("clusterId", t.clusterId)
                                },
                            )
                        }
                        val embBundle = Bundle()
                        for ((cid, bytes) in res.clusterEmbeddings) {
                            embBundle.putByteArray(cid.toString(), bytes)
                        }
                        bundle.putBoolean("ok", true)
                        bundle.putBoolean("multiSpeaker", res.multiSpeaker)
                        bundle.putString("turnsJson", turnsArr.toString())
                        bundle.putBundle("clusterEmbeddings", embBundle)
                    }
                }
            }
        } catch (t: Throwable) {
            bundle.putBoolean("ok", false)
            bundle.putString("error", t.message ?: t.javaClass.simpleName)
        }
        mainHandler.post { resetIdleTeardown() }
        val reply = Message.obtain(null, MSG_DIARIZE_RESULT).apply { data = bundle }
        runCatching { replyTo?.send(reply) }
    }

    override fun onBind(intent: Intent?): IBinder {
        resetIdleTeardown()
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.postDelayed(idleTeardownRunnable, IDLE_TEARDOWN_MS)
        return false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        incomingHandler.removeCallbacksAndMessages(null)
        runCatching { senseVoiceEngine?.release() }
        senseVoiceEngine = null
        runCatching { speakerDiarizer?.release() }
        speakerDiarizer = null
        runCatching { voiceprintExtractor?.release() }
        voiceprintExtractor = null
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }

    private fun resetIdleTeardown() {
        mainHandler.removeCallbacks(idleTeardownRunnable)
        mainHandler.postDelayed(idleTeardownRunnable, IDLE_TEARDOWN_MS)
    }

    companion object {
        const val MSG_PROBE_CAPABILITIES = 1
        const val MSG_PROBE_RESULT = 2
        const val MSG_TRANSCRIBE_CHUNK = 3
        const val MSG_TRANSCRIBE_RESULT = 4
        const val MSG_EXTRACT_VOICEPRINT = 5
        const val MSG_EXTRACT_VOICEPRINT_RESULT = 6
        const val MSG_DIARIZE_CHUNK = 7
        const val MSG_DIARIZE_RESULT = 8
        const val IDLE_TEARDOWN_MS = 60_000L

        fun normalizedSocModel(): String {
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MODEL.orEmpty()
            } else {
                Build.HARDWARE.orEmpty()
            }
            val match = Regex("^(SM\\d{4})", RegexOption.IGNORE_CASE).find(raw.trim())
            return match?.groupValues?.get(1)?.uppercase() ?: raw.trim().ifEmpty { "UNKNOWN" }
        }

        fun htpArchForSoc(soc: String): String = when (soc.uppercase()) {
            "SM8450", "SM8475" -> "HTP_V69"
            "SM8550" -> "HTP_V73"
            "SM8650" -> "HTP_V75"
            "SM8750" -> "HTP_V79 (骁龙 8 Elite / 真我 GT8)"
            "SM8850" -> "HTP_V81"
            else -> "CPU_ONLY"
        }

        fun hasSystemLib(libName: String): Boolean {
            val dirs = listOf("/vendor/lib64", "/system/vendor/lib64", "/system/lib64")
            return dirs.any { File(it, libName).exists() }
        }
    }
}
