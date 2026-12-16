package com.daytalk.app.asr

import com.daytalk.app.core.AsrDailyProfile
import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.data.VoiceprintSampleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class AsrUpgradeRoutingTest {

    private val allOfflineInstalled = setOf(
        LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id,
        LocalAsrModelCatalog.FUNASR_NANO_INT8.id,
        LocalAsrModelCatalog.QWEN3_ASR_0_6B.id,
        LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
        LocalAsrModelCatalog.SENSEVOICE_CPU.id,
    )

    @Test
    fun ecoProfilePrefersNpuByDefaultAndSwitchesToCpuWhenRequested() {
        val npuChoice = LocalAsrModelCatalog.selectDailyOfflineSpecId(
            profile = AsrDailyProfile.ECO_NPU,
            preferQnnNpu = true,
            hasQnnRuntime = true,
            installedIds = allOfflineInstalled,
        )
        assertEquals(LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id, npuChoice)

        val cpuChoice = LocalAsrModelCatalog.selectDailyOfflineSpecId(
            profile = AsrDailyProfile.ECO_NPU,
            preferQnnNpu = false,
            hasQnnRuntime = true,
            installedIds = allOfflineInstalled,
        )
        assertEquals(LocalAsrModelCatalog.SENSEVOICE_CPU.id, cpuChoice)

        val fallbackChoice = LocalAsrModelCatalog.selectDailyOfflineSpecId(
            profile = AsrDailyProfile.ECO_NPU,
            preferQnnNpu = true,
            hasQnnRuntime = true,
            installedIds = allOfflineInstalled,
            npuFallbackDisabled = true,
        )
        assertEquals(LocalAsrModelCatalog.SENSEVOICE_CPU.id, fallbackChoice)
    }

    @Test
    fun dialectAndQualityProfilesPickExpectedEngines() {
        val dialectChoice = LocalAsrModelCatalog.selectDailyOfflineSpecId(
            profile = AsrDailyProfile.DIALECT_FUNASR,
            preferQnnNpu = true,
            hasQnnRuntime = true,
            installedIds = allOfflineInstalled,
        )
        assertEquals(LocalAsrModelCatalog.FUNASR_NANO_INT8.id, dialectChoice)

        val qualityChoice = LocalAsrModelCatalog.selectDailyOfflineSpecId(
            profile = AsrDailyProfile.QUALITY_QWEN3,
            preferQnnNpu = true,
            hasQnnRuntime = true,
            installedIds = allOfflineInstalled,
        )
        assertEquals(LocalAsrModelCatalog.QWEN3_ASR_0_6B.id, qualityChoice)
    }

    @Test
    fun localRefinePrioritizesQwen3Asr17BThenFallbacks() {
        assertEquals(
            LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
            LocalAsrModelCatalog.selectLocalRefineSpecId(allOfflineInstalled),
        )
        assertEquals(
            LocalAsrModelCatalog.FUNASR_NANO_INT8.id,
            LocalAsrModelCatalog.selectLocalRefineSpecId(allOfflineInstalled - LocalAsrModelCatalog.QWEN3_ASR_1_7B.id),
        )
        assertEquals(
            LocalAsrModelCatalog.QWEN3_ASR_0_6B.id,
            LocalAsrModelCatalog.selectLocalRefineSpecId(
                setOf(LocalAsrModelCatalog.QWEN3_ASR_0_6B.id, LocalAsrModelCatalog.SENSEVOICE_CPU.id),
            ),
        )
    }

    @Test
    fun speakerPrecheckSkipsShortAndSingleSpeakerClipsButTriggersMultiSpeaker() {
        fun vec(rad: Float): FloatArray = VoiceprintMatcher.l2Normalize(floatArrayOf(cos(rad), sin(rad), 0f, 0f))

        // Too short (< 4.5s) -> skip even if embeddings differ
        assertFalse(SpeakerPrecheck.shouldRunDiarization(3_000L, listOf(vec(0f), vec(1.5f))))

        // Same speaker (cos(0.2) ≈ 0.98 >= 0.55) -> skip
        assertFalse(SpeakerPrecheck.shouldRunDiarization(15_000L, listOf(vec(0.0f), vec(0.15f), vec(0.20f))))

        // Two distinct speakers (cos(1.3) ≈ 0.267 < 0.55) -> run Pyannote
        assertTrue(SpeakerPrecheck.shouldRunDiarization(15_000L, listOf(vec(0.0f), vec(0.10f), vec(1.30f))))
    }

    @Test
    fun diarizationMatcherAlignsTurnsAndLabelsKnownPlusAnonymousSpeakers() {
        val turns = listOf(
            DiarizationTurn(0L, 4_000L, clusterId = 0),
            DiarizationTurn(4_200L, 9_500L, clusterId = 1),
        )
        assertEquals(0, DiarizationMatcher.dominantClusterForWindow(turns, 500L, 3_500L))
        assertEquals(1, DiarizationMatcher.dominantClusterForWindow(turns, 3_800L, 8_000L))
        assertNull(DiarizationMatcher.dominantClusterForWindow(turns, 10_000L, 12_000L))

        val owner = SpeakerEntity(id = 1L, name = "我", isOwner = true)
        val ownerVec = VoiceprintMatcher.l2Normalize(floatArrayOf(1f, 0f, 0f, 0f))
        val guestVec = VoiceprintMatcher.l2Normalize(floatArrayOf(0f, 1f, 0f, 0f))
        val sample = VoiceprintSampleEntity(
            id = 10L,
            speakerId = 1L,
            sourceId = "builtin_mic",
            embeddingBlob = VoiceprintMatcher.encodeEmbedding(ownerVec),
            durationMs = 5_000L,
            trustedManual = true,
        )

        val resolved = DiarizationMatcher.resolveClusterLabels(
            clusterEmbeddings = mapOf(0 to ownerVec, 1 to guestVec),
            trustedSamples = listOf(sample),
            speakersById = mapOf(1L to owner),
            sourceId = "builtin_mic",
        )
        assertEquals("我", resolved[0]?.speakerName)
        assertEquals(1L, resolved[0]?.speakerId)
        assertEquals("对话人 A", resolved[1]?.speakerName)
        assertNull(resolved[1]?.speakerId)
    }

    @Test
    fun starterPackModelsAreDownloadableWithMultiMirrorAndTinyModelsAreBundled() {
        assertTrue(LocalAsrModelCatalog.GTCRN_DENOISER.bundled)
        assertTrue(LocalAsrModelCatalog.PYANNOTE_SEG_3_0.bundled)
        assertEquals(2, LocalAsrModelCatalog.recommendedSpecs().size)
        assertTrue(LocalAsrModelCatalog.recommendedSpecs().all { it.downloadable })

        // Every single ASR spec (including QNN 30s) must be 1-click downloadable with valid multi-mirror URLs
        for (spec in LocalAsrModelCatalog.allSpecs()) {
            assertTrue("Spec ${spec.id} must be downloadable", spec.downloadable)
            assertTrue("Spec ${spec.id} must declare files", spec.files.isNotEmpty())
            for (f in spec.files) {
                val urls = f.candidateUrls()
                assertTrue("File ${f.relativePath} must have >=1 URL", urls.isNotEmpty())
                assertFalse("Primary mirror must not depend solely on hf-mirror for ${f.relativePath}", urls.first().contains("hf-mirror.com"))
            }
        }

        val svModelUrls = LocalAsrModelCatalog.SENSEVOICE_CPU.files.first { it.relativePath.endsWith(".onnx") }.candidateUrls()
        assertTrue("SenseVoice CPU should prefer ModelScope mirror first", svModelUrls.first().contains("modelscope.cn"))
        assertTrue("SenseVoice CPU should have >= 3 fallback mirrors", svModelUrls.size >= 3)

        val funAsrUrls = LocalAsrModelCatalog.FUNASR_NANO_INT8.files.first().candidateUrls()
        assertTrue("Fun-ASR-Nano should prefer ModelScope mirror first", funAsrUrls.first().contains("modelscope.cn"))

        val zfUrls = LocalAsrModelCatalog.STREAMING_ZIPFORMER_ZH_EN.files.first().candidateUrls()
        assertTrue("Zipformer should prefer ModelScope mirror first", zfUrls.first().contains("modelscope.cn"))

        val qnnUrls = LocalAsrModelCatalog.SENSEVOICE_QNN_30S.files.last().candidateUrls()
        assertTrue("QNN 30s should point to DayTalk GitHub Release models-assets-v1", qnnUrls.any { it.contains("paullbuth-arch/daytalk/releases/download/models-assets-v1") })

        val fireRedUrls = LocalAsrModelCatalog.FIRERED_ASR_L.files.first().candidateUrls()
        assertTrue("FireRedASR-L should prefer ModelScope mirror first", fireRedUrls.first().contains("modelscope.cn"))

        val dpdfUrls = LocalAsrModelCatalog.DPDFNET_DENOISER.files.first().candidateUrls()
        assertTrue("DPDFNet-4 should have >=3 fallback mirrors", dpdfUrls.size >= 3)

        // Experimental QNN model must not sit in recommended starter pack
        assertFalse(LocalAsrModelCatalog.SENSEVOICE_QNN_30S in LocalAsrModelCatalog.recommendedSpecs())
    }

    @Test
    fun mandarinFireRedProfileAndRefineRoutingWorkCorrectly() {
        val withFireRed = allOfflineInstalled + LocalAsrModelCatalog.FIRERED_ASR_L.id
        assertEquals(
            LocalAsrModelCatalog.FIRERED_ASR_L.id,
            LocalAsrModelCatalog.selectDailyOfflineSpecId(
                profile = AsrDailyProfile.MANDARIN_FIRERED,
                preferQnnNpu = true,
                hasQnnRuntime = true,
                installedIds = withFireRed,
            ),
        )
        assertEquals(
            LocalAsrModelCatalog.FIRERED_ASR_L.id,
            LocalAsrModelCatalog.selectLocalRefineSpecId(withFireRed - LocalAsrModelCatalog.QWEN3_ASR_1_7B.id),
        )
    }

    @Test
    fun snrGateSkipsCleanSpeechAndEnablesDenoiserForNoisyFarField() {
        // 2s clean audio: 0.5s silence + 1.5s clear 400Hz tone -> high SNR (>= 18 dB) -> skip denoiser
        val clean = ShortArray(32_000) { i ->
            if (i < 8_000) 0 else (kotlin.math.sin(2.0 * Math.PI * 400.0 * i / 16_000.0) * 6000.0).toInt().toShort()
        }
        val cleanSnr = PcmResampler.estimateSpeechSnrDb(clean)
        assertTrue("Clean speech SNR should be >= 18 dB, got $cleanSnr", cleanSnr >= 18f)
        assertFalse(PcmResampler.shouldApplyDenoiser(cleanSnr))

        // 2s noisy far-field audio: steady 400Hz hum + slightly louder speech -> low SNR (< 18 dB) -> enable denoiser
        val noisy = ShortArray(32_000) { i ->
            val noise = (kotlin.math.sin(2.0 * Math.PI * 300.0 * i / 16_000.0) * 800.0).toInt()
            val speech = if (i >= 16_000) (kotlin.math.sin(2.0 * Math.PI * 750.0 * i / 16_000.0) * 1600.0).toInt() else 0
            (noise + speech).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val noisySnr = PcmResampler.estimateSpeechSnrDb(noisy)
        assertTrue("Noisy far-field SNR should be < 18 dB, got $noisySnr", noisySnr < 18f)
        assertTrue(PcmResampler.shouldApplyDenoiser(noisySnr))

        // 80 Hz high-pass filter suppresses DC / low-frequency rumble while boosting quiet 500 Hz voice
        val rumblePlusVoice = ShortArray(16_000) { i ->
            val dc = 4000
            val quietVoice = (kotlin.math.sin(2.0 * Math.PI * 500.0 * i / 16_000.0) * 350.0).toInt()
            (dc + quietVoice).toShort()
        }
        val normalized = PcmResampler.normalizeSpeechForAsr(rumblePlusVoice)
        val tailAvg = normalized.copyOfRange(8_000, 16_000).average()
        assertTrue("DC bias should be removed near 0, got $tailAvg", kotlin.math.abs(tailAvg) < 0.02)
    }

    @Test
    fun dynamicHotwordsAutoRefinePolicyAndProofreadGuardWorkSafely() {
        val prompt = HomophoneCorrector.buildDynamicPromptHotwords(
            userHotwords = listOf("杰米尼=>Gemini", "李明"),
            speakerNames = listOf("我", "张总", "未识别", "对话人 A"),
            recentTranscriptTexts = listOf("我们刚才把 I2C 和 DMA 驱动在 ESP32-S3 上跑通了", "DeepSeek 速度不错"),
        )
        assertTrue(prompt.contains("Gemini"))
        assertTrue(prompt.contains("李明"))
        assertTrue(prompt.contains("张总"))
        assertFalse(prompt.contains("未识别"))
        assertTrue(prompt.contains("I2C"))
        assertTrue(prompt.contains("DMA"))
        assertTrue(prompt.contains("ESP32-S3"))
        assertTrue(prompt.contains("DeepSeek"))

        // Auto-refine escalates HiFi meetings and sparse far-field chunks, never redundant high-tier chunks
        assertTrue(
            AutoRefinePolicy.shouldAutoEscalateChunk(
                captureMode = com.daytalk.app.core.CaptureMode.CONTINUOUS_HIFI.name,
                durationMs = 10_000L,
                transcribedBareChars = 25,
                dailySpecId = LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id,
                refineSpecId = LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
            ),
        )
        assertTrue(
            AutoRefinePolicy.shouldAutoEscalateChunk(
                captureMode = com.daytalk.app.core.CaptureMode.VAD_ECO.name,
                durationMs = 10_000L,
                transcribedBareChars = 2,
                dailySpecId = LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id,
                refineSpecId = LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
            ),
        )
        assertFalse(
            AutoRefinePolicy.shouldAutoEscalateChunk(
                captureMode = com.daytalk.app.core.CaptureMode.VAD_ECO.name,
                durationMs = 10_000L,
                transcribedBareChars = 28,
                dailySpecId = LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id,
                refineSpecId = LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
            ),
        )

        // Local 4B proofread guard accepts homophone fixes and rejects hallucinated rewrites
        val originals = mapOf(
            1L to "明天把爱吐西的结口文档发给李明",
            2L to "今天下午三点在会议室讨论方案",
        )
        val rawJson = """{"corrections":[
            {"id":1,"text":"明天把I2C的接口文档发给李明。"},
            {"id":2,"text":"这是一段完全不相关的AI幻觉总结长文内容并且编造了新事实"}
        ]}"""
        val validated = com.daytalk.app.llm.TranscriptProofreadGuard.parseAndValidate(rawJson, originals)
        assertEquals("明天把I2C的接口文档发给李明。", validated[1L])
        assertNull("Hallucinated rewrite must be blocked", validated[2L])
    }
}
