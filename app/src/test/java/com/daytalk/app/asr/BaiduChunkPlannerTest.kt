package com.daytalk.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class BaiduChunkPlannerTest {

    @Test
    fun plansSingleSliceUnder55Seconds() {
        val slices = BaiduProAsrClient.planPcmSlices(totalSamples = 40 * 16_000)
        assertEquals(1, slices.size)
        assertEquals(0, slices[0].startSample)
        assertEquals(40 * 16_000, slices[0].endSample)
    }

    @Test
    fun plansOverlappingSlicesOver55Seconds() {
        // 120 秒 -> [0..55s], [54..109s], [108..120s]
        val sr = 16_000
        val slices = BaiduProAsrClient.planPcmSlices(totalSamples = 120 * sr)
        assertEquals(3, slices.size)
        assertEquals(0 to 55 * sr, slices[0].startSample to slices[0].endSample)
        assertEquals(54 * sr to 109 * sr, slices[1].startSample to slices[1].endSample)
        assertEquals(108 * sr to 120 * sr, slices[2].startSample to slices[2].endSample)
    }

    @Test
    fun stitchesOverlappingBoundaryTextCleanly() {
        val stitched = BaiduProAsrClient.stitchSliceTexts(
            listOf(
                "明天上午十点我们开会讨论方案",
                "讨论方案的具体落地时间表",
            ),
        )
        assertEquals("明天上午十点我们开会讨论方案的具体落地时间表", stitched)
    }
}
