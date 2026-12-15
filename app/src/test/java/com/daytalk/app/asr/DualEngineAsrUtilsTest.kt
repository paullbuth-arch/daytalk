package com.daytalk.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DualEngineAsrUtilsTest {

    @Test
    fun resamplerDownsamples48kMonoAndStereoTo16kAccurately() {
        // 48 kHz mono constant signal -> exact 3:1 length and value preserved
        val mono48 = ShortArray(4800) { 12000 }
        val outMono = PcmResampler.downmixAndResampleTo16k(mono48, mono48.size, 48_000, 1)
        assertEquals(1600, outMono.size)
        assertEquals(12000.toShort(), outMono[0])
        assertEquals(12000.toShort(), outMono.last())

        // 48 kHz stereo (L=10000, R=2000) -> mono average = 6000 at 16 kHz
        val stereo48 = ShortArray(9600) { idx -> if (idx % 2 == 0) 10000 else 2000 }
        val outStereo = PcmResampler.downmixAndResampleTo16k(stereo48, stereo48.size, 48_000, 2)
        assertEquals(1600, outStereo.size)
        assertEquals(6000.toShort(), outStereo[10])

        // 16 kHz mono pass-through
        val mono16 = ShortArray(320) { it.toShort() }
        val pass = PcmResampler.downmixAndResampleTo16k(mono16, mono16.size, 16_000, 1)
        assertEquals(320, pass.size)
        assertEquals(123.toShort(), pass[123])

        // 44.1 kHz linear resample ratio check
        val mono441 = ShortArray(4410) { 4000 }
        val out441 = PcmResampler.downmixAndResampleTo16k(mono441, mono441.size, 44_100, 1)
        assertTrue(out441.size in 1598..1602)
    }

    @Test
    fun shortToFloatPcmScalesWithinNormalizedRange() {
        val pcm = shortArrayOf(Short.MIN_VALUE, 0, 16384, Short.MAX_VALUE)
        val floats = PcmResampler.shortToFloatPcm(pcm)
        assertEquals(-1.0f, floats[0], 0.0001f)
        assertEquals(0.0f, floats[1], 0.0001f)
        assertEquals(0.5f, floats[2], 0.0001f)
        assertTrue(floats[3] in 0.999f..1.0f)
    }

    @Test
    fun normalizeSpeechBoostsQuietFarFieldSpeechWithoutAmplifyingSilence() {
        // Quiet far-field speech (~ -32 dBFS => rms ~0.025 => ~820 amplitude)
        val quietSpeech = ShortArray(1600) { i -> if (i % 2 == 0) 820 else -820 }
        val boosted = PcmResampler.normalizeSpeechForAsr(quietSpeech)
        val boostedRms = kotlin.math.sqrt(boosted.map { (it * it).toDouble() }.average()).toFloat()
        assertEquals(0.10f, boostedRms, 0.01f)
        assertTrue(boosted.all { kotlin.math.abs(it) <= 1.0f })

        // Pure noise floor (-60 dBFS => ~32 amplitude) must NOT be boosted
        val silence = ShortArray(1600) { i -> if (i % 2 == 0) 30 else -30 }
        val unchanged = PcmResampler.normalizeSpeechForAsr(silence)
        val unchangedRms = kotlin.math.sqrt(unchanged.map { (it * it).toDouble() }.average()).toFloat()
        assertTrue("Silence floor must remain quiet, got $unchangedRms", unchangedRms < 0.002f)

        // Energy speech gate must accept quiet far-field speech and reject pure ambient hiss
        assertTrue(PcmResampler.hasUsableSpeech(quietSpeech))
        assertTrue(!PcmResampler.hasUsableSpeech(silence))

        // Sparse far-field speech (~ -42 dBFS, 20% active + 80% silence) must pass gate and get active-frame boost
        val sparseFarField = ShortArray(3200) { i ->
            if (i < 640) {
                if (i % 2 == 0) 260 else -260
            } else {
                0
            }
        }
        assertTrue(PcmResampler.hasUsableSpeech(sparseFarField))
        val boostedSparse = PcmResampler.normalizeSpeechForAsr(sparseFarField)
        val activePeak = boostedSparse.take(640).maxOf { kotlin.math.abs(it) }
        assertTrue("Sparse far-field speech should be boosted significantly, got peak=$activePeak", activePeak > 0.04f)
    }

    @Test
    fun qnnProbeCachePersistsFailurePerBuildAndResetsOnEnvChange() {
        val dir = kotlin.io.path.createTempDirectory("dt_qnn_").toFile()
        try {
            val file = File(dir, "qnn_npu_probe_cache.properties")
            assertFalse(QnnNpuProbeCache.isDisabledInFile(file, "fp1|8"))
            QnnNpuProbeCache.markDisabledInFile(file, "fp1|8", "selinux_denied")
            assertTrue(QnnNpuProbeCache.isDisabledInFile(file, "fp1|8"))
            assertFalse(QnnNpuProbeCache.isDisabledInFile(file, "fp1|9"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamingFormatterCleansCjkSpacesWithoutBreakingEnglish() {
        assertEquals("你好世界", StreamingTextFormatter.cleanBilingualText("你 好 世 界"))
        assertEquals("今天打开 DayTalk test 模式", StreamingTextFormatter.cleanBilingualText("今 天 打 开 DayTalk   test 模 式"))
        assertEquals("是啊，所以唯一是这个，你要做，了解到。", StreamingTextFormatter.cleanBilingualText("是啊， 所以唯一是这个， 你要做， 了解到。"))
        assertEquals("", StreamingTextFormatter.cleanBilingualText("   "))
    }

    @Test
    fun senseVoiceCleanerStripsControlTagsAndDeduplicatesOverlap() {
        val raw = "<|zh|><|NEUTRAL|><|Speech|><|withitn|> 今天 下午 三点开会，记得带方案。"
        assertEquals("今天下午三点开会，记得带方案。", SenseVoiceTextCleaner.clean(raw))
        assertEquals("商业体系不完整。", SenseVoiceTextCleaner.clean("language Chinese<asr_text>商业体系不完整。"))

        // Punctuation-only & standalone 1-char noise hallucinations must be discarded
        assertEquals("", SenseVoiceTextCleaner.clean("。"))
        assertEquals("", SenseVoiceTextCleaner.clean(" . , ! "))
        assertEquals("", SenseVoiceTextCleaner.clean("我。"))
        assertEquals("", SenseVoiceTextCleaner.clean("OOO。"))
        assertEquals("", SenseVoiceTextCleaner.clean("Yeah.", spanDurationMs = 800L))
        assertEquals("Yeah.", SenseVoiceTextCleaner.clean("Yeah.", spanDurationMs = 3_000L))
        assertEquals("好的。", SenseVoiceTextCleaner.clean("好的。"))

        // Autoregressive LLM-ASR repetition loop on ambient noise must be completely discarded
        val fullNoiseLoop = "哦，看，应该有好多东西。你好，我应该点一下。" + "嗯，有三五个人。".repeat(15) + "嗯，有三五"
        assertEquals("", SenseVoiceTextCleaner.clean(fullNoiseLoop))

        // Trailing repetition loop after real speech must trim the garbage tail while preserving real speech
        val trailingLoop = "今天下午我们把商业体系和端侧语音方案都敲定了，下周二直接灰度验证。" + "嗯好的".repeat(6)
        assertEquals("今天下午我们把商业体系和端侧语音方案都敲定了，下周二直接灰度验证。", SenseVoiceTextCleaner.clean(trailingLoop))

        // Natural emphatic speech must NOT be falsely stripped
        val natural = "好好好，明天见，不要忘了带电脑和充电器。"
        assertEquals(natural, SenseVoiceTextCleaner.clean(natural))

        // Brief leading stutter must be trimmed without wiping the real sentence
        val leadingStutter = "嗯好的".repeat(4) + "明天下午三点把报价单和样品发给客户确认。"
        assertEquals("明天下午三点把报价单和样品发给客户确认。", SenseVoiceTextCleaner.clean(leadingStutter))

        val trimmed = SenseVoiceTextCleaner.trimLeadingOverlap("今天下午三点开会", "三点开会讨论固件方案")
        assertEquals("讨论固件方案", trimmed)

        val noOverlap = SenseVoiceTextCleaner.trimLeadingOverlap("上午去跑步", "下午去开会")
        assertEquals("下午去开会", noOverlap)
    }
}
