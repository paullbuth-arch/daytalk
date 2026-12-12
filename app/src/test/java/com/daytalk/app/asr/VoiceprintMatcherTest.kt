package com.daytalk.app.asr

import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.data.VoiceprintSampleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceprintMatcherTest {

    private fun unitVecAtAngle(rad: Float, dim: Int = 8): FloatArray {
        val v = FloatArray(dim)
        v[0] = cos(rad)
        v[1] = sin(rad)
        return VoiceprintMatcher.l2Normalize(v)
    }

    @Test
    fun l2NormalizeAndCosineSimilarityBehaveAccurately() {
        val norm = VoiceprintMatcher.l2Normalize(floatArrayOf(3f, 4f))
        assertEquals(0.6f, norm[0], 1e-5f)
        assertEquals(0.8f, norm[1], 1e-5f)
        val mag = sqrt(norm[0] * norm[0] + norm[1] * norm[1])
        assertEquals(1.0f, mag, 1e-5f)

        assertEquals(1.0f, VoiceprintMatcher.cosineSimilarity(norm, norm), 1e-5f)
        assertEquals(0.0f, VoiceprintMatcher.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-5f)
        assertEquals(-1.0f, VoiceprintMatcher.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f)), 1e-5f)
        assertEquals(-1.0f, VoiceprintMatcher.cosineSimilarity(floatArrayOf(1f), floatArrayOf(1f, 0f)), 1e-5f)

        val zero = VoiceprintMatcher.l2Normalize(floatArrayOf(0f, 0f))
        assertEquals(0f, zero[0], 1e-6f)
        assertEquals(0f, zero[1], 1e-6f)
    }

    @Test
    fun encodeAndDecodeEmbeddingRoundTripPreservesNormalizedValues() {
        val raw = floatArrayOf(2f, -1f, 0.5f, 3f, -2.5f, 1.25f)
        val expected = VoiceprintMatcher.l2Normalize(raw)
        val blob = VoiceprintMatcher.encodeEmbedding(raw)
        assertEquals(raw.size * 4, blob.size)
        val decoded = VoiceprintMatcher.decodeEmbedding(blob)
        assertEquals(expected.size, decoded.size)
        for (i in expected.indices) {
            assertTrue(abs(expected[i] - decoded[i]) < 1e-6f)
        }
        assertEquals(0, VoiceprintMatcher.decodeEmbedding(byteArrayOf(1, 2, 3)).size)
    }

    @Test
    fun matchesSameSourceAndRequiresHigherThresholdCrossSource() {
        val owner = SpeakerEntity(id = 1L, name = "我", isOwner = true)
        val speakers = mapOf(1L to owner)
        val ownerVec = unitVecAtAngle(0.0f)
        val sample = VoiceprintSampleEntity(
            id = 10L,
            speakerId = 1L,
            sourceId = "builtin_mic",
            embeddingBlob = VoiceprintMatcher.encodeEmbedding(ownerVec),
            durationMs = 5_000L,
            trustedManual = true,
        )

        // cos(0.86 rad) ≈ 0.652 -> passes SAME_SOURCE_THRESHOLD (0.62) but fails CROSS_SOURCE_THRESHOLD (0.68)
        val mediumSimVec = unitVecAtAngle(0.86f)
        val sameMatch = VoiceprintMatcher.match(mediumSimVec, listOf(sample), speakers, sourceId = "builtin_mic")
        assertNotNull(sameMatch)
        assertEquals(1L, sameMatch!!.speakerId)
        assertTrue(sameMatch.isOwner)
        assertFalse(sameMatch.crossSource)

        val crossRejected = VoiceprintMatcher.match(mediumSimVec, listOf(sample), speakers, sourceId = "bt_sco")
        assertNull("0.652 cross-source must be rejected under 0.68 threshold", crossRejected)

        // cos(0.55 rad) ≈ 0.852 -> passes CROSS_SOURCE_THRESHOLD (0.68)
        val strongSimVec = unitVecAtAngle(0.55f)
        val crossAccepted = VoiceprintMatcher.match(strongSimVec, listOf(sample), speakers, sourceId = "bt_sco")
        assertNotNull(crossAccepted)
        assertEquals(1L, crossAccepted!!.speakerId)
        assertTrue(crossAccepted.crossSource)
    }

    @Test
    fun rejectsAmbiguousMarginAndIgnoresUntrustedSamples() {
        val owner = SpeakerEntity(id = 1L, name = "我", isOwner = true)
        val peer = SpeakerEntity(id = 2L, name = "林哥", isOwner = false)
        val speakers = mapOf(1L to owner, 2L to peer)

        val sOwner = VoiceprintSampleEntity(
            id = 1L,
            speakerId = 1L,
            sourceId = "builtin_mic",
            embeddingBlob = VoiceprintMatcher.encodeEmbedding(unitVecAtAngle(0.0f)),
            durationMs = 5_000L,
            trustedManual = true,
        )
        val sPeer = VoiceprintSampleEntity(
            id = 2L,
            speakerId = 2L,
            sourceId = "builtin_mic",
            embeddingBlob = VoiceprintMatcher.encodeEmbedding(unitVecAtAngle(0.30f)),
            durationMs = 5_000L,
            trustedManual = true,
        )

        // Query at 0.14 rad: cos(0.14)=0.990 vs cos(0.16)=0.987 -> margin 0.003 < 0.06 -> must reject!
        val ambiguous = VoiceprintMatcher.match(unitVecAtAngle(0.14f), listOf(sOwner, sPeer), speakers, "builtin_mic")
        assertNull("Ambiguous tie must not falsely assign Owner", ambiguous)

        // Untrusted sample only -> ignored
        val untrustedOnly = listOf(sOwner.copy(trustedManual = false))
        assertNull(VoiceprintMatcher.match(unitVecAtAngle(0.0f), untrustedOnly, speakers, "builtin_mic"))
    }
}
