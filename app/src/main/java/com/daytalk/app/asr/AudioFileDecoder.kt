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
     * 针对远场/低电平手机录音的高通去低频隆隆声 + 自适应 RMS 归一化 + 软限幅（纯 JVM 可测）：
     * - 先经 80 Hz 一阶高通滤波去除口袋摩擦、桌面共振与空调低频嗡声，避免低频干扰拉偏电平估算；
     * - 基于 20ms 活跃语音帧估算人声电平，避免前后静音拖低整段 RMS 导致远场轻声漏放大；
     * - 将远场弱语音（-32~-50 dBFS）平稳抬升至目标 -20 dBFS（最大增益 +20 dB），显著提升远场清晰度；
     * - 低于 -55 dBFS 的纯底噪段不放大，避免把底噪拉大诱发幻觉；
     * - 接近满幅处采用平滑 tanh 软限幅防削波失真。
     */
    fun normalizeSpeechForAsr(
        pcm: ShortArray,
        offset: Int = 0,
        length: Int = pcm.size - offset,
        targetRmsLinear: Float = 0.095f, // ~ -20.5 dBFS
        noiseFloorLinear: Float = 0.0018f, // ~ -55 dBFS，与 Silero VAD 对齐，避免漏放大远场弱语音
        maxGainLinear: Float = 10.0f, // +20 dB 增益上限，兼顾 2–4 米远场轻声与声学保真
    ): FloatArray {
        val len = length.coerceIn(0, (pcm.size - offset).coerceAtLeast(0))
        if (len == 0) return FloatArray(0)
        val floats = FloatArray(len)
        // 80 Hz 一阶高通滤波（fs=16 kHz, alpha=0.969）：滤除 DC 偏置与低频底噪，完全保留 120Hz~8kHz 人声
        val hpAlpha = 0.969f
        var prevX = pcm[offset] / 32768.0f
        var prevY = 0f
        var sumSq = 0.0
        for (i in 0 until len) {
            val x = pcm[offset + i] / 32768.0f
            val y = hpAlpha * (prevY + x - prevX)
            prevX = x
            prevY = y
            floats[i] = y
            sumSq += y * y
        }
        val globalRms = kotlin.math.sqrt(sumSq / len).toFloat()

        // 按 20ms 帧统计有效人声帧 RMS，避免长静音尾拖低整段均值
        val frameSize = 320
        var activeMeanSqSum = 0.0
        var activeFrames = 0
        val floorSq = noiseFloorLinear.toDouble() * noiseFloorLinear.toDouble()
        var pos = 0
        while (pos + frameSize <= len) {
            var fSumSq = 0.0
            for (i in 0 until frameSize) {
                val v = floats[pos + i].toDouble()
                fSumSq += v * v
            }
            val fMeanSq = fSumSq / frameSize
            if (fMeanSq >= floorSq) {
                activeMeanSqSum += fMeanSq
                activeFrames++
            }
            pos += frameSize
        }

        val effectiveRms = if (activeFrames > 0) {
            kotlin.math.sqrt(activeMeanSqSum / activeFrames).toFloat()
        } else {
            globalRms
        }
        if (effectiveRms < noiseFloorLinear || effectiveRms >= targetRmsLinear) {
            return floats
        }
        val gain = (targetRmsLinear / effectiveRms).coerceIn(1.0f, maxGainLinear)
        for (i in 0 until len) {
            val boosted = floats[i] * gain
            val absV = kotlin.math.abs(boosted)
            // 超过 0.82 时做平滑软限幅，保留动态范围且绝不硬削波
            floats[i] = if (absV > 0.82f) {
                val sign = if (boosted >= 0f) 1f else -1f
                sign * (0.82f + 0.16f * kotlin.math.tanh(((absV - 0.82f) / 0.16f).toDouble()).toFloat())
            } else {
                boosted
            }
        }
        return floats
    }

    /**
     * 估算音频片段信噪比（dB，纯 JVM 可测）：
     * - 统计 20ms 帧 RMS，以 15 分位近似环境底噪、90 分位近似说话人声；
     * - 用于自适应降噪门控：安静近场语音（SNR >= 18 dB）跳过神经网络降噪，避免引入频谱失真拉高 CER；
     *   嘈杂/远场语音（SNR < 18 dB）才启用 DPDFNet / GTCRN 降噪。
     */
    fun estimateSpeechSnrDb(
        pcm: ShortArray,
        offset: Int = 0,
        length: Int = pcm.size - offset,
    ): Float {
        val len = length.coerceIn(0, (pcm.size - offset).coerceAtLeast(0))
        val frameSize = 320
        val frameCount = len / frameSize
        if (frameCount < 5) return 12.0f

        val rmsList = FloatArray(frameCount)
        val hpAlpha = 0.969f
        var prevX = pcm[offset] / 32768.0f
        var prevY = 0f
        for (f in 0 until frameCount) {
            var sumSq = 0.0
            val base = offset + f * frameSize
            for (i in 0 until frameSize) {
                val x = pcm[base + i] / 32768.0f
                val y = hpAlpha * (prevY + x - prevX)
                prevX = x
                prevY = y
                sumSq += y * y
            }
            rmsList[f] = kotlin.math.sqrt(sumSq / frameSize).toFloat()
        }
        rmsList.sort()
        val noiseIdx = ((frameCount - 1) * 0.15f).toInt().coerceIn(0, frameCount - 1)
        val speechIdx = ((frameCount - 1) * 0.90f).toInt().coerceIn(0, frameCount - 1)
        val noiseRms = rmsList[noiseIdx].coerceAtLeast(1e-5f)
        val speechRms = rmsList[speechIdx].coerceAtLeast(1e-5f)
        val snrDb = (20.0 * kotlin.math.log10((speechRms / noiseRms).toDouble())).toFloat()
        return snrDb.coerceIn(-10f, 60f)
    }

    const val CLEAN_SPEECH_SKIP_DENOISE_SNR_DB = 18.0f

    fun shouldApplyDenoiser(snrDb: Float): Boolean = snrDb < CLEAN_SPEECH_SKIP_DENOISE_SNR_DB

    /**
     * 判断音频片段是否包含有效语音能量（纯 JVM 可测）：
     * 阈值与 SileroVadEngine（-54 dBFS）对齐，兼顾远场轻声说话与纯空调底噪拦截。
     */
    fun hasUsableSpeech(
        pcm: ShortArray,
        offset: Int = 0,
        length: Int = pcm.size - offset,
        minPeakLinear: Float = 0.006f,        // ~ -44 dBFS 瞬时峰值
        minMaxFrameRmsLinear: Float = 0.0020f, // ~ -54 dBFS 20ms 帧最高 RMS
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
