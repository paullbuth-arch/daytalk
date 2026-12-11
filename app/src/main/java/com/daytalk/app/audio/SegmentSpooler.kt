package com.daytalk.app.audio

import android.content.Context
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * 两阶段崩溃安全 PCM 暂存器（SegmentSpooler）：
 * 1. 录音期流式写入 files/spool/<startMs>_<uuid>.recording（复用 1 秒 ByteBuffer，零热路径分配）；
 * 2. 一旦人声累计达标，原子写出 .recording.confirmed 标记；
 * 3. 段封口时：已确认段重命名为 .pcm 交由编码器异步压缩为 OggOpus/M4A；未确认碎段直接删除；
 * 4. 冷启动恢复：扫描遗留 .recording，若存在 .confirmed 则抢救为 .pcm 继续编码，否则清理碎片。
 */
class SegmentSpooler(context: Context) {
    private val spoolDir: File = File(context.filesDir, "spool").apply { mkdirs() }
    val audioDir: File = File(context.filesDir, "audio").apply { mkdirs() }

    private var activeBaseFile: File? = null
    private var activeStartMs: Long = 0L
    private var activeOut: BufferedOutputStream? = null

    // 复用 1 秒 PCM16 LE 字节缓冲（32 KB）
    private val byteBuf = ByteBuffer.allocate(32_000).order(ByteOrder.LITTLE_ENDIAN)

    data class SealedPcm(
        val pcmFile: File,
        val startEpochMs: Long,
        val endEpochMs: Long,
        val totalSamples: Int,
        val voicedSamples: Int,
        val playbackSamples: Int,
    )

    fun openSegment(startEpochMs: Long) {
        abortActive()
        val id = UUID.randomUUID().toString().substring(0, 8)
        val file = File(spoolDir, "${startEpochMs}_$id.recording")
        activeBaseFile = file
        activeStartMs = startEpochMs
        activeOut = BufferedOutputStream(FileOutputStream(file), 32_768)
    }

    fun writePcm(samples: ShortArray, offset: Int, length: Int) {
        val out = activeOut ?: return
        var idx = offset
        var rem = length
        while (rem > 0) {
            val chunk = minOf(rem, byteBuf.capacity() / 2)
            byteBuf.clear()
            for (i in 0 until chunk) {
                byteBuf.putShort(samples[idx + i])
            }
            out.write(byteBuf.array(), 0, chunk * 2)
            idx += chunk
            rem -= chunk
        }
    }

    fun markConfirmed(voicedSamples: Int) {
        val base = activeBaseFile ?: return
        runCatching {
            activeOut?.flush()
            File("${base.absolutePath}.confirmed").writeText(voicedSamples.toString())
        }
    }

    fun closeSegment(
        endEpochMs: Long,
        totalSamples: Int,
        voicedSamples: Int,
        playbackSamples: Int,
        confirmed: Boolean,
    ): SealedPcm? {
        val base = activeBaseFile ?: return null
        val startMs = activeStartMs
        runCatching { activeOut?.flush() }
        runCatching { activeOut?.close() }
        activeOut = null
        activeBaseFile = null

        val confirmMarker = File("${base.absolutePath}.confirmed")
        if (!confirmed || !base.exists() || base.length() < 3200L) {
            base.delete()
            confirmMarker.delete()
            return null
        }

        val pcmFile = File(spoolDir, base.nameWithoutExtension + ".pcm")
        confirmMarker.delete()
        val moved = base.renameTo(pcmFile)
        val finalFile = if (moved) pcmFile else base
        return SealedPcm(
            pcmFile = finalFile,
            startEpochMs = startMs,
            endEpochMs = endEpochMs,
            totalSamples = totalSamples,
            voicedSamples = voicedSamples,
            playbackSamples = playbackSamples,
        )
    }

    fun abortActive() {
        runCatching { activeOut?.close() }
        activeOut = null
        activeBaseFile?.let { base ->
            base.delete()
            File("${base.absolutePath}.confirmed").delete()
        }
        activeBaseFile = null
    }

    /**
     * 冷启动抢救崩溃前遗留的已确认 .recording 文件，清理未确认碎片。
     */
    fun recoverOrphanedSpools(): List<File> {
        val recovered = mutableListOf<File>()
        val files = spoolDir.listFiles().orEmpty()
        for (f in files) {
            when {
                f.name.endsWith(".pcm") && f.length() >= 3200L -> recovered.add(f)
                f.name.endsWith(".recording") -> {
                    val marker = File("${f.absolutePath}.confirmed")
                    if (marker.exists() && f.length() >= 3200L) {
                        val pcm = File(spoolDir, f.nameWithoutExtension + ".pcm")
                        marker.delete()
                        if (f.renameTo(pcm)) recovered.add(pcm) else recovered.add(f)
                    } else {
                        f.delete()
                        marker.delete()
                    }
                }
            }
        }
        return recovered
    }
}
