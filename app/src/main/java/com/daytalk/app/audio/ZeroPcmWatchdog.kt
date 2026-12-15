package com.daytalk.app.audio

/**
 * 僵尸全零 / 死寂底噪麦看门狗（Zero/Dead-PCM Watchdog）：
 * 某些机型或未激活的蓝牙 SCO 会出现 AudioRecord.read() 持续返回全 0 或仅 ±1~3 数字底噪的“僵尸态”。
 * 持续 20 秒全零/死寂即触发重开（外接麦自动回退手机内置麦）；连续 3 次仍异常则弹出 SILENT_MIC 提醒并退避至 60 秒重试。
 * 处于系统静音（isClientSilenced）或用户暂停时不计入异常时长。
 */
class ZeroPcmWatchdog(
    private val zeroLimitMs: Long = DEFAULT_ZERO_LIMIT_MS,
    private val alertAfterStrikes: Int = DEFAULT_ALERT_STRIKES,
    private val normalRetryMs: Long = DEFAULT_NORMAL_RETRY_MS,
    private val backoffRetryMs: Long = DEFAULT_BACKOFF_RETRY_MS,
    private val minActivePeak: Int = DEFAULT_MIN_ACTIVE_PEAK,
) {
    private var continuousZeroMs: Long = 0L
    private var consecutiveZeroReopens: Int = 0

    enum class Action {
        OK,
        REOPEN_MIC,
        REOPEN_AND_ALERT_SILENT_MIC,
    }

    fun onBatch(samples: ShortArray, count: Int, durationMs: Long, isSilenced: Boolean): Action {
        if (isSilenced || count <= 0) {
            continuousZeroMs = 0L
            return Action.OK
        }
        var hasActiveSignal = false
        for (i in 0 until count) {
            val amp = kotlin.math.abs(samples[i].toInt())
            if (amp >= minActivePeak) {
                hasActiveSignal = true
                break
            }
        }
        if (hasActiveSignal) {
            continuousZeroMs = 0L
            consecutiveZeroReopens = 0
            return Action.OK
        }
        continuousZeroMs += durationMs
        if (continuousZeroMs >= zeroLimitMs) {
            continuousZeroMs = 0L
            consecutiveZeroReopens += 1
            return if (consecutiveZeroReopens >= alertAfterStrikes) {
                Action.REOPEN_AND_ALERT_SILENT_MIC
            } else {
                Action.REOPEN_MIC
            }
        }
        return Action.OK
    }

    fun recommendedRetryDelayMs(): Long =
        if (consecutiveZeroReopens >= alertAfterStrikes) backoffRetryMs else normalRetryMs

    fun strikeCount(): Int = consecutiveZeroReopens

    fun reset() {
        continuousZeroMs = 0L
        consecutiveZeroReopens = 0
    }

    companion object {
        const val DEFAULT_ZERO_LIMIT_MS = 20_000L
        const val DEFAULT_ALERT_STRIKES = 3
        const val DEFAULT_NORMAL_RETRY_MS = 3_000L
        const val DEFAULT_BACKOFF_RETRY_MS = 60_000L
        const val DEFAULT_MIN_ACTIVE_PEAK = 4 // ≈ -78 dBFS，过滤全 0 与未激活外接麦的数字死底噪
    }
}
