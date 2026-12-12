package com.daytalk.app.asr

import android.util.Base64
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.SecretStore
import com.daytalk.app.data.UsageDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 百度短语音识别极速版按需精校客户端（vop.baidu.com/pro_api, dev_pid=80001）：
 * - 支持用户自备百度短语音极速版免费额度（绝不走不互通的语音大模型计费线）；
 * - OAuth 2.0 30 天 Token 加密缓存于 SecretStore；
 * - >55 秒音频自动切片（携带 1 秒重叠）串行识别并拼接；
 * - 强执行每日调用次数上限熔断（持久化于 Room daily_usage），绝不静默联网。
 */
class BaiduProAsrClient(
    private val secretStore: SecretStore,
    private val usageDao: UsageDao,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    data class PcmSlice(val startSample: Int, val endSample: Int) {
        val sampleCount: Int get() = endSample - startSample
    }

    data class TranscribeOutcome(
        val text: String,
        val slicesSent: Int,
        val elapsedMs: Long,
        val logId: String,
    )

    class QuotaExceededException(val usedToday: Int, val dailyLimit: Int) :
        IOException("今日百度云精校次数已达上限 ($usedToday/$dailyLimit)")

    class MissingCredentialsException :
        IOException("未配置百度云 API Key / Secret Key，请先在设置页加密保存")

    suspend fun transcribePcm16(
        pcm16LeBytes: ByteArray,
        dailyLimit: Int,
        boundaryHour: Int = 4,
        devPid: Int = DEV_PID_PRO_ZH,
    ): TranscribeOutcome = withContext(Dispatchers.IO) {
        val logicalDate = LogicalClock.todayLogicalDate(boundaryHour)
        val totalSamples = pcm16LeBytes.size / 2
        val slices = planPcmSlices(totalSamples)

        val currentUsage = usageDao.getByDate(logicalDate)?.baiduCalls ?: 0
        if (currentUsage + slices.size > dailyLimit) {
            throw QuotaExceededException(currentUsage, dailyLimit)
        }

        var token = getOrFetchAccessToken()
        val t0 = System.currentTimeMillis()
        val parts = ArrayList<String>(slices.size)
        var lastLogId = ""

        for (slice in slices) {
            val byteStart = slice.startSample * 2
            val byteEnd = minOf(pcm16LeBytes.size, slice.endSample * 2)
            val sliceBytes = pcm16LeBytes.copyOfRange(byteStart, byteEnd)
            val audioSec = ((slice.sampleCount + SAMPLE_RATE_HZ - 1) / SAMPLE_RATE_HZ).coerceAtLeast(1)

            usageDao.incrementBaiduCall(logicalDate, audioSec)

            var sliceText: String? = null
            var attempt = 0
            while (attempt < 2 && sliceText == null) {
                attempt++
                val payload = JSONObject().apply {
                    put("format", "pcm")
                    put("rate", SAMPLE_RATE_HZ)
                    put("channel", 1)
                    put("cuid", "daytalk_gt8_local")
                    put("token", token)
                    put("dev_pid", devPid)
                    put("len", sliceBytes.size)
                    put("speech", Base64.encodeToString(sliceBytes, Base64.NO_WRAP))
                }.toString()

                val req = Request.Builder()
                    .url(PRO_API_URL)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IOException("Baidu pro_api HTTP ${resp.code}")
                    }
                    val json = JSONObject(bodyStr)
                    val errNo = json.optInt("err_no", -1)
                    lastLogId = json.optString("sn", "")
                    if (errNo != 0) {
                        val errMsg = json.optString("err_msg", "unknown")
                        if (errNo == 3302 && attempt == 1) {
                            secretStore.putSecret(SecretStore.KEY_BAIDU_ACCESS_TOKEN, "")
                            secretStore.putSecret(SecretStore.KEY_BAIDU_TOKEN_EXPIRE_AT, "")
                            token = getOrFetchAccessToken(forceRefresh = true)
                            return@use
                        }
                        if (errNo == 3305 && attempt == 1) {
                            kotlinx.coroutines.delay(1_200L)
                            return@use
                        }
                        throw IOException("Baidu ASR error $errNo: $errMsg")
                    }
                    val arr = json.optJSONArray("result")
                    sliceText = if (arr != null && arr.length() > 0) arr.optString(0, "").trim() else ""
                }
            }
            if (!sliceText.isNullOrEmpty()) {
                parts.add(sliceText!!)
            }
        }

        TranscribeOutcome(
            text = stitchSliceTexts(parts),
            slicesSent = slices.size,
            elapsedMs = System.currentTimeMillis() - t0,
            logId = lastLogId,
        )
    }

    /**
     * 仅做 OAuth 凭证连通性测试（用于 M0 门禁校验，不消耗识别次数）。
     */
    suspend fun verifyCredentials(): String = withContext(Dispatchers.IO) {
        val token = getOrFetchAccessToken(forceRefresh = true)
        "OAuth 验证成功（Token 长度 ${token.length}，已加密缓存 30 天）"
    }

    private fun getOrFetchAccessToken(forceRefresh: Boolean = false): String {
        val apiKey = secretStore.getSecret(SecretStore.KEY_BAIDU_API_KEY)
        val secretKey = secretStore.getSecret(SecretStore.KEY_BAIDU_SECRET_KEY)
        if (apiKey.isEmpty() || secretKey.isEmpty()) {
            throw MissingCredentialsException()
        }

        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = secretStore.getSecret(SecretStore.KEY_BAIDU_ACCESS_TOKEN)
            val expireAt = secretStore.getSecret(SecretStore.KEY_BAIDU_TOKEN_EXPIRE_AT).toLongOrNull() ?: 0L
            if (cached.isNotEmpty() && now < expireAt) {
                return cached
            }
        }

        val url = "$OAUTH_URL?grant_type=client_credentials&client_id=$apiKey&client_secret=$secretKey"
        val req = Request.Builder().url(url).post("".toRequestBody(null)).build()
        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Baidu OAuth HTTP ${resp.code}")
            }
            val json = JSONObject(bodyStr)
            val token = json.optString("access_token", "")
            val expiresInSec = json.optLong("expires_in", 2_592_000L)
            if (token.isEmpty()) {
                throw IOException("Baidu OAuth 失败: ${json.optString("error_description", "empty token")}")
            }
            val safeExpireAt = now + ((expiresInSec - 86_400L).coerceAtLeast(3600L) * 1000L)
            secretStore.putSecret(SecretStore.KEY_BAIDU_ACCESS_TOKEN, token)
            secretStore.putSecret(SecretStore.KEY_BAIDU_TOKEN_EXPIRE_AT, safeExpireAt.toString())
            return token
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val DEV_PID_PRO_ZH = 80001
        const val DEV_PID_YUE = 1637
        const val MAX_SLICE_SECONDS = 55
        const val OVERLAP_SECONDS = 1
        private const val OAUTH_URL = "https://aip.baidubce.com/oauth/2.0/token"
        private const val PRO_API_URL = "https://vop.baidu.com/pro_api"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        /**
         * 将超过 55 秒的 16 kHz PCM 切片为串行片段（每片 ≤55s，片间携带 1 秒重叠防止断词）。
         */
        fun planPcmSlices(
            totalSamples: Int,
            sampleRate: Int = SAMPLE_RATE_HZ,
            maxSliceSeconds: Int = MAX_SLICE_SECONDS,
            overlapSeconds: Int = OVERLAP_SECONDS,
        ): List<PcmSlice> {
            if (totalSamples <= 0) return emptyList()
            val maxSamples = maxSliceSeconds * sampleRate
            if (totalSamples <= maxSamples) return listOf(PcmSlice(0, totalSamples))

            val overlapSamples = (overlapSeconds * sampleRate).coerceIn(0, maxSamples / 4)
            val step = maxSamples - overlapSamples
            val slices = mutableListOf<PcmSlice>()
            var start = 0
            while (start < totalSamples) {
                val end = minOf(totalSamples, start + maxSamples)
                slices.add(PcmSlice(start, end))
                if (end >= totalSamples) break
                start += step
            }
            return slices
        }

        /**
         * 对 1 秒重叠切片的相邻文本做简单尾部-头部最长重叠去重后拼接。
         */
        fun stitchSliceTexts(parts: List<String>): String {
            if (parts.isEmpty()) return ""
            var acc = parts[0]
            for (idx in 1 until parts.size) {
                val next = parts[idx]
                if (next.isEmpty()) continue
                val maxOverlap = minOf(12, acc.length, next.length)
                var overlapLen = 0
                for (k in maxOverlap downTo 2) {
                    if (acc.endsWith(next.substring(0, k))) {
                        overlapLen = k
                        break
                    }
                }
                acc += next.substring(overlapLen)
            }
            return acc
        }
    }
}
