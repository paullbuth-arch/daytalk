package com.daytalk.app.core

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * 零侵入线程级 CPU 观测器：读取 /proc/self/task/<tid>/stat，
 * 每 10 分钟向 noBackupFilesDir/thread-cpu.tsv 滚动追加一行（保留 7 天 = 1008 行），
 * 方便在真我 GT8 脱离电脑时精准定位锁屏后台偷电线程。
 */
class ThreadCpuTelemetry(private val context: Context) {

    data class ThreadTicks(
        val tid: Int,
        val comm: String,
        val cpuTicks: Long,
        val startTime: Long,
    )

    data class SnapshotDelta(
        val timestampMs: Long,
        val totalCpuMs: Long,
        val bucketMs: Map<String, Long>,
    )

    private var previous: Map<Pair<Int, Long>, ThreadTicks> = emptyMap()
    private val clockHz: Long = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }
        .getOrDefault(100L)
        .coerceAtLeast(1L)

    fun sampleAndAppend(): SnapshotDelta {
        val now = System.currentTimeMillis()
        val current = readProcTaskTicks()
        val buckets = linkedMapOf<String, Long>()
        var totalTicks = 0L

        if (previous.isNotEmpty()) {
            for ((key, nowTick) in current) {
                val prev = previous[key]
                val delta = if (prev != null) (nowTick.cpuTicks - prev.cpuTicks).coerceAtLeast(0L) else 0L
                if (delta > 0L) {
                    totalTicks += delta
                    val bucket = classifyBucket(nowTick.comm)
                    buckets[bucket] = (buckets[bucket] ?: 0L) + ticksToMs(delta)
                }
            }
        }
        previous = current
        val totalMs = ticksToMs(totalTicks)
        val delta = SnapshotDelta(now, totalMs, buckets)
        if (totalMs > 0L) {
            appendTsv(delta)
        }
        return delta
    }

    fun readRecentLines(limit: Int = 24): List<String> {
        val file = logFile()
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines().takeLast(limit)
        }.getOrDefault(emptyList())
    }

    private fun logFile(): File = File(context.noBackupFilesDir, "thread-cpu.tsv")

    private fun appendTsv(delta: SnapshotDelta) {
        val file = logFile()
        val summary = delta.bucketMs.entries
            .sortedByDescending { it.value }
            .take(5)
            .joinToString(",") { "${it.key}=${it.value}ms" }
        val line = "${delta.timestampMs}\t${delta.totalCpuMs}\t$summary"
        runCatching {
            val existing = if (file.exists()) file.readLines() else emptyList()
            val updated = (existing + line).takeLast(MAX_LOG_LINES)
            file.writeText(updated.joinToString("\n") + "\n")
        }
    }

    private fun ticksToMs(ticks: Long): Long = (ticks * 1000L) / clockHz

    private fun readProcTaskTicks(): Map<Pair<Int, Long>, ThreadTicks> {
        val taskDir = File("/proc/self/task")
        val entries = taskDir.listFiles() ?: return emptyMap()
        val out = HashMap<Pair<Int, Long>, ThreadTicks>(entries.size * 2)
        for (dir in entries) {
            val tid = dir.name.toIntOrNull() ?: continue
            val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
            val parsed = parseStatLine(tid, statText) ?: continue
            out[parsed.tid to parsed.startTime] = parsed
        }
        return out
    }

    companion object {
        private const val MAX_LOG_LINES = 1008 // 7 天 × 144 次/天

        internal fun parseStatLine(tid: Int, raw: String): ThreadTicks? {
            val lp = raw.indexOf('(')
            val rp = raw.lastIndexOf(')')
            if (lp < 0 || rp <= lp || rp + 2 >= raw.length) return null
            val comm = raw.substring(lp + 1, rp)
            val fields = raw.substring(rp + 2).trim().split(' ')
            // fields[0]=state(3), [11]=utime(14), [12]=stime(15), [19]=starttime(22)
            if (fields.size <= 19) return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: return null
            val startTime = fields[19].toLongOrNull() ?: return null
            return ThreadTicks(tid = tid, comm = comm, cpuTicks = utime + stime, startTime = startTime)
        }

        private fun classifyBucket(comm: String): String = when {
            comm.startsWith("daytalk-audio", ignoreCase = true) -> "capture-audio"
            comm.startsWith("daytalk-enc", ignoreCase = true) -> "encoder"
            comm.contains("DefaultDispatch", ignoreCase = true) -> "coroutines-io"
            comm.contains("arch_disk_io", ignoreCase = true) || comm.contains("Room", ignoreCase = true) -> "room-db"
            comm.startsWith("binder", ignoreCase = true) -> "binder"
            comm.contains("onnx", ignoreCase = true) || comm.contains("ort", ignoreCase = true) -> "onnx-vad"
            comm.contains("RenderThread", ignoreCase = true) -> "ui-render"
            else -> comm.take(16)
        }
    }
}
