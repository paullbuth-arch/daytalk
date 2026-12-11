package com.daytalk.app.llm

import android.os.SystemClock
import java.io.File

/**
 * 纯 JVM 可测的 Qwen3 ChatML 提示词构造器：
 * - 当 enableThinking == false 时，按 Qwen3 官方模板预填充空的 `<think>\n\n</think>\n\n` 闭合头，
 *   确保模型生成的第 1 个 token 立即进入 GBNF 约束的 `{` JSON 根节点，零冗余思考、零语法冲突！
 */
object Qwen3PromptFormatter {
    fun formatChatMl(
        systemPrompt: String,
        userPrompt: String,
        enableThinking: Boolean = false,
    ): String {
        val effectiveUser = GbnfSchemas.applyQwen3ThinkingControl(userPrompt, enableThinking)
        val assistantPrefix = if (enableThinking) {
            "<|im_start|>assistant\n"
        } else {
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        }
        return buildString(systemPrompt.length + effectiveUser.length + 128) {
            append("<|im_start|>system\n")
            append(systemPrompt.trim())
            append("<|im_end|>\n")
            append("<|im_start|>user\n")
            append(effectiveUser.trim())
            append("<|im_end|>\n")
            append(assistantPrefix)
        }
    }
}

/**
 * 原生 llama.cpp JNI 桥接（仅在独立进程 `:local_llm` 内调用，加载 libdaytalk_llama.so）。
 * 输出通过 ByteArray (UTF-8) 跨 JNI 返回，彻底规避 Android ART NewStringUTF 对 Emoji/截断多字节的崩溃风险。
 */
object LlamaCppBridge {
    @Volatile private var loaded = false

    fun ensureLibraryLoaded(): Boolean {
        if (loaded) return true
        return synchronized(this) {
            if (loaded) {
                true
            } else {
                runCatching {
                    System.loadLibrary("daytalk_llama")
                    loaded = true
                    true
                }.getOrDefault(false)
            }
        }
    }

    external fun nativeLoadModel(modelPath: String, nCtx: Int, nThreads: Int): Long

    external fun nativeCompleteUtf8(
        handle: Long,
        prompt: String,
        gbnfGrammar: String?,
        maxTokens: Int,
        temperature: Float,
    ): ByteArray

    external fun nativeFreeModel(handle: Long)
}

/**
 * llama.cpp (GGUF + 原生 GBNF 强 JSON 约束) 实现类，运行在 `:local_llm` 独立进程中。
 */
class LlamaCppLocalEngine(
    private val modelFile: File,
    private val contextSize: Int = 4096,
    private val threads: Int = 6,
) : LocalLlmEngine {

    override val backendName: String = "llama.cpp-gguf-gbnf"

    @Volatile private var nativeHandle: Long = 0L

    override fun isModelReady(): Boolean = modelFile.exists() && modelFile.length() > 100L * 1024L * 1024L

    private fun ensureLoaded(): Long {
        if (nativeHandle != 0L) return nativeHandle
        require(isModelReady()) { "本地 GGUF 模型未就绪: ${modelFile.name}" }
        require(LlamaCppBridge.ensureLibraryLoaded()) { "无法加载原生推理库 libdaytalk_llama.so" }
        val handle = LlamaCppBridge.nativeLoadModel(modelFile.absolutePath, contextSize, threads)
        require(handle != 0L) { "llama.cpp 加载模型失败: ${modelFile.name}" }
        nativeHandle = handle
        return handle
    }

    override suspend fun generate(request: LocalLlmRequest): LocalLlmResponse {
        val t0 = SystemClock.elapsedRealtime()
        val handle = ensureLoaded()
        val prompt = Qwen3PromptFormatter.formatChatMl(
            systemPrompt = request.systemPrompt,
            userPrompt = request.userPrompt,
            enableThinking = request.enableThinking,
        )
        val rawBytes = LlamaCppBridge.nativeCompleteUtf8(
            handle = handle,
            prompt = prompt,
            gbnfGrammar = request.gbnfGrammar,
            maxTokens = request.maxTokens,
            temperature = request.temperature,
        )
        val text = rawBytes.toString(Charsets.UTF_8).trim()
        val elapsed = SystemClock.elapsedRealtime() - t0
        return LocalLlmResponse(
            text = text,
            promptTokens = prompt.length / 2,
            generatedTokens = (text.length / 2).coerceAtLeast(1),
            elapsedMs = elapsed,
            backendName = backendName,
        )
    }

    fun release() {
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            runCatching { LlamaCppBridge.nativeFreeModel(h) }
        }
    }
}
