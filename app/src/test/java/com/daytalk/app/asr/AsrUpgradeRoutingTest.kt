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

        // Experimental QNN model must not sit in recommended starter pack
        assertFalse(LocalAsrModelCatalog.SENSEVOICE_QNN_30S in LocalAsrModelCatalog.recommendedSpecs())
    }
}
