package com.daytalk.app.asr

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 纯 JVM 可测的重采样与单声道混音工具：
 * Android 平台 Opus 解码器 (c2.android.opus.decoder) 通常固定输出 48 kHz，
 * 必须正确降采到 16 kHz 单声道再喂给 SenseVoice / Zipformer，否则语速失真 3 倍。
 */
object PcmResampler {
    const val TARGET_SAMPLE_RATE = 16_000

    fun downmixAndResampleTo16k(
        interleaved: ShortArray,
        sampleCount: Int,
        srcSampleRate: Int,
        channelCount: Int,
    ): ShortArray {
        val ch = channelCount.coerceAtLeast(1)
        val srcFrames = sampleCount / ch
        if (srcFrames <= 0 || srcSampleRate <= 0) return ShortArray(0)

        val mono = if (ch == 1) {
            if (sampleCount == interleaved.size) interleaved else interleaved.copyOf(srcFrames)
        } else {
            ShortArray(srcFrames) { f ->
                var acc = 0
                val base = f * ch
                for (c in 0 until ch) {
                    acc += interleaved[base + c].toInt()
                }
                (acc / ch).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }

        if (srcSampleRate == TARGET_SAMPLE_RATE) return mono

        // 48k -> 16k 精确 3:1 盒式均值降采（抗混叠优于简单抽点）
        if (srcSampleRate == 48_000) {
            val outLen = mono.size / 3
            return ShortArray(outLen) { i ->
                val b = i * 3
                val avg = (mono[b].toInt() + mono[b + 1].toInt() + mono[b + 2].toInt()) / 3
                avg.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }

        val ratio = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val outLen = (mono.size / ratio).toInt().coerceAtLeast(1)
        return ShortArray(outLen) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, mono.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, mono.lastIndex)
            val frac = srcPos - idx0
            val sample = mono[idx0] * (1.0 - frac) + mono[idx1] * frac
            sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    fun shortToFloatPcm(pcm: ShortArray, offset: Int = 0, length: Int = pcm.size - offset): FloatArray {
        val len = length.coerceIn(0, (pcm.size - offset).coerceAtLeast(0))
        return FloatArray(len) { i -> pcm[offset + i] / 32768.0f }
    }

    /**
     * 针对远场/低电平手机录音的自适应 RMS 归一化 + 软限幅（纯 JVM 可测）：
     * - 将偏弱语音（如 -32 dBFS）平稳抬升至目标 -20 dBFS（最大增益 +18 dB），显著提升 ASR 清晰度；
     * - 低于 -52 dBFS 的纯底噪段不放大，避免把空调/风扇底噪拉大诱发幻觉；
     * - 采用 tanh 软限幅防削波失真。
     */
    fun normalizeSpeechForAsr(
        pcm: ShortArray,
        offset: Int = 0,
        length: Int = pcm.size - offset,
        targetRmsLinear: Float = 0.09f, // -21 dBFS
        noiseFloorLinear: Float = 0.0035f, // -49 dBFS，防止远场空调底噪被泵大
        maxGainLinear: Float = 4.5f, // +13 dB 温和增益，保护声学特征不失真
    ): FloatArray {
        val len = length.coerceIn(0, (pcm.size - offset).coerceAtLeast(0))
        if (len == 0) return FloatArray(0)
        val floats = FloatArray(len)
        var sumSq = 0.0
        for (i in 0 until len) {
            val v = pcm[offset + i] / 32768.0f
            floats[i] = v
            sumSq += v * v
        }
        val rms = kotlin.math.sqrt(sumSq / len).toFloat()
        if (rms < noiseFloorLinear || rms >= targetRmsLinear) {
            return floats
        }
        val gain = (targetRmsLinear / rms).coerceIn(1.0f, maxGainLinear)
        for (i in 0 until len) {
            val boosted = floats[i] * gain
            // 仅对接近满幅的尖峰做平滑软限幅
            floats[i] = if (kotlin.math.abs(boosted) > 0.85f) {
                kotlin.math.tanh(boosted.toDouble()).toFloat()
            } else {
                boosted
            }
        }
        return floats
    }

    /**
     * 判断音频片段是否包含有效语音能量（纯 JVM 可测）：
     * 过滤纯空调/环境底噪段，避免自回归 LLM-ASR（如 Qwen3-ASR）在纯底噪上产生复读幻觉。
     */
    fun hasUsableSpeech(
        pcm: ShortArray,
        offset: Int = 0,
        length: Int = pcm.size - offset,
        minPeakLinear: Float = 0.014f,       // ~ -37 dBFS 瞬时峰值
        minMaxFrameRmsLinear: Float = 0.0045f, // ~ -47 dBFS 20ms 帧最高 RMS
    ): Boolean {
        val len = length.coerceIn(0, (pcm.size - offset).coerceAtLeast(0))
        if (len < 320) return false
        var peak = 0f
        var maxFrameRms = 0f
        val frameSize = 320 // 20ms @ 16 kHz
        var pos = 0
        while (pos + frameSize <= len) {
            var sumSq = 0.0
            for (i in 0 until frameSize) {
                val v = pcm[offset + pos + i] / 32768.0f
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
                sumSq += v * v
            }
            val rms = kotlin.math.sqrt(sumSq / frameSize).toFloat()
            if (rms > maxFrameRms) maxFrameRms = rms
            pos += frameSize
        }
        return peak >= minPeakLinear && maxFrameRms >= minMaxFrameRmsLinear
    }
}

/**
 * 将本地封装的 .ogg (Opus) / .m4a (AAC) 录音文件解码为 16 kHz 单声道 PCM16，供本地 SenseVoice 识别。
 */
object AudioFileDecoder {

    fun decodeToMono16k(file: File): ShortArray {
        require(file.exists() && file.length() > 0L) { "音频文件不存在或为空: ${file.absolutePath}" }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || trackFormat == null) return ShortArray(0)

            extractor.selectTrack(audioTrackIdx)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var outputSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                48_000
            }
            var outputChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val rawPcmBytes = ByteArrayOutputStream(64 * 1024)
            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufInfo, timeoutUs)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufInfo.size > 0) {
                            val chunk = ByteArray(bufInfo.size)
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + bufInfo.size)
                            outBuf.get(chunk)
                            rawPcmBytes.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outputSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outputChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val bytes = rawPcmBytes.toByteArray()
            if (bytes.size < 2) return ShortArray(0)
            val sampleCount = bytes.size / 2
            val shorts = ShortArray(sampleCount)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return PcmResampler.downmixAndResampleTo16k(
                interleaved = shorts,
                sampleCount = sampleCount,
                srcSampleRate = outputSampleRate,
                channelCount = outputChannels,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
