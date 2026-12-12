package com.daytalk.app.core

import com.daytalk.app.data.DayTalkDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class PrivacyEraseResult(
    val deletedChunks: Int,
    val deletedAudioFiles: Int,
)

/**
 * 隐私急刹（一键彻底物理抹除最近 N 分钟 / 整日录音及对应转写与书签）。
 */
object PrivacyQuickEraser {

    suspend fun eraseRecentMinutes(
        database: DayTalkDatabase,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): PrivacyEraseResult = withContext(Dispatchers.IO) {
        val safeMinutes = minutes.coerceIn(1, 240)
        val sinceMs = nowMs - safeMinutes * 60_000L
        val chunks = database.audioChunkDao().listChunksSince(sinceMs)
        var filesDeleted = 0
        for (c in chunks) {
            val f = File(c.filePath)
            if (f.exists() && f.delete()) {
                filesDeleted++
            }
        }
        val ids = chunks.map { it.id }
        if (ids.isNotEmpty()) {
            database.transcriptDao().deleteByChunkIds(ids)
            database.audioChunkDao().deleteByIds(ids)
        }
        database.memoryDao().deleteBookmarksSince(sinceMs)
        PrivacyEraseResult(deletedChunks = chunks.size, deletedAudioFiles = filesDeleted)
    }

    suspend fun eraseLogicalDate(
        database: DayTalkDatabase,
        logicalDate: String,
    ): PrivacyEraseResult = withContext(Dispatchers.IO) {
        val chunks = database.audioChunkDao().listByLogicalDate(logicalDate)
        var filesDeleted = 0
        for (c in chunks) {
            val f = File(c.filePath)
            if (f.exists() && f.delete()) {
                filesDeleted++
            }
        }
        database.transcriptDao().deleteByLogicalDate(logicalDate)
        database.audioChunkDao().deleteByLogicalDate(logicalDate)
        database.memoryDao().deleteBookmarksByDate(logicalDate)
        database.memoryDao().deleteAutoEventsByDate(logicalDate)
        database.memoryDao().deleteAutoItemsByDate(logicalDate)
        PrivacyEraseResult(deletedChunks = chunks.size, deletedAudioFiles = filesDeleted)
    }
}

