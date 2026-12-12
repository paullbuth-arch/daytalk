package com.daytalk.app.audio

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File

/**
 * 原生编码崩溃熔断器（OggGuard，跨进程安全版）：
 * - 哨兵检测仅由 `:capture` 独立采集进程在启动时独占执行，彻底消除主进程冷启动误删活哨兵导致的误熔断；
 * - 熔断到期时间通过原子文件落盘（noBackupFilesDir），主进程与 `:capture` 跨进程读取零缓存不一致。
 */
class OggCrashGuard(private val context: Context) {
    private val sentinelFile: File get() = File(context.noBackupFilesDir, "ogg-encode-inflight")
    private val fallbackUntilFile: File get() = File(context.noBackupFilesDir, "ogg-aac-fallback-until")

    /**
     * 仅应在 `:capture` 进程（CaptureService.onCreate）启动时调用一次，
     * 检查上一次采集进程是否死于 Opus 编码期 Native Crash。
     */
    fun inspectPreviousCrashOnStartup(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!sentinelFile.exists()) return false
        val sentinelTime = sentinelFile.lastModified()
        sentinelFile.delete()

        val confirmedNativeCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 8).orEmpty()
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
        val until = readFallbackUntil()
        return nowMs < until
    }

    fun tripFallback(nowMs: Long = System.currentTimeMillis()) {
        writeFallbackUntil(nowMs + FALLBACK_DURATION_MS)
    }

    fun resetFallback() {
        runCatching { fallbackUntilFile.delete() }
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

    private fun readFallbackUntil(): Long = runCatching {
        if (!fallbackUntilFile.exists()) 0L else fallbackUntilFile.readText().trim().toLongOrNull() ?: 0L
    }.getOrDefault(0L)

    private fun writeFallbackUntil(untilMs: Long) {
        runCatching {
            fallbackUntilFile.parentFile?.mkdirs()
            val tmp = File(fallbackUntilFile.parentFile, "${fallbackUntilFile.name}.tmp")
            tmp.writeText(untilMs.toString())
            if (!tmp.renameTo(fallbackUntilFile)) {
                tmp.copyTo(fallbackUntilFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FALLBACK_DURATION_MS = 24L * 60L * 60L * 1000L // 24 小时
    }
}
