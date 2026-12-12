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

