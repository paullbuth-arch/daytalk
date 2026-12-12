package com.daytalk.app.asr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CloudAsrResult(
    val text: String,
    val elapsedMs: Long,
    val model: String,
)

/**
 * 可选云端 OpenAI Whisper 兼容转写客户端（默认关闭，用户显式开启并自填 API Key 后才发起请求）：
 * - 兼容硅基流动（SenseVoiceSmall / TeleSpeech）、OpenAI Whisper、Groq Whisper、阿里百炼兼容网关或自建 Faster-Whisper；
 * - 自动注入个人热词 prompt（含 Gemini、ESP32、OV5640、I2C 等英文与嵌入式术语），显著提升中/粤/英混读准确率。
 */
class OpenAiCompatAsrClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    suspend fun transcribeFile(
        endpointUrl: String,
        apiKey: String,
        model: String,
        audioFile: File,
        languageCode: String = "auto",
        hotwordPrompt: String = "",
    ): CloudAsrResult = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "未配置云端转写 API Key" }
        require(audioFile.exists() && audioFile.length() > 0L) { "音频文件不存在" }

        val t0 = System.currentTimeMillis()
        val mime = when (audioFile.extension.lowercase()) {
            "ogg", "opus" -> "audio/ogg"
            "m4a", "aac" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            else -> "application/octet-stream"
        }.toMediaType()

        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(mime))
            .addFormDataPart("model", model.trim().ifBlank { "whisper-1" })
            .addFormDataPart("response_format", "json")

        if (languageCode.isNotBlank() && languageCode != "auto") {
            // Whisper 标准用 ISO-639-1（粤语在多数网关走 zh + prompt 提示）
            val mapped = if (languageCode == "yue") "zh" else languageCode
            bodyBuilder.addFormDataPart("language", mapped)
        }
        val prompt = buildString {
            if (languageCode == "yue") append("粤语对话。")
            if (hotwordPrompt.isNotBlank()) append(hotwordPrompt.take(400))
        }.trim()
        if (prompt.isNotEmpty()) {
            bodyBuilder.addFormDataPart("prompt", prompt)
        }

        val req = Request.Builder()
            .url(normalizeAsrEndpoint(endpointUrl))
            .header("Authorization", "Bearer $apiKey")
            .post(bodyBuilder.build())
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("云端转写 HTTP ${resp.code}: ${raw.take(160)}")
            }
            val text = runCatching {
                JSONObject(raw).optString("text").trim()
            }.getOrElse { raw.trim() }

            CloudAsrResult(
                text = StreamingTextFormatter.cleanBilingualText(text),
                elapsedMs = System.currentTimeMillis() - t0,
                model = model,
            )
        }
    }

    companion object {
        fun normalizeAsrEndpoint(url: String): String {
            val t = url.trim().trimEnd('/')
            return when {
                t.endsWith("/audio/transcriptions") -> t
                t.endsWith("/v1") -> "$t/audio/transcriptions"
                else -> t
            }
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}

