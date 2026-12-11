package com.daytalk.app.audio

/**
 * 零装箱原始 ShortArray 环形预缓冲（默认 1.0 秒 = 16,000 samples），
 * 同步记录对应样本是否处于本机外放期间，彻底消除热路径上的 Short 装箱与 GC 抖动。
 */
class PcmRingBuffer(val capacitySamples: Int = DEFAULT_PRE_ROLL_SAMPLES) {
    private val pcm = ShortArray(capacitySamples)
    private val playbackFlags = BooleanArray(capacitySamples)
    private var writePos = 0
    private var size = 0

    fun availableSamples(): Int = size

    fun push(samples: ShortArray, offset: Int, length: Int, isPlayback: Boolean) {
        if (length <= 0) return
        val start = if (length >= capacitySamples) offset + length - capacitySamples else offset
        val count = minOf(length, capacitySamples)
        if (length >= capacitySamples) {
            System.arraycopy(samples, start, pcm, 0, capacitySamples)
            playbackFlags.fill(isPlayback)
            writePos = 0
            size = capacitySamples
            return
        }
        val firstPart = minOf(count, capacitySamples - writePos)
        System.arraycopy(samples, start, pcm, writePos, firstPart)
        playbackFlags.fill(isPlayback, writePos, writePos + firstPart)
        val secondPart = count - firstPart
        if (secondPart > 0) {
            System.arraycopy(samples, start + firstPart, pcm, 0, secondPart)
            playbackFlags.fill(isPlayback, 0, secondPart)
        }
        writePos = (writePos + count) % capacitySamples
        size = minOf(capacitySamples, size + count)
    }

    /**
     * 按时间先后顺序将全部预缓冲内容拷贝到外部回调缓冲区，返回实际导出的样本数及外放样本数。
     */
    fun drainInto(targetPcm: ShortArray): DrainResult {
        val count = minOf(size, targetPcm.size)
        if (count == 0) return DrainResult(0, 0)
        val readStart = (writePos - size + capacitySamples) % capacitySamples
        val firstPart = minOf(count, capacitySamples - readStart)
        System.arraycopy(pcm, readStart, targetPcm, 0, firstPart)
        var playbackSamples = 0
        for (i in readStart until readStart + firstPart) {
            if (playbackFlags[i]) playbackSamples++
        }
        val secondPart = count - firstPart
        if (secondPart > 0) {
            System.arraycopy(pcm, 0, targetPcm, firstPart, secondPart)
            for (i in 0 until secondPart) {
                if (playbackFlags[i]) playbackSamples++
            }
        }
        clear()
        return DrainResult(sampleCount = count, playbackSamples = playbackSamples)
    }

    fun clear() {
        writePos = 0
        size = 0
    }

    data class DrainResult(val sampleCount: Int, val playbackSamples: Int)

    companion object {
        const val DEFAULT_PRE_ROLL_SAMPLES = 16_000 // 1.0 秒 @ 16 kHz
    }
}
