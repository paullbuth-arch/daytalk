package com.daytalk.app.llm

import android.content.Context
import com.daytalk.app.core.LocalModelTier
import java.io.File

/**
 * 100% 本地大模型推理引擎统一抽象接口：
 * - 已敲板主力路线：llama.cpp (GGUF + 原生 GBNF 强 JSON 约束)；
 * - 预留可插拔后端：Qualcomm Genie (QNN HTP NPU) / MNN-LLM，未来切换零改业务层。
 */
interface LocalLlmEngine {
    val backendName: String

    fun isModelReady(): Boolean

    suspend fun generate(request: LocalLlmRequest): LocalLlmResponse
}

data class LocalLlmRequest(
    val systemPrompt: String,
    val userPrompt: String,
    val gbnfGrammar: String? = null,
    val enableThinking: Boolean = false,
    val maxTokens: Int = 512,
    val contextSize: Int = 4096,
    val temperature: Float = 0.2f,
)

data class LocalLlmResponse(
    val text: String,
    val promptTokens: Int,
    val generatedTokens: Int,
    val elapsedMs: Long,
    val backendName: String,
)

/**
 * 100% 本地 GGUF 模型目录与就绪度探针（noBackupFilesDir/llm-models）。
 */
object LocalLlmModelRegistry {
    const val FILE_QWEN3_4B = "qwen3-4b-instruct-q4_k_m.gguf"
    const val FILE_QWEN3_1_7B = "qwen3-1.7b-instruct-q4_k_m.gguf"
    const val FILE_BGE_ZH_INT8 = "bge-small-zh-v1.5-int8.onnx"

    const val URL_QWEN3_4B_HF = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf"
    const val URL_QWEN3_4B_MIRROR = "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf"
    const val URL_QWEN3_1_7B_HF = "https://huggingface.co/Qwen/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"
    const val URL_QWEN3_1_7B_MIRROR = "https://hf-mirror.com/Qwen/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"

    fun modelsDir(context: Context): File = File(context.noBackupFilesDir, "llm-models").apply { mkdirs() }

    fun fileForTier(context: Context, tier: LocalModelTier): File =
        File(modelsDir(context), if (tier == LocalModelTier.FLAGSHIP_4B) FILE_QWEN3_4B else FILE_QWEN3_1_7B)

    fun isTierInstalled(context: Context, tier: LocalModelTier): Boolean {
        val f = fileForTier(context, tier)
        return f.exists() && f.length() > 100L * 1024L * 1024L
    }

    /**
     * 若首选档位未装，自动回退到另一个已装档位（避免用户切档位后找不到本地模型）。
     */
    fun resolveInstalledModelFile(context: Context, preferredTier: LocalModelTier): File? {
        val primary = fileForTier(context, preferredTier)
        if (primary.exists() && primary.length() > 100L * 1024L * 1024L) return primary
        val fallbackTier = if (preferredTier == LocalModelTier.FLAGSHIP_4B) {
            LocalModelTier.LITE_1_7B
        } else {
            LocalModelTier.FLAGSHIP_4B
        }
        val fallback = fileForTier(context, fallbackTier)
        return if (fallback.exists() && fallback.length() > 100L * 1024L * 1024L) fallback else null
    }

    fun isBgeInstalled(context: Context): Boolean {
        val f = File(modelsDir(context), FILE_BGE_ZH_INT8)
        return f.exists() && f.length() > 10L * 1024L * 1024L
    }
}
