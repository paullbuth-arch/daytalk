package com.daytalk.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 非实时贪心音频编码器：
 * - 首选：MediaCodec Opus (16 kHz mono 24 kbps) + 纯 Kotlin RFC 7845 OggOpusWriter
 *   （经 OggCrashGuard 保护，彻底避开原生 MediaMuxer Ogg 崩溃）；
 * - 自动回退：若 OggCrashGuard 处于 24h 熔断期或 Opus 编码异常，无缝降级为 AAC-LC (M4A, 24 kbps)。
 */
class AudioChunkEncoder(
    private val crashGuard: OggCrashGuard,
) {
    data class EncodedResult(
        val file: File,
        val codec: String, // "OPUS_OGG" | "AAC_M4A"
        val sizeBytes: Long,
        val encodeElapsedMs: Long,
    )

    fun encodePcmFile(
        pcmFile: File,
        outputDir: File,
        baseName: String,
        sampleRate: Int = SAMPLE_RATE_HZ,
    ): EncodedResult {
        outputDir.mkdirs()
        val totalSamples = pcmFile.length() / 2L

        if (!crashGuard.shouldUseAacFallback()) {
            val oggTarget = File(outputDir, "$baseName.ogg")
            val opusAttempt = runCatching {
                val start = System.currentTimeMillis()
                crashGuard.guardOpusEncoding {
                    encodeToOggOpus(pcmFile, oggTarget, sampleRate, totalSamples)
                }
                EncodedResult(
                    file = oggTarget,
                    codec = CODEC_OPUS_OGG,
                    sizeBytes = oggTarget.length(),
                    encodeElapsedMs = System.currentTimeMillis() - start,
                )
            }
            if (opusAttempt.isSuccess && oggTarget.exists() && oggTarget.length() > 64L) {
                return opusAttempt.getOrThrow()
            }
            oggTarget.delete()
        }

        // 回退 AAC-LC in M4A
        val m4aTarget = File(outputDir, "$baseName.m4a")
        val start = System.currentTimeMillis()
        encodeToAacM4a(pcmFile, m4aTarget, sampleRate)
        return EncodedResult(
            file = m4aTarget,
            codec = CODEC_AAC_M4A,
            sizeBytes = m4aTarget.length(),
            encodeElapsedMs = System.currentTimeMillis() - start,
        )
    }

    private fun encodeToOggOpus(
        pcmFile: File,
        oggFile: File,
        sampleRate: Int,
        totalSamples: Long,
    ) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE_BPS)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            BufferedInputStream(FileInputStream(pcmFile), 16_384).use { input ->
                BufferedOutputStream(FileOutputStream(oggFile), 16_384).use { out ->
                    OggOpusWriter(out = out, inputSampleRate = sampleRate, channels = 1).use { writer ->
                        val info = MediaCodec.BufferInfo()
                        val readBuf = ByteArray(4096)
                        var inputDone = false
                        var outputDone = false
                        var fedSamples = 0L
                        var headersWritten = false
                        var lastProgressMs = System.currentTimeMillis()

                        while (!outputDone) {
                            if (System.currentTimeMillis() - lastProgressMs > STALL_TIMEOUT_MS) {
                                error("Opus encoder stalled > ${STALL_TIMEOUT_MS}ms")
                            }

                            // 贪心喂入
                            while (!inputDone) {
                                val inIdx = codec.dequeueInputBuffer(0L)
                                if (inIdx < 0) break
                                val inBuf = codec.getInputBuffer(inIdx) ?: break
                                inBuf.clear()
                                val maxRead = minOf(readBuf.size, inBuf.remaining())
                                val n = input.read(readBuf, 0, maxRead)
                                if (n <= 0) {
                                    val ptsUs = (fedSamples * 1_000_000L) / sampleRate
                                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    val aligned = n and 1.inv() // 保持 2 字节 PCM16 对齐
                                    val ptsUs = (fedSamples * 1_000_000L) / sampleRate
                                    inBuf.put(readBuf, 0, aligned)
                                    codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                                    fedSamples += aligned / 2L
                                    lastProgressMs = System.currentTimeMillis()
                                }
                            }

                            // 贪心排空
                            val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    val csd0 = codec.outputFormat.getByteBuffer("csd-0")?.let { bb ->
                                        val copy = ByteArray(bb.remaining())
                                        bb.duplicate().get(copy)
                                        copy
                                    }
                                    writer.writeHeaders(csd0)
                                    headersWritten = true
                                    lastProgressMs = System.currentTimeMillis()
                                }
                                outIdx >= 0 -> {
                                    val outBuf = codec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
                                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                        outBuf.position(info.offset)
                                        outBuf.limit(info.offset + info.size)
                                        val bytes = ByteArray(info.size)
                                        outBuf.get(bytes)
                                        if (isConfig) {
                                            if (!headersWritten) {
                                                writer.writeHeaders(bytes)
                                                headersWritten = true
                                            }
                                        } else {
                                            if (!headersWritten) {
                                                writer.writeHeaders(null)
                                                headersWritten = true
                                            }
                                            writer.writeOpusPacket(bytes)
                                        }
                                        lastProgressMs = System.currentTimeMillis()
                                    }
                                    codec.releaseOutputBuffer(outIdx, false)
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        outputDone = true
                                    }
                                }
                            }
                        }
                        writer.finish(totalSamples)
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun encodeToAacM4a(pcmFile: File, m4aFile: File, sampleRate: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE_BPS)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(m4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            BufferedInputStream(FileInputStream(pcmFile), 16_384).use { input ->
                val info = MediaCodec.BufferInfo()
                val readBuf = ByteArray(4096)
                var inputDone = false
                var outputDone = false
                var fedSamples = 0L
                var lastProgressMs = System.currentTimeMillis()

                while (!outputDone) {
                    if (System.currentTimeMillis() - lastProgressMs > STALL_TIMEOUT_MS) {
                        error("AAC encoder stalled > ${STALL_TIMEOUT_MS}ms")
                    }

                    while (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(0L)
                        if (inIdx < 0) break
                        val inBuf = codec.getInputBuffer(inIdx) ?: break
                        inBuf.clear()
                        val maxRead = minOf(readBuf.size, inBuf.remaining())
                        val n = input.read(readBuf, 0, maxRead)
                        if (n <= 0) {
                            val ptsUs = (fedSamples * 1_000_000L) / sampleRate
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val aligned = n and 1.inv()
                            val ptsUs = (fedSamples * 1_000_000L) / sampleRate
                            inBuf.put(readBuf, 0, aligned)
                            codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                            fedSamples += aligned / 2L
                            lastProgressMs = System.currentTimeMillis()
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                            lastProgressMs = System.currentTimeMillis()
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && outBuf != null && info.size > 0 && muxerStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer.writeSampleData(trackIndex, outBuf, info)
                                lastProgressMs = System.currentTimeMillis()
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val BIT_RATE_BPS = 32_000
        const val MAX_INPUT_BYTES = 8192
        const val STALL_TIMEOUT_MS = 15_000L
        const val CODEC_OPUS_OGG = "OPUS_OGG"
        const val CODEC_AAC_M4A = "AAC_M4A"
    }
}
