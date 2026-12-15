package com.daytalk.app.audio

import android.content.Context
import com.daytalk.app.core.AudioInputMode
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.PlaybackPolicy
import java.io.File
import java.io.RandomAccessFile
import java.util.Properties

/**
 * 跨进程安全的极轻量采集运行时配置与心跳快照（纯 JVM 可测，FileLock 跨进程互斥，存于 noBackupFilesDir）。
 */
data class CaptureRuntimeState(
    val captureMode: CaptureMode = CaptureMode.VAD_ECO,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST,
    val audioInputMode: AudioInputMode = AudioInputMode.AUTO_EXTERNAL,
    val allowBluetoothMic: Boolean = false,
    val streamingCaptionEnabled: Boolean = false,
    val dayBoundaryHour: Int = 4,
    val wasActive: Boolean = false,
    val liveRunning: Boolean = false,
    val liveRunState: CaptureRunState = CaptureRunState.STOPPED,
    val lastHeartbeatMs: Long = 0L,
)

object CaptureRuntimeConfig {
    private const val FILE_NAME = "capture_runtime_state.properties"
    const val GAP_MIN_DURATION_MS = 90_000L
    const val STALE_HEARTBEAT_MS = 120_000L

    fun stateFile(context: Context): File =
        File(context.noBackupFilesDir, FILE_NAME)

    fun read(context: Context): CaptureRuntimeState = readFile(stateFile(context))

    @Synchronized
    fun readFile(file: File): CaptureRuntimeState = withCrossProcessLock(file) {
        readFileUnlocked(file)
    }

    private fun readFileUnlocked(file: File): CaptureRuntimeState {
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
                audioInputMode = props.getProperty("audioInputMode")
                    ?.let { runCatching { AudioInputMode.valueOf(it) }.getOrNull() }
                    ?: AudioInputMode.AUTO_EXTERNAL,
                allowBluetoothMic = props.getProperty("allowBluetoothMic")?.toBooleanStrictOrNull() ?: false,
                streamingCaptionEnabled = props.getProperty("streamingCaptionEnabled")?.toBooleanStrictOrNull() ?: false,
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
    fun updateFile(file: File, transform: (CaptureRuntimeState) -> CaptureRuntimeState): CaptureRuntimeState =
        withCrossProcessLock(file) {
            val current = readFileUnlocked(file)
            val next = transform(current)
            writeFileUnlocked(file, next)
            next
        }

    @Synchronized
    fun writeFile(file: File, state: CaptureRuntimeState) {
        withCrossProcessLock(file) {
            writeFileUnlocked(file, state)
        }
    }

    private fun writeFileUnlocked(file: File, state: CaptureRuntimeState) {
        runCatching {
            file.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("captureMode", state.captureMode.name)
                setProperty("playbackPolicy", state.playbackPolicy.name)
                setProperty("audioInputMode", state.audioInputMode.name)
                setProperty("allowBluetoothMic", state.allowBluetoothMic.toString())
                setProperty("streamingCaptionEnabled", state.streamingCaptionEnabled.toString())
                setProperty("dayBoundaryHour", state.dayBoundaryHour.toString())
                setProperty("wasActive", state.wasActive.toString())
                setProperty("liveRunning", state.liveRunning.toString())
                setProperty("liveRunState", state.liveRunState.name)
                setProperty("lastHeartbeatMs", state.lastHeartbeatMs.toString())
            }
            val tmp = File(file.parentFile, "${file.name}.${Thread.currentThread().id}.tmp")
            tmp.outputStream().use { props.store(it, "DayTalk Capture Runtime State") }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun <T> withCrossProcessLock(file: File, block: () -> T): T {
        return runCatching {
            file.parentFile?.mkdirs()
            val lockFile = File(file.parentFile, "${file.name}.lock")
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    block()
                }
            }
        }.getOrElse {
            block()
        }
    }

    /**
     * 判断上次活跃监听是否已意外中断（进程被杀 / 重启 / 心跳超时 > 2 分钟），用于打开 App 时自动无缝续录。
     */
    fun needsAutoResume(state: CaptureRuntimeState, nowMs: Long): Boolean {
        if (!state.wasActive) return false
        if (!state.liveRunning) return true
        return state.lastHeartbeatMs > 0L && (nowMs - state.lastHeartbeatMs) > STALE_HEARTBEAT_MS
    }

    fun detectUnexpectedGap(previous: CaptureRuntimeState, nowMs: Long): Pair<Long, Long>? {
        if (!previous.wasActive) return null
        if (previous.lastHeartbeatMs <= 0L) return null
        val elapsed = nowMs - previous.lastHeartbeatMs
        if (elapsed < GAP_MIN_DURATION_MS) return null
        return previous.lastHeartbeatMs to nowMs
    }
}
