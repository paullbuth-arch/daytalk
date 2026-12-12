package com.daytalk.app.core

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.daytalk.app.data.DayTalkDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class StorageBreakdown(
    val audioBytes: Long,
    val asrModelsBytes: Long,
    val llmModelsBytes: Long,
    val dbBytes: Long,
    val freeBytes: Long,
) {
    val totalDayTalkBytes: Long get() = audioBytes + asrModelsBytes + llmModelsBytes + dbBytes
}

data class AudioCleanupReport(
    val deletedFiles: Int,
    val freedBytes: Long,
    val protectedByBookmarkOrStar: Int,
)

/**
 * 真实的音频过期自动瘦身引擎（WorkManager 每 12 小时巡检 + 设置页一键手动清理）：
 * - 严格跳过时间窗命中 `bookmarks` 或 `starred == true` 事件的珍贵原声；
 * - 仅删除过期音频文件并标记 `audioDeleted = 1`，文字原话、复盘事件与全文检索索引永久保留。
 */
class AudioRetentionWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = runCatching {
        val prefs = PreferencesStore(applicationContext)
        val settings = prefs.settings.first()
        val db = DayTalkDatabase.build(applicationContext)
        try {
            runCleanup(db, settings.audioRetentionDays)
        } finally {
            runCatching { db.close() }
        }
        Result.success()
    }.getOrElse {
        Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "daytalk_audio_retention_cleanup"

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<AudioRetentionWorker>(12, TimeUnit.HOURS).build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }

        suspend fun runCleanup(
            database: DayTalkDatabase,
            retentionDays: Int,
            nowMs: Long = System.currentTimeMillis(),
        ): AudioCleanupReport = withContext(Dispatchers.IO) {
            val safeDays = retentionDays.coerceIn(1, 365)
            val cutoffMs = nowMs - safeDays * 86_400_000L
            val candidates = database.audioChunkDao().listExpiredForAudioCleanup(cutoffMs)
            if (candidates.isEmpty()) return@withContext AudioCleanupReport(0, 0L, 0)

            val bookmarks = database.memoryDao().listAllBookmarks()
            val starredEvents = database.memoryDao().listStarredEvents()

            var deletedCount = 0
            var freedBytes = 0L
            var protectedCount = 0

            for (chunk in candidates) {
                val protectedByBm = bookmarks.any { bm ->
                    chunk.startAtMs <= bm.windowEndMs && chunk.endAtMs >= bm.windowStartMs
                }
                val protectedByStar = starredEvents.any { ev ->
                    chunk.startAtMs <= ev.endAtMs && chunk.endAtMs >= ev.startAtMs
                }
                if (protectedByBm || protectedByStar) {
                    protectedCount++
                    continue
                }
                val f = File(chunk.filePath)
                val size = if (f.exists()) f.length() else chunk.fileSizeBytes
                if (!f.exists() || f.delete()) {
                    database.audioChunkDao().markAudioDeleted(chunk.id)
                    deletedCount++
                    freedBytes += size.coerceAtLeast(0L)
                }
            }

            AudioCleanupReport(
                deletedFiles = deletedCount,
                freedBytes = freedBytes,
                protectedByBookmarkOrStar = protectedCount,
            )
        }

        suspend fun inspectStorage(context: Context): StorageBreakdown = withContext(Dispatchers.IO) {
            val audioDir = File(context.noBackupFilesDir, "audio")
            val asrDir = File(context.noBackupFilesDir, "asr-models")
            val llmDir = File(context.noBackupFilesDir, "llm-models")
            val dbFile = context.getDatabasePath("daytalk_v3.db")
            val dbWal = File("${dbFile.absolutePath}-wal")
            val dbShm = File("${dbFile.absolutePath}-shm")

            val dbBytes = listOf(dbFile, dbWal, dbShm).sumOf { if (it.exists()) it.length() else 0L }
            StorageBreakdown(
                audioBytes = dirBytes(audioDir),
                asrModelsBytes = dirBytes(asrDir),
                llmModelsBytes = dirBytes(llmDir),
                dbBytes = dbBytes,
                freeBytes = context.noBackupFilesDir.usableSpace.coerceAtLeast(0L),
            )
        }

        fun formatBytes(bytes: Long): String {
            val b = bytes.coerceAtLeast(0L)
            return when {
                b >= 1024L * 1024L * 1024L -> "${"%.2f".format(b / (1024.0 * 1024.0 * 1024.0))} GB"
                b >= 1024L * 1024L -> "${"%.1f".format(b / (1024.0 * 1024.0))} MB"
                b >= 1024L -> "${b / 1024L} KB"
                else -> "$b B"
            }
        }

        private fun dirBytes(dir: File): Long {
            if (!dir.exists()) return 0L
            return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
    }
}

