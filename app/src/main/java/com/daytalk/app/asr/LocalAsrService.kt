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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 端侧 ASR 独立隔离进程（android:process=":local_asr"）：
 * - M0 能力：设备 SoC / HTP V79 探测 + 空闲 360 秒硬回收进程（归还 100% 原生堆）；
 * - M1 引擎 B：挂载 sherpa-onnx SenseVoice-Small (int8) 在独立后台线程串行解码并高精度转写 .ogg/.m4a，
 *   通过 Binder Messenger 将结果传回主进程落库（避免跨进程 Room WAL 冲突）。
 */
class LocalAsrService : Service() {

    private val workerThread = HandlerThread("daytalk-local-asr-worker").apply { start() }
    private val workerHandler by lazy { Handler(workerThread.looper) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var senseVoiceEngine: SenseVoiceOfflineEngine? = null

    private val incomingHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_PROBE_CAPABILITIES -> {
                resetIdleTeardown()
                val reply = Message.obtain(null, MSG_PROBE_RESULT).apply {
                    data.putString("socModel", normalizedSocModel())
                    data.putString("htpArch", htpArchForSoc(normalizedSocModel()))
                    data.putBoolean("hasCdsprpc", hasSystemLib("libcdsprpc.so"))
                    data.putInt("pid", Process.myPid())
                    data.putBoolean(
                        "senseVoiceInstalled",
                        LocalAsrModelCatalog.resolveOfflineSpec(this@LocalAsrService) != null,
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
                val replyTo = msg.replyTo
                workerHandler.post {
                    handleTranscribeChunk(chunkId, filePath, hotwordsCsv, replyTo)
                }
                true
            }

            else -> false
        }
    }

    private val messenger = Messenger(incomingHandler)
    private val idleTeardownRunnable = Runnable { stopSelf() }

    private fun handleTranscribeChunk(chunkId: Long, filePath: String, hotwordsCsv: String, replyTo: Messenger?) {
        val bundle = Bundle().apply { putLong("chunkId", chunkId) }
        // 仅在单段转写推理期间短暂持有 PARTIAL_WAKE_LOCK（最长 3 分钟兜底），防止息屏后 ColorOS/厂商墓碑冻结 :local_asr
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DayTalk:LocalAsrChunk")?.apply {
                setReferenceCounted(false)
                acquire(180_000L)
            }
        }.getOrNull()
        try {
            val file = File(filePath)
            if (!file.exists()) {
                bundle.putBoolean("ok", false)
                bundle.putString("error", "FILE_MISSING")
            } else {
                val engine = senseVoiceEngine ?: SenseVoiceOfflineEngine(this).also { senseVoiceEngine = it }
                if (!engine.isModelAvailable()) {
                    bundle.putBoolean("ok", false)
                    bundle.putString("error", "MODEL_NOT_INSTALLED")
                } else {
                    val res = engine.transcribeAudioFile(file, hotwordsCsv)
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
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
        // 独立进程退出时硬回收进程，彻底避免 ONNX / QNN JNI 原生堆滞留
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
        const val IDLE_TEARDOWN_MS = 60_000L // 转写完成后 60s 兜底硬回收进程，释放 100% 原生内存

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
