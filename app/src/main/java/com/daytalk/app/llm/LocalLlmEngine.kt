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
    const val FILE_QWEN35_9B = "qwen3.5-9b-q4_k_m.gguf"
    const val FILE_QWEN3_4B = "qwen3-4b-instruct-q4_k_m.gguf"
    const val FILE_QWEN3_1_7B = "qwen3-1.7b-instruct-q4_k_m.gguf"
    const val FILE_BGE_ZH_INT8 = "bge-small-zh-v1.5-int8.onnx"

    const val URL_QWEN35_9B_HF = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_K_M.gguf"
    const val URL_QWEN35_9B_MIRROR = "https://modelscope.cn/models/unsloth/Qwen3.5-9B-GGUF/resolve/master/Qwen3.5-9B-Q4_K_M.gguf"
    const val URL_QWEN3_4B_HF = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf"
    const val URL_QWEN3_4B_MIRROR = "https://modelscope.cn/models/Qwen/Qwen3-4B-GGUF/resolve/master/Qwen3-4B-Q4_K_M.gguf"
    const val URL_QWEN3_1_7B_HF = "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"
    const val URL_QWEN3_1_7B_MIRROR = "https://modelscope.cn/models/unsloth/Qwen3-1.7B-GGUF/resolve/master/Qwen3-1.7B-Q4_K_M.gguf"

    fun modelsDir(context: Context): File = File(context.noBackupFilesDir, "llm-models").apply { mkdirs() }

    fun fileForTier(context: Context, tier: LocalModelTier): File =
        File(
            modelsDir(context),
            when (tier) {
                LocalModelTier.ULTRA_9B -> FILE_QWEN35_9B
                LocalModelTier.FLAGSHIP_4B -> FILE_QWEN3_4B
                LocalModelTier.LITE_1_7B -> FILE_QWEN3_1_7B
            },
        )

    fun isTierInstalled(context: Context, tier: LocalModelTier): Boolean {
        val f = fileForTier(context, tier)
        val minSize = if (tier == LocalModelTier.ULTRA_9B) 3_000L * 1024L * 1024L else 100L * 1024L * 1024L
        return f.exists() && f.length() > minSize
    }

    /**
     * 若首选档位未装，按高到低自动回退到另一个已装档位（避免用户切档位后找不到本地模型）。
     */
    fun resolveInstalledModelFile(context: Context, preferredTier: LocalModelTier): File? {
        if (isTierInstalled(context, preferredTier)) return fileForTier(context, preferredTier)
        val fallbacks = listOf(LocalModelTier.ULTRA_9B, LocalModelTier.FLAGSHIP_4B, LocalModelTier.LITE_1_7B)
            .filter { it != preferredTier }
        for (tier in fallbacks) {
            if (isTierInstalled(context, tier)) return fileForTier(context, tier)
        }
        return null
    }

    /**
     * 智能双档路由决策（纯 JVM 可测）：
     * - 当用户选择 ULTRA_9B（智能双档）时：插电充电走 9B 深度质量，日常电池态自动切 4B 疾速低发热；
     * - 若对应档位未安装，自动无感回退到另一个已装本地模型。
     */
    fun selectEffectiveTier(
        preferredTier: LocalModelTier,
        isCharging: Boolean,
        installedTiers: Set<LocalModelTier>,
    ): LocalModelTier? {
        if (installedTiers.isEmpty()) return null
        val order = when (preferredTier) {
            LocalModelTier.ULTRA_9B -> if (isCharging) {
                listOf(LocalModelTier.ULTRA_9B, LocalModelTier.FLAGSHIP_4B, LocalModelTier.LITE_1_7B)
            } else {
                listOf(LocalModelTier.FLAGSHIP_4B, LocalModelTier.ULTRA_9B, LocalModelTier.LITE_1_7B)
            }
            LocalModelTier.FLAGSHIP_4B -> listOf(LocalModelTier.FLAGSHIP_4B, LocalModelTier.LITE_1_7B, LocalModelTier.ULTRA_9B)
            LocalModelTier.LITE_1_7B -> listOf(LocalModelTier.LITE_1_7B, LocalModelTier.FLAGSHIP_4B, LocalModelTier.ULTRA_9B)
        }
        return order.firstOrNull { it in installedTiers }
    }

    fun resolveEffectiveModelFile(
        context: Context,
        preferredTier: LocalModelTier,
        isCharging: Boolean,
    ): Pair<File, LocalModelTier>? {
        val installed = LocalModelTier.entries.filterTo(HashSet()) { isTierInstalled(context, it) }
        val chosen = selectEffectiveTier(preferredTier, isCharging, installed) ?: return null
        return fileForTier(context, chosen) to chosen
    }

    fun isBgeInstalled(context: Context): Boolean {
        val f = File(modelsDir(context), FILE_BGE_ZH_INT8)
        return f.exists() && f.length() > 10L * 1024L * 1024L
    }
}
