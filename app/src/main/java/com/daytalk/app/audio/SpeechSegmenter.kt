package com.daytalk.app.audio

/**
 * 前端人声分段状态机（校准版省电监听档核心）：
 * - 1.0s 零装箱环形预缓冲（起句首字零漏录）
 * - 最小有效人声 1.0s（低于丢弃，防止咳嗽/按键误触发写盘）
 * - 结束静默 2.0s 封口
 * - 单段硬切上限 5 分钟（无缝保留 1.0s 重叠进下一段）
 *
 * 与底层磁盘/编码解耦，通过 Sink 回调流出事件，便于纯 JVM 单元测试与高保真/省电双档复用。
 */
class SpeechSegmenter(
    private val sampleRate: Int = 16_000,
    private val preRollSamples: Int = 16_000,        // 1.0s
    private val minSpeechSamples: Int = 16_000,      // 1.0s
    private val endSilenceSamples: Int = 32_000,     // 2.0s
    private val maxSegmentSamples: Int = 5 * 60 * 16_000, // 5 min
    private val sink: Sink,
) {
    interface Sink {
        fun onSegmentOpen(startEpochMs: Long)
        fun onSegmentPcm(samples: ShortArray, offset: Int, length: Int, playbackSamples: Int)
        fun onSegmentConfirmed(voicedSamples: Int)
        fun onSegmentClose(endEpochMs: Long, totalSamples: Int, voicedSamples: Int, playbackSamples: Int, confirmed: Boolean)
    }

    private val preRoll = PcmRingBuffer(preRollSamples)
    private val drainScratch = ShortArray(preRollSamples)

    private var active = false
    private var confirmed = false
    private var segmentStartMs = 0L
    private var totalSamples = 0
    private var voicedSamples = 0
    private var playbackSamples = 0
    private var trailingSilenceSamples = 0

    fun isActive(): Boolean = active

    /**
     * 喂入一帧（通常 512 samples = 32ms，与 Silero VAD 严格对齐）与对应的 VAD 判定结果。
     */
    fun acceptFrame(
        samples: ShortArray,
        offset: Int,
        length: Int,
        frameStartEpochMs: Long,
        isSpeech: Boolean,
        isPlayback: Boolean,
    ) {
        if (length <= 0) return

        if (!active) {
            if (!isSpeech) {
                preRoll.push(samples, offset, length, isPlayback)
                return
            }
            // 人声触发：打开新段并先倾倒 1.0s 预缓冲
            val preCount = preRoll.availableSamples()
            val preDurationMs = (preCount * 1000L) / sampleRate
            segmentStartMs = frameStartEpochMs - preDurationMs
            active = true
            confirmed = false
            totalSamples = 0
            voicedSamples = 0
            playbackSamples = 0
            trailingSilenceSamples = 0
            sink.onSegmentOpen(segmentStartMs)

            if (preCount > 0) {
                val drained = preRoll.drainInto(drainScratch)
                sink.onSegmentPcm(drainScratch, 0, drained.sampleCount, drained.playbackSamples)
                totalSamples += drained.sampleCount
                playbackSamples += drained.playbackSamples
            }
        }

        // 活跃态：写入当前帧并更新人声/尾静默计数
        val pbCount = if (isPlayback) length else 0
        sink.onSegmentPcm(samples, offset, length, pbCount)
        totalSamples += length
        playbackSamples += pbCount

        // 同步向环形预缓冲写入最后 1.0s，便于 5 分钟硬切时零损携带 1.0s 重叠
        preRoll.push(samples, offset, length, isPlayback)

        if (isSpeech) {
            voicedSamples += length
            trailingSilenceSamples = 0
            if (!confirmed && voicedSamples >= minSpeechSamples) {
                confirmed = true
                sink.onSegmentConfirmed(voicedSamples)
            }
        } else {
            trailingSilenceSamples += length
        }

        val frameEndMs = frameStartEpochMs + (length * 1000L) / sampleRate
        when {
            trailingSilenceSamples >= endSilenceSamples -> {
                closeCurrent(frameEndMs, carryOverlap = false)
            }
            totalSamples >= maxSegmentSamples -> {
                // 5 分钟硬切：封口当前段，并立刻用 preRoll 里的 1.0s 重叠开启下一段
                closeCurrent(frameEndMs, carryOverlap = true)
            }
        }
    }

    /**
     * 强制封口当前活跃段（用于暂停、切换模式、服务停止或系统静音）。
     */
    fun flush(nowEpochMs: Long) {
        if (active) {
            closeCurrent(nowEpochMs, carryOverlap = false)
        }
        preRoll.clear()
    }

    private fun closeCurrent(endEpochMs: Long, carryOverlap: Boolean) {
        val wasConfirmed = confirmed
        sink.onSegmentClose(
            endEpochMs = endEpochMs,
            totalSamples = totalSamples,
            voicedSamples = voicedSamples,
            playbackSamples = playbackSamples,
            confirmed = wasConfirmed,
        )
        active = false
        confirmed = false
        totalSamples = 0
        voicedSamples = 0
        playbackSamples = 0
        trailingSilenceSamples = 0

        if (!carryOverlap) {
            preRoll.clear()
        }
    }
}
