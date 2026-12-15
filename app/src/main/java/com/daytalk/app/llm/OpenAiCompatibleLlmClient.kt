package com.daytalk.app.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CloudLlmResponse(
    val text: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val elapsedMs: Long,
    val model: String,
)

data class CloudLlmProviderPreset(
    val id: String,
    val displayName: String,
    val shortName: String,
    val baseUrl: String,
    val defaultModel: String,
    val recommendedModels: List<String>,
    val hint: String,
    val keyPlaceholder: String = "粘贴 API Key（加密存于本地 Keystore）",
)

/**
 * 常用云端 OpenAI 兼容大模型服务商目录（URL 预填好，用户仅需填自己的 API Key）：
 * 默认作为复盘与回忆查证的第一选择，断网或未填 Key 时自动无缝切回本机 4B 离线保底。
 */
object CloudLlmCatalog {
    val DEEPSEEK = CloudLlmProviderPreset(
        id = "deepseek",
        displayName = "DeepSeek 官方",
        shortName = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-flash",
        recommendedModels = listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-chat"),
        hint = "性价比首选 · 晚间/周末半价约 ¥1~3/月",
        keyPlaceholder = "sk-...（DeepSeek 开放平台 API Key）",
    )
    val COMMANDCODE = CloudLlmProviderPreset(
        id = "commandcode",
        displayName = "CommandCode",
        shortName = "CommandCode",
        baseUrl = "https://api.commandcode.ai/provider/v1",
        defaultModel = "deepseek/deepseek-v4.1-flash",
        recommendedModels = listOf("deepseek/deepseek-v4.1-flash", "claude-sonnet-5", "gpt-5.5", "Qwen/Qwen3.7-Flash"),
        hint = "多模型聚合路由 · 支持 DeepSeek / Claude / GPT / Qwen",
        keyPlaceholder = "粘贴 CommandCode Studio API Key",
    )
    val OPENCODE = CloudLlmProviderPreset(
        id = "opencode",
        displayName = "OpenCode Zen",
        shortName = "OpenCode",
        baseUrl = "https://opencode.ai/zen/v1",
        defaultModel = "opencode/gpt-5.5",
        recommendedModels = listOf("opencode/gpt-5.5", "deepseek-flash", "claude-sonnet-5"),
        hint = "OpenCode Zen 网关 · 标准 OpenAI 兼容接口",
        keyPlaceholder = "opencode_...（OpenCode Zen API Key）",
    )
    val SILICONFLOW = CloudLlmProviderPreset(
        id = "siliconflow",
        displayName = "硅基流动",
        shortName = "硅基流动",
        baseUrl = "https://api.siliconflow.cn/v1",
        defaultModel = "Qwen/Qwen3-32B",
        recommendedModels = listOf("Qwen/Qwen3-32B", "deepseek-ai/DeepSeek-V3", "Qwen/Qwen3-8B"),
        hint = "国内高速直连 · 主流开源模型齐全",
    )
    val DASHSCOPE = CloudLlmProviderPreset(
        id = "dashscope",
        displayName = "通义千问 (百炼)",
        shortName = "通义百炼",
        baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen-plus",
        recommendedModels = listOf("qwen-plus", "qwen-turbo", "qwen-max"),
        hint = "阿里云百炼 · 中文口语整理准确",
    )
    val ZHIPU = CloudLlmProviderPreset(
        id = "zhipu",
        displayName = "智谱 GLM",
        shortName = "智谱 GLM",
        baseUrl = "https://open.bigmodel.cn/api/paas/v4",
        defaultModel = "glm-4-flash",
        recommendedModels = listOf("glm-4-flash", "glm-4-plus", "glm-4-air"),
        hint = "国内直连 · Flash 档极低成本",
    )
    val MOONSHOT = CloudLlmProviderPreset(
        id = "moonshot",
        displayName = "Kimi (月之暗面)",
        shortName = "Kimi",
        baseUrl = "https://api.moonshot.cn/v1",
        defaultModel = "moonshot-v1-8k",
        recommendedModels = listOf("moonshot-v1-8k", "moonshot-v1-32k"),
        hint = "长对话归纳表现稳定",
    )
    val VOLCENGINE = CloudLlmProviderPreset(
        id = "volcengine",
        displayName = "豆包 (火山方舟)",
        shortName = "火山方舟",
        baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        defaultModel = "doubao-1-5-pro-32k-250115",
        recommendedModels = listOf("doubao-1-5-pro-32k-250115", "doubao-1-5-lite-32k-250115"),
        hint = "火山方舟 · 模型名可填官方 ID 或接入点 ep-xxx",
    )
    val OPENROUTER = CloudLlmProviderPreset(
        id = "openrouter",
        displayName = "OpenRouter",
        shortName = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "deepseek/deepseek-chat",
        recommendedModels = listOf("deepseek/deepseek-chat", "google/gemini-2.5-flash", "anthropic/claude-3.5-sonnet"),
        hint = "全球全模型聚合网关",
    )
    val GEMINI = CloudLlmProviderPreset(
        id = "gemini",
        displayName = "Google Gemini",
        shortName = "Gemini",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-2.5-flash",
        recommendedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
        hint = "Gemini 官方 OpenAI 兼容端点",
    )
    val OPENAI = CloudLlmProviderPreset(
        id = "openai",
        displayName = "OpenAI 官方",
        shortName = "OpenAI",
        baseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        recommendedModels = listOf("gpt-4o-mini", "gpt-4o"),
        hint = "OpenAI 官方接口",
    )
    val OLLAMA = CloudLlmProviderPreset(
        id = "ollama",
        displayName = "局域网 Ollama",
        shortName = "Ollama",
        baseUrl = "http://192.168.1.10:11434/v1",
        defaultModel = "qwen3:8b",
        recommendedModels = listOf("qwen3:8b", "qwen3:14b", "qwen2.5:7b"),
        hint = "局域网自建 Ollama / vLLM / LM Studio（Key 可填 ollama）",
        keyPlaceholder = "局域网可填 ollama 或服务令牌",
    )
    val CUSTOM = CloudLlmProviderPreset(
        id = "custom",
        displayName = "自定义接口",
        shortName = "自定义",
        baseUrl = "https://api.example.com/v1",
        defaultModel = "gpt-4o-mini",
        recommendedModels = emptyList(),
        hint = "任意 OpenAI Chat Completions 兼容中转站或私有网关",
    )

    val ALL: List<CloudLlmProviderPreset> = listOf(
        DEEPSEEK,
        COMMANDCODE,
        OPENCODE,
        SILICONFLOW,
        DASHSCOPE,
        ZHIPU,
        MOONSHOT,
        VOLCENGINE,
        OPENROUTER,
        GEMINI,
        OPENAI,
        OLLAMA,
        CUSTOM,
    )

    fun findById(id: String?): CloudLlmProviderPreset =
        ALL.firstOrNull { it.id == id } ?: DEEPSEEK

    fun matchByBaseUrl(baseUrl: String?): CloudLlmProviderPreset {
        val norm = baseUrl?.trim()?.lowercase().orEmpty()
        if (norm.isEmpty()) return DEEPSEEK
        return ALL.firstOrNull { it.id != CUSTOM.id && norm.contains(extractHostHint(it.baseUrl)) }
            ?: if (norm.startsWith("http://192.168.") ||
                norm.startsWith("http://10.") ||
                norm.startsWith("http://127.") ||
                norm.contains("localhost")
            ) {
                OLLAMA
            } else {
                CUSTOM
            }
    }

    private fun extractHostHint(url: String): String =
        url.removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()
}

/**
 * 可选云端 OpenAI 兼容大模型客户端（默认关闭，仅当用户显式开启并自填 API Key 时才发起请求）：
 * - 原生兼容 DeepSeek、OpenAI、Gemini OpenAI 兼容接口、阿里百炼、Kimi、硅基流动及局域网 Ollama/vLLM；
 * - 支持 JSON 模式与不兼容 `response_format` 的服务商自动降级重试。
 */
class OpenAiCompatibleLlmClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    suspend fun chatCompletion(
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        expectJson: Boolean = false,
        maxTokens: Int = 1024,
        temperature: Float = 0.2f,
    ): CloudLlmResponse = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "未配置云端大模型 API Key" }
        val endpoint = normalizeCompletionsUrl(baseUrl)
        val t0 = System.currentTimeMillis()

        val firstAttempt = runCatching {
            executeRequest(
                endpoint = endpoint,
                apiKey = apiKey,
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                includeJsonMode = expectJson,
                maxTokens = maxTokens,
                temperature = temperature,
            )
        }
        val (text, inTok, outTok) = firstAttempt.getOrElse { err ->
            if (expectJson && err.message?.contains("400") == true) {
                // 部分兼容服务商不支持 response_format=json_object，自动降级为纯提示词 JSON
                executeRequest(
                    endpoint = endpoint,
                    apiKey = apiKey,
                    model = model,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    includeJsonMode = false,
                    maxTokens = maxTokens,
                    temperature = temperature,
                )
            } else {
                throw err
            }
        }

        CloudLlmResponse(
            text = text,
            promptTokens = inTok,
            completionTokens = outTok,
            elapsedMs = System.currentTimeMillis() - t0,
            model = model,
        )
    }

    suspend fun testConnection(baseUrl: String, apiKey: String, model: String): String {
        val resp = chatCompletion(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            systemPrompt = "You are a connectivity probe.",
            userPrompt = "Reply with OK only.",
            expectJson = false,
            maxTokens = 16,
            temperature = 0.0f,
        )
        return "连通成功（$model · ${resp.elapsedMs} ms · 回复：${resp.text.take(24)}）"
    }

    private fun executeRequest(
        endpoint: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        includeJsonMode: Boolean,
        maxTokens: Int,
        temperature: Float,
    ): Triple<String, Long, Long> {
        val messages = JSONArray().apply {
            if (systemPrompt.isNotBlank()) {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
            }
            put(JSONObject().put("role", "user").put("content", userPrompt))
        }
        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("max_tokens", maxTokens)
            put("temperature", temperature.toDouble())
            if (includeJsonMode) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
        }.toString()

        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val snippet = extractErrorMessage(rawBody).ifBlank { "HTTP ${resp.code}" }
                throw IOException("云端 LLM HTTP ${resp.code}: $snippet")
            }
            val root = JSONObject(rawBody)
            val choices = root.optJSONArray("choices")
            val content = choices?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
                .orEmpty()
            if (content.isEmpty()) {
                throw IOException("云端 LLM 返回空内容")
            }
            val usage = root.optJSONObject("usage")
            val promptTokens = usage?.optLong("prompt_tokens", 0L) ?: 0L
            val completionTokens = usage?.optLong("completion_tokens", 0L) ?: 0L
            return Triple(content, promptTokens, completionTokens)
        }
    }

    private fun extractErrorMessage(raw: String): String = runCatching {
        val obj = JSONObject(raw)
        obj.optJSONObject("error")?.optString("message")?.take(160)
            ?: obj.optString("message").take(160)
    }.getOrDefault(raw.take(160))

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normalizeCompletionsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            return when {
                trimmed.endsWith("/chat/completions") -> trimmed
                trimmed.endsWith("/v1") || trimmed.endsWith("/openai") -> "$trimmed/chat/completions"
                else -> "$trimmed/chat/completions"
            }
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}

