package com.daytalk.app.audio

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File

/**
 * 原生编码崩溃熔断器（OggGuard）：
 * 在调用底层 MediaCodec Opus 编码前写入哨兵文件；若下次冷启动发现哨兵未清理
 * 且 Android 11+ ApplicationExitInfo 报告 REASON_CRASH_NATIVE，则自动熔断切换至 AAC-LC (M4A) 24 小时。
 */
class OggCrashGuard(private val context: Context) {
    private val sentinelFile: File get() = File(context.noBackupFilesDir, "ogg-encode-inflight")
    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /**
     * 应在 Application.onCreate 阶段调用一次，检查上一次进程是否死于 Opus 编码期 Native Crash。
     */
    fun inspectPreviousCrashOnStartup(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!sentinelFile.exists()) return false
        val sentinelTime = sentinelFile.lastModified()
        sentinelFile.delete()

        val confirmedNativeCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 5).orEmpty()
                exits.any { info ->
                    info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE &&
                        info.timestamp >= sentinelTime - 5_000L
                }
            }.getOrDefault(true)
        } else {
            true
        }

        if (confirmedNativeCrash) {
            tripFallback(nowMs)
        }
        return confirmedNativeCrash
    }

    fun shouldUseAacFallback(nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = prefs.getLong(KEY_FALLBACK_UNTIL, 0L)
        return nowMs < until
    }

    fun tripFallback(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_FALLBACK_UNTIL, nowMs + FALLBACK_DURATION_MS).apply()
    }

    fun resetFallback() {
        prefs.edit().remove(KEY_FALLBACK_UNTIL).apply()
    }

    inline fun <T> guardOpusEncoding(block: () -> T): T {
        markInFlight()
        return try {
            block()
        } finally {
            clearInFlight()
        }
    }

    fun markInFlight() {
        runCatching {
            sentinelFile.parentFile?.mkdirs()
            sentinelFile.writeText(System.currentTimeMillis().toString())
        }
    }

    fun clearInFlight() {
        runCatching { sentinelFile.delete() }
    }

    companion object {
        private const val PREF_NAME = "daytalk_ogg_guard"
        private const val KEY_FALLBACK_UNTIL = "aac_fallback_until_ms"
        const val FALLBACK_DURATION_MS = 24L * 60L * 60L * 1000L // 24 小时
    }
}
