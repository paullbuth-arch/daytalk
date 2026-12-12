package com.daytalk.app.asr

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.DayTalkDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 外部录音导入器（支持 SAF 文件选择 + Android 系统「分享到 DayTalk」）：
 * - 原文件不动，复制副本至私有 `noBackupFilesDir/audio/`，自动探测时长并插入 `audio_chunks` 立即进入转写队列。
 */
object ExternalAudioImporter {

    data class ImportResult(
        val chunkId: Long,
        val fileName: String,
        val durationMs: Long,
    )

    suspend fun importFromUri(
        context: Context,
        database: DayTalkDatabase,
        uri: Uri,
        dayBoundaryHour: Int = 4,
    ): ImportResult = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, uri) ?: "imported_audio.m4a"
        val ext = displayName.substringAfterLast('.', "m4a")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .ifBlank { "m4a" }

        val now = System.currentTimeMillis()
        val audioDir = File(context.noBackupFilesDir, "audio").apply { mkdirs() }
        val destFile = File(audioDir, "imported_${now}.$ext")

        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取外部音频文件")
        input.use { ins ->
            FileOutputStream(destFile).use { out -> ins.copyTo(out, 64 * 1024) }
        }
        if (!destFile.exists() || destFile.length() == 0L) {
            destFile.delete()
            throw IllegalStateException("导入的音频文件为空")
        }

        val durationMs = probeDurationMs(destFile).coerceAtLeast(1_000L)
        val codec = when (ext) {
            "ogg", "opus" -> "OPUS_OGG"
            "m4a", "aac", "mp4" -> "AAC_M4A"
            "mp3" -> "MP3"
            "wav" -> "WAV"
            else -> ext.uppercase()
        }

        val id = database.audioChunkDao().insert(
            AudioChunkEntity(
                startAtMs = now,
                endAtMs = now + durationMs,
                durationMs = durationMs,
                logicalDate = LogicalClock.logicalDateOf(now, dayBoundaryHour),
                captureMode = CaptureMode.CONTINUOUS_HIFI.name,
                sourceId = CaptureService.SOURCE_IMPORTED,
                codec = codec,
                filePath = destFile.absolutePath,
                fileSizeBytes = destFile.length(),
                playbackMs = 0L,
                asrStatus = "PENDING",
                voiceprintStatus = "PENDING",
            ),
        )
        ImportResult(chunkId = id, fileName = displayName, durationMs = durationMs)
    }

    private fun probeDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        val byMeta = runCatching {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
        runCatching { retriever.release() }
        if (byMeta > 0L) return byMeta

        return runCatching {
            val pcm = AudioFileDecoder.decodeToMono16k(file)
            (pcm.size * 1000L) / PauseChunker.SAMPLE_RATE
        }.getOrDefault(1_000L)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
}

