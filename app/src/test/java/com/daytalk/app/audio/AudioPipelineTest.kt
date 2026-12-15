package com.daytalk.app.audio

import android.media.AudioManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPipelineTest {

    @Test
    fun batchClockEliminatesWallClockJitter() {
        val clock = PcmBatchClock(16_000)
        // 首帧在 t=10_240ms 完成 240ms (3840 samples) 批量读 -> 锚定起点 10_000ms
        val t0 = clock.advance(3_840, 10_240L)
        assertEquals(10_000L, t0)
        // 即使系统挂钟抖动了 +95ms，纯采样时钟仍严格推进 240ms -> 10_240ms
        val t1 = clock.advance(3_840, 10_575L)
        assertEquals(10_240L, t1)
        repeat(998) { clock.advance(3_840, 999_999L) }
        assertEquals(10_000L + 1000L * 240L, clock.currentEpochMs())
    }

    @Test
    fun ringBufferWrapsWithoutBoxingAndTracksPlayback() {
        val ring = PcmRingBuffer(capacitySamples = 6)
        ring.push(shortArrayOf(1, 2, 3, 4), 0, 4, isPlayback = false)
        ring.push(shortArrayOf(5, 6, 7, 8), 0, 4, isPlayback = true)
        assertEquals(6, ring.availableSamples())

        val out = ShortArray(6)
        val res = ring.drainInto(out)
        assertEquals(6, res.sampleCount)
        assertEquals(4, res.playbackSamples)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7, 8), out)
        assertEquals(0, ring.availableSamples())
    }

    @Test
    fun speechSegmenterCarriesPreRollAndDiscardsShortBursts() {
        val closed = mutableListOf<Triple<Int, Int, Boolean>>()
        val seg = SpeechSegmenter(
            sampleRate = 16_000,
            preRollSamples = 1_000,
            minSpeechSamples = 2_000,
            endSilenceSamples = 1_500,
            maxSegmentSamples = 10_000,
            sink = object : SpeechSegmenter.Sink {
                override fun onSegmentOpen(startEpochMs: Long) = Unit
                override fun onSegmentPcm(samples: ShortArray, offset: Int, length: Int, playbackSamples: Int) = Unit
                override fun onSegmentConfirmed(voicedSamples: Int) = Unit
                override fun onSegmentClose(
                    endEpochMs: Long,
                    totalSamples: Int,
                    voicedSamples: Int,
                    playbackSamples: Int,
                    confirmed: Boolean,
                ) {
                    closed.add(Triple(totalSamples, voicedSamples, confirmed))
                }
            },
        )
        val frame = ShortArray(500) { 100 }
        // 1) 500ms 静音预缓冲 + 500ms 短促咳嗽 + 1500ms 静音 -> 应被丢弃 (confirmed=false)
        seg.acceptFrame(frame, 0, 500, 0L, isSpeech = false, isPlayback = false)
        seg.acceptFrame(frame, 0, 500, 31L, isSpeech = true, isPlayback = false)
        repeat(3) { idx ->
            seg.acceptFrame(frame, 0, 500, 62L + idx * 31L, isSpeech = false, isPlayback = false)
        }
        assertEquals(1, closed.size)
        assertFalse(closed[0].third)

        // 2) 1000ms 预缓冲 + 2000ms 有效人声 + 1500ms 尾静默 -> 确认封口且携带预缓冲
        repeat(2) { seg.acceptFrame(frame, 0, 500, 1000L + it * 31L, isSpeech = false, isPlayback = false) }
        repeat(4) { seg.acceptFrame(frame, 0, 500, 1062L + it * 31L, isSpeech = true, isPlayback = false) }
        repeat(3) { seg.acceptFrame(frame, 0, 500, 1200L + it * 31L, isSpeech = false, isPlayback = false) }
        assertEquals(2, closed.size)
        assertTrue(closed[1].third)
        assertEquals(2_000, closed[1].second)
        assertEquals(1_000 + 2_000 + 1_500, closed[1].first)
    }

    @Test
    fun zeroPcmWatchdogEscalatesAfterThreeStrikesAndResetsOnNonZero() {
        val wd = ZeroPcmWatchdog(zeroLimitMs = 1000L, alertAfterStrikes = 3, normalRetryMs = 3_000L, backoffRetryMs = 60_000L)
        val zeros = ShortArray(480)
        val voice = ShortArray(480) { 42 }

        // 静音状态下绝不误报
        assertEquals(ZeroPcmWatchdog.Action.OK, wd.onBatch(zeros, 480, 2000L, isSilenced = true))

        // 第 1、2 次触发普通重开
        assertEquals(ZeroPcmWatchdog.Action.REOPEN_MIC, wd.onBatch(zeros, 480, 1000L, isSilenced = false))
        assertEquals(3_000L, wd.recommendedRetryDelayMs())
        assertEquals(ZeroPcmWatchdog.Action.REOPEN_MIC, wd.onBatch(zeros, 480, 1000L, isSilenced = false))
        // 第 3 次升级告警并退避至 60s
        assertEquals(ZeroPcmWatchdog.Action.REOPEN_AND_ALERT_SILENT_MIC, wd.onBatch(zeros, 480, 1000L, isSilenced = false))
        assertEquals(60_000L, wd.recommendedRetryDelayMs())

        // 收到任意非零样本后彻底清零计数
        assertEquals(ZeroPcmWatchdog.Action.OK, wd.onBatch(voice, 480, 30L, isSilenced = false))
        assertEquals(0, wd.strikeCount())
        assertEquals(3_000L, wd.recommendedRetryDelayMs())

        // 模拟蓝牙 SCO 未激活时输出的 ±2 级极低死流：应被识别为无声并触发重开
        val deadDither = ShortArray(480) { i -> if (i % 2 == 0) 2 else -2 }
        assertEquals(ZeroPcmWatchdog.Action.REOPEN_MIC, wd.onBatch(deadDither, 480, 1000L, isSilenced = false))
    }

    @Test
    fun playbackMonitorClassifiesCellularVoipAndNormalAudioModes() {
        assertEquals(CallAudioState.NONE, PlaybackMonitor.classifyAudioMode(AudioManager.MODE_NORMAL))
        assertEquals(CallAudioState.CELLULAR_CALL, PlaybackMonitor.classifyAudioMode(AudioManager.MODE_IN_CALL))
        assertEquals(CallAudioState.CELLULAR_CALL, PlaybackMonitor.classifyAudioMode(AudioManager.MODE_RINGTONE))
        assertEquals(CallAudioState.VOIP_CALL, PlaybackMonitor.classifyAudioMode(AudioManager.MODE_IN_COMMUNICATION))
    }
}
