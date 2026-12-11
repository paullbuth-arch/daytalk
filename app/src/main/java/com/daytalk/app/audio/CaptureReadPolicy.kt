package com.daytalk.app.audio

/**
 * 24h 低功耗自适应读麦策略：
 * - 内部 AudioRecord 环形缓冲至少 1.0 秒，防止批量读取溢出；
 * - 息屏或 UI 未观察波形时：240 ms 批量读（8 × 30ms = 4.17 次/s），大幅降低 IPC/唤醒开销；
 * - 前台亮屏且 UI 正在渲染实时波形时：60 ms 读取（16.7 次/s），保证视觉流畅。
 */
object CaptureReadPolicy {
    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_SAMPLES_30MS = 480
    const val BATCH_READ_SAMPLES = 3_840       // 240 ms = 8 × 30 ms
    const val INTERACTIVE_READ_SAMPLES = 960   // 60 ms = 2 × 30 ms
    const val MIN_RING_BUFFER_SECONDS = 1

    fun readChunkSamples(screenInteractive: Boolean, waveformObserved: Boolean): Int =
        if (screenInteractive && waveformObserved) INTERACTIVE_READ_SAMPLES else BATCH_READ_SAMPLES

    fun recommendedBufferBytes(systemMinBufferBytes: Int, sampleRate: Int = SAMPLE_RATE_HZ, channels: Int = 1): Int {
        val oneSecondBytes = sampleRate * channels * 2 * MIN_RING_BUFFER_SECONDS
        return maxOf(systemMinBufferBytes, oneSecondBytes)
    }
}
