package com.daytalk.app.audio

import com.daytalk.app.core.AudioInputMode
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.KeepAliveHelper
import com.daytalk.app.core.OemBrand
import com.daytalk.app.core.PlaybackPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeepAliveAndCaptureRuntimeTest {

    @Test
    fun runtimeConfigRoundTripsAtomicallyAcrossReadsAndWrites() {
        val dir = kotlin.io.path.createTempDirectory("dt_rt_").toFile()
        try {
            val file = File(dir, "capture_runtime_state.properties")
            val expected = CaptureRuntimeState(
                captureMode = CaptureMode.CONTINUOUS_HIFI,
                playbackPolicy = PlaybackPolicy.NO_RECORD,
                audioInputMode = AudioInputMode.AUTO_EXTERNAL,
                allowBluetoothMic = true,
                streamingCaptionEnabled = true,
                dayBoundaryHour = 5,
                wasActive = true,
                liveRunning = true,
                liveRunState = CaptureRunState.RECORDING_SPEECH,
                lastHeartbeatMs = 1_796_980_000_000L,
            )
            CaptureRuntimeConfig.writeFile(file, expected)
            val actual = CaptureRuntimeConfig.readFile(file)
            assertEquals(expected, actual)

            val updated = CaptureRuntimeConfig.updateFile(file) {
                it.copy(
                    wasActive = false,
                    liveRunning = false,
                    liveRunState = CaptureRunState.STOPPED,
                    audioInputMode = AudioInputMode.BUILTIN_ONLY,
                    streamingCaptionEnabled = false,
                )
            }
            assertEquals(false, updated.wasActive)
            assertEquals(CaptureMode.CONTINUOUS_HIFI, updated.captureMode)
            assertEquals(PlaybackPolicy.NO_RECORD, updated.playbackPolicy)
            assertEquals(AudioInputMode.BUILTIN_ONLY, updated.audioInputMode)
            assertEquals(false, updated.streamingCaptionEnabled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectUnexpectedGapOnlyTriggersForInterruptedLongGaps() {
        val baseHb = 1_796_980_000_000L

        // Intentional stop (wasActive = false) -> no gap recorded
        val cleanStop = CaptureRuntimeState(wasActive = false, lastHeartbeatMs = baseHb)
        assertNull(CaptureRuntimeConfig.detectUnexpectedGap(cleanStop, baseHb + 600_000L))

        // Short restart (< 90s) -> ignored
        val shortRestart = CaptureRuntimeState(wasActive = true, lastHeartbeatMs = baseHb)
        assertNull(CaptureRuntimeConfig.detectUnexpectedGap(shortRestart, baseHb + 45_000L))

        // Real unexpected kill / reboot (10 minutes) -> gap detected accurately
        val gap = CaptureRuntimeConfig.detectUnexpectedGap(shortRestart, baseHb + 600_000L)
        assertNotNull(gap)
        assertEquals(baseHb, gap!!.first)
        assertEquals(baseHb + 600_000L, gap.second)
    }

    @Test
    fun detectOemIdentifiesMajorChineseAndGenericAndroidBrands() {
        assertEquals(OemBrand.REALME_OPPO_ONEPLUS, KeepAliveHelper.detectOem("realme", "realme"))
        assertEquals(OemBrand.REALME_OPPO_ONEPLUS, KeepAliveHelper.detectOem("OPPO", "OPPO"))
        assertEquals(OemBrand.REALME_OPPO_ONEPLUS, KeepAliveHelper.detectOem("OnePlus", "OnePlus"))
        assertEquals(OemBrand.XIAOMI_REDMI, KeepAliveHelper.detectOem("Xiaomi", "Redmi"))
        assertEquals(OemBrand.HUAWEI_HONOR, KeepAliveHelper.detectOem("HUAWEI", "HUAWEI"))
        assertEquals(OemBrand.HUAWEI_HONOR, KeepAliveHelper.detectOem("HONOR", "HONOR"))
        assertEquals(OemBrand.VIVO_IQOO, KeepAliveHelper.detectOem("vivo", "iQOO"))
        assertEquals(OemBrand.GENERIC_ANDROID, KeepAliveHelper.detectOem("Google", "google"))
        assertTrue(OemBrand.REALME_OPPO_ONEPLUS.batteryPathHint.contains("完全后台"))
    }

    @Test
    fun needsAutoResumeDetectsStaleOrStoppedPreviouslyActiveCapture() {
        val now = 1_796_980_200_000L
        assertFalse(CaptureRuntimeConfig.needsAutoResume(CaptureRuntimeState(wasActive = false), now))
        assertTrue(
            CaptureRuntimeConfig.needsAutoResume(
                CaptureRuntimeState(wasActive = true, liveRunning = false, lastHeartbeatMs = now - 10_000L),
                now,
            ),
        )
        assertFalse(
            CaptureRuntimeConfig.needsAutoResume(
                CaptureRuntimeState(wasActive = true, liveRunning = true, lastHeartbeatMs = now - 30_000L),
                now,
            ),
        )
        assertTrue(
            CaptureRuntimeConfig.needsAutoResume(
                CaptureRuntimeState(wasActive = true, liveRunning = true, lastHeartbeatMs = now - 180_000L),
                now,
            ),
        )
    }
}
