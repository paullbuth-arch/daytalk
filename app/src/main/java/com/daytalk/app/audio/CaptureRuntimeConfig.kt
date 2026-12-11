package com.daytalk.app.audio

import android.content.Context
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.PlaybackPolicy
import java.io.File
import java.util.Properties

/**
 * 跨进程安全的极轻量采集运行时配置与心跳快照（纯 JVM 可测，存于 noBackupFilesDir）：
 * - 避免 `:capture` 独立进程与主进程争用 Jetpack DataStore 单例锁导致崩溃；
 * - 采用 `.tmp` + 原子重命名落盘，供 `:capture`、快捷磁贴 (`DayTalkTileService`) 与开机提醒 (`BootRecoveryReceiver`) 毫秒级无锁读取；
 * - 同时记录 `wasActive` 与 `lastHeartbeatMs`，用于自动检测异常强杀/重启并补记 `capture_gaps`。
 */
data class CaptureRuntimeState(
    val captureMode: CaptureMode = CaptureMode.VAD_ECO,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST,
    val dayBoundaryHour: Int = 4,
    val wasActive: Boolean = false,
    val liveRunning: Boolean = false,
    val liveRunState: CaptureRunState = CaptureRunState.STOPPED,
    val lastHeartbeatMs: Long = 0L,
)

object CaptureRuntimeConfig {
    private const val FILE_NAME = "capture_runtime_state.properties"
    const val GAP_MIN_DURATION_MS = 90_000L

    fun stateFile(context: Context): File =
        File(context.noBackupFilesDir, FILE_NAME)

    fun read(context: Context): CaptureRuntimeState = readFile(stateFile(context))

    fun readFile(file: File): CaptureRuntimeState {
        if (!file.exists()) return CaptureRuntimeState()
        return runCatching {
            val props = Properties()
            file.inputStream().use { props.load(it) }
            CaptureRuntimeState(
                captureMode = props.getProperty("captureMode")
                    ?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() }
                    ?: CaptureMode.VAD_ECO,
                playbackPolicy = props.getProperty("playbackPolicy")
                    ?.let { runCatching { PlaybackPolicy.valueOf(it) }.getOrNull() }
                    ?: PlaybackPolicy.DIGEST,
                dayBoundaryHour = props.getProperty("dayBoundaryHour")?.toIntOrNull()?.coerceIn(0, 12) ?: 4,
                wasActive = props.getProperty("wasActive")?.toBooleanStrictOrNull() ?: false,
                liveRunning = props.getProperty("liveRunning")?.toBooleanStrictOrNull() ?: false,
                liveRunState = props.getProperty("liveRunState")
                    ?.let { runCatching { CaptureRunState.valueOf(it) }.getOrNull() }
                    ?: CaptureRunState.STOPPED,
                lastHeartbeatMs = props.getProperty("lastHeartbeatMs")?.toLongOrNull() ?: 0L,
            )
        }.getOrDefault(CaptureRuntimeState())
    }

    @Synchronized
    fun update(context: Context, transform: (CaptureRuntimeState) -> CaptureRuntimeState): CaptureRuntimeState =
        updateFile(stateFile(context), transform)

    @Synchronized
    fun updateFile(file: File, transform: (CaptureRuntimeState) -> CaptureRuntimeState): CaptureRuntimeState {
        val current = readFile(file)
        val next = transform(current)
        writeFile(file, next)
        return next
    }

    @Synchronized
    fun writeFile(file: File, state: CaptureRuntimeState) {
        runCatching {
            file.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("captureMode", state.captureMode.name)
                setProperty("playbackPolicy", state.playbackPolicy.name)
                setProperty("dayBoundaryHour", state.dayBoundaryHour.toString())
                setProperty("wasActive", state.wasActive.toString())
                setProperty("liveRunning", state.liveRunning.toString())
                setProperty("liveRunState", state.liveRunState.name)
                setProperty("lastHeartbeatMs", state.lastHeartbeatMs.toString())
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use { props.store(it, "DayTalk Capture Runtime State") }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    /**
     * 纯 JVM 可测：判断上一次采集是否遭遇非正常强杀或重启中断，若超过阈值则返回应补记的缺口时间窗。
     */
    fun detectUnexpectedGap(previous: CaptureRuntimeState, nowMs: Long): Pair<Long, Long>? {
        if (!previous.wasActive) return null
        if (previous.lastHeartbeatMs <= 0L) return null
        val elapsed = nowMs - previous.lastHeartbeatMs
        if (elapsed < GAP_MIN_DURATION_MS) return null
        return previous.lastHeartbeatMs to nowMs
    }
}
