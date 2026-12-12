package com.daytalk.app.llm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * 100% 全本地 LLM 独立进程（android:process=":local_llm"）：
 * 承载原生 llama.cpp (GGUF + GBNF) 运行 Qwen3-4B / Qwen3-1.7B。
 * 修复了原先写死 contextSize = 2048 导致截断 Qwen3 尾模板的 Bug，并支持主动取消硬回收内存。
 */
class LocalLlmService : Service() {

    private val workerThread = HandlerThread("daytalk-local-llm-worker").apply { start() }
    private val workerHandler by lazy { Handler(workerThread.looper) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeModelPath: String? = null
    private var activeContextSize: Int = 0
    private var activeEngine: LlamaCppLocalEngine? = null

    private val incomingHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_HEALTH_PING -> {
                resetIdleTeardown()
                val reply = Message.obtain(null, MSG_HEALTH_PONG).apply {
                    data.putInt("pid", Process.myPid())
                    data.putString("engine", "llama.cpp-gguf-gbnf")
                }
                runCatching { msg.replyTo?.send(reply) }
                true
            }

            MSG_GENERATE -> {
                resetIdleTeardown()
                val reqData = Bundle(msg.data)
                val replyTo = msg.replyTo
                workerHandler.post {
                    handleGenerate(reqData, replyTo)
                }
                true
            }

            MSG_CANCEL_ALL -> {
                workerHandler.removeCallbacksAndMessages(null)
                stopSelf()
                true
            }

            else -> false
        }
    }

    private val messenger = Messenger(incomingHandler)
    private val idleTeardown = Runnable { stopSelf() }

    private fun handleGenerate(reqData: Bundle, replyTo: Messenger?) {
        val reqId = reqData.getLong("requestId", -1L)
        val modelPath = reqData.getString("modelPath").orEmpty()
        val systemPrompt = reqData.getString("systemPrompt").orEmpty()
        val userPrompt = reqData.getString("userPrompt").orEmpty()
        val gbnfGrammar = reqData.getString("gbnfGrammar")
        val enableThinking = reqData.getBoolean("enableThinking", false)
        val maxTokens = reqData.getInt("maxTokens", 512)
        val contextSize = reqData.getInt("contextSize", 4096).coerceIn(2048, 8192)
        val temperature = reqData.getFloat("temperature", 0.2f)

        val out = Bundle().apply { putLong("requestId", reqId) }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DayTalk:LocalLlmTask")?.apply {
                setReferenceCounted(false)
                acquire(300_000L)
            }
        }.getOrNull()
        try {
            val file = File(modelPath)
            if (!file.exists()) {
                out.putBoolean("ok", false)
                out.putString("error", "MODEL_NOT_INSTALLED")
            } else {
                if (activeModelPath != modelPath || activeContextSize != contextSize || activeEngine == null) {
                    activeEngine?.release()
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(4, 6)
                    activeEngine = LlamaCppLocalEngine(
                        modelFile = file,
                        contextSize = contextSize,
                        threads = threads,
                    )
                    activeModelPath = modelPath
                    activeContextSize = contextSize
                }
                val resp = runBlocking {
                    activeEngine!!.generate(
                        LocalLlmRequest(
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            gbnfGrammar = gbnfGrammar,
                            enableThinking = enableThinking,
                            maxTokens = maxTokens,
                            contextSize = contextSize,
                            temperature = temperature,
                        ),
                    )
                }
                out.putBoolean("ok", true)
                out.putString("text", resp.text)
                out.putLong("elapsedMs", resp.elapsedMs)
                out.putString("backend", resp.backendName)
            }
        } catch (t: Throwable) {
            out.putBoolean("ok", false)
            out.putString("error", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }

        mainHandler.post { resetIdleTeardown() }
        val reply = Message.obtain(null, MSG_GENERATE_RESULT).apply { data = out }
        runCatching { replyTo?.send(reply) }
    }

    override fun onBind(intent: Intent?): IBinder {
        resetIdleTeardown()
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.postDelayed(idleTeardown, IDLE_TEARDOWN_MS)
        return false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        incomingHandler.removeCallbacksAndMessages(null)
        runCatching { activeEngine?.release() }
        activeEngine = null
        activeModelPath = null
        activeContextSize = 0
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }

    private fun resetIdleTeardown() {
        mainHandler.removeCallbacks(idleTeardown)
        mainHandler.postDelayed(idleTeardown, IDLE_TEARDOWN_MS)
    }

    companion object {
        const val MSG_HEALTH_PING = 1
        const val MSG_HEALTH_PONG = 2
        const val MSG_GENERATE = 3
        const val MSG_GENERATE_RESULT = 4
        const val MSG_CANCEL_ALL = 5
        const val IDLE_TEARDOWN_MS = 60_000L
    }
}
