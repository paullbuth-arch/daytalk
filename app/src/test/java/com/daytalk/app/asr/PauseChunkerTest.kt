package com.daytalk.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class PauseChunkerTest {

    private fun toneSamples(seconds: Int, amplitude: Double = 6000.0): ShortArray {
        val n = seconds * PauseChunker.SAMPLE_RATE
        return ShortArray(n) { i ->
            (amplitude * sin(2.0 * PI * 440.0 * i / PauseChunker.SAMPLE_RATE)).toInt().toShort()
        }
    }

    @Test
    fun shortClipUnder28sRemainsSingleChunkWithoutStrippingSilence() {
        val pcm = ShortArray(24 * PauseChunker.SAMPLE_RATE)
        // Put speech at 2s..5s and 18s..21s, keep internal silence untouched
        val speech = toneSamples(3)
        speech.copyInto(pcm, 2 * PauseChunker.SAMPLE_RATE)
        speech.copyInto(pcm, 18 * PauseChunker.SAMPLE_RATE)

        val chunks = PauseChunker.split(pcm)
        assertEquals(1, chunks.size)
        assertEquals(0, chunks[0].startSample)
        assertEquals(pcm.size, chunks[0].endSample)
        assertFalse(chunks[0].hasOverlapWithPrev)
    }

    @Test
    fun splitsAtLastPauseInBackwardWindow15To20s() {
        // 40s continuous tone with a 400ms silence pause at 17.0s..17.4s
        val pcm = toneSamples(40)
        val pauseStart = 17 * PauseChunker.SAMPLE_RATE
        val pauseEnd = (17.4 * PauseChunker.SAMPLE_RATE).toInt()
        for (i in pauseStart until pauseEnd) pcm[i] = 0

        val chunks = PauseChunker.split(pcm)
        assertEquals(2, chunks.size)
        assertTrue(
            "Expected cut inside 17.0s..17.4s, got ${chunks[0].endSample}",
            chunks[0].endSample in pauseStart..pauseEnd,
        )
        assertEquals(chunks[0].endSample, chunks[1].startSample)
        assertFalse(chunks[1].hasOverlapWithPrev)
        assertEquals(pcm.size, chunks[1].endSample)
    }

    @Test
    fun splitsAtFirstPauseInForwardWindow20To28s() {
        // 45s continuous tone with a 400ms silence pause at 23.0s..23.4s
        val pcm = toneSamples(45)
        val pauseStart = 23 * PauseChunker.SAMPLE_RATE
        val pauseEnd = (23.4 * PauseChunker.SAMPLE_RATE).toInt()
        for (i in pauseStart until pauseEnd) pcm[i] = 0

        val chunks = PauseChunker.split(pcm)
        assertEquals(2, chunks.size)
        assertTrue(
            "Expected cut inside 23.0s..23.4s, got ${chunks[0].endSample}",
            chunks[0].endSample in pauseStart..pauseEnd,
        )
        assertEquals(chunks[0].endSample, chunks[1].startSample)
        assertFalse(chunks[1].hasOverlapWithPrev)
    }

    @Test
    fun continuousSpeechHardCutsIn23To28sWith1sOverlap() {
        // 40s non-stop tone, slightly quieter around 25s
        val pcm = toneSamples(40, amplitude = 8000.0)
        val quietStart = 25 * PauseChunker.SAMPLE_RATE
        val quietEnd = (25.1 * PauseChunker.SAMPLE_RATE).toInt()
        for (i in quietStart until quietEnd) {
            pcm[i] = (pcm[i] / 4).toShort()
        }

        val chunks = PauseChunker.split(pcm)
        assertEquals(2, chunks.size)
        assertTrue(
            "Hard cut must fall inside [23s..28s], got ${chunks[0].endSample}",
            chunks[0].endSample in (23 * PauseChunker.SAMPLE_RATE)..(28 * PauseChunker.SAMPLE_RATE),
        )
        assertTrue(chunks[1].hasOverlapWithPrev)
        assertEquals(
            PauseChunker.OVERLAP_SAMPLES,
            chunks[0].endSample - chunks[1].startSample,
        )
        assertTrue("Every chunk must stay <= 28s for QNN 30s safety margin", chunks.all { it.sampleCount <= PauseChunker.LIMIT_SAMPLES })
    }
}
