package com.daytalk.app.audio

/**
 * 纯采样计数时钟：仅在首帧完成读取时锚定一次系统挂钟时间，
 * 后续时间戳严格按累计 16 kHz 采样点数推进，消除批量读麦导致的挂钟抖动与漂移。
 */
class PcmBatchClock(private val sampleRate: Int = SAMPLE_RATE_HZ) {
    private var anchorEpochMs: Long = UNSET
    private var emittedSamples: Long = 0L

    fun isAnchored(): Boolean = anchorEpochMs != UNSET

    /**
     * 给定本次批量读完时刻与样本数，返回本批次首样本对应的精确时间戳（毫秒），并推进内部计数。
     */
    fun advance(batchSampleCount: Int, readCompleteEpochMs: Long): Long {
        require(batchSampleCount > 0) { "batchSampleCount must be > 0" }
        if (anchorEpochMs == UNSET) {
            val batchDurationMs = (batchSampleCount * 1000L) / sampleRate
            anchorEpochMs = readCompleteEpochMs - batchDurationMs
        }
        val batchStartMs = anchorEpochMs + (emittedSamples * 1000L) / sampleRate
        emittedSamples += batchSampleCount
        return batchStartMs
    }

    fun currentEpochMs(): Long {
        if (anchorEpochMs == UNSET) return 0L
        return anchorEpochMs + (emittedSamples * 1000L) / sampleRate
    }

    fun reset() {
        anchorEpochMs = UNSET
        emittedSamples = 0L
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        private const val UNSET = Long.MIN_VALUE
    }
}
