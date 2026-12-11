package com.daytalk.app.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.daytalk.app.DayTalkApp
import com.daytalk.app.MainActivity
import com.daytalk.app.asr.StreamingZipformerEngine
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.PlaybackPolicy
import com.daytalk.app.core.ThreadCpuTelemetry
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.CaptureGapEntity
import com.daytalk.app.data.DayTalkDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher

enum class CaptureRunState(val label: String) {
    STOPPED("未录音"),
    LISTENING("正在监听"),
    RECORDING_SPEECH("正在录人声"),
    PAUSED_USER("已手动暂停"),
    PAUSED_PLAYBACK("外放暂停中"),
    SILENCED_SYSTEM("系统麦克风被占用"),
}

data class CaptureSnapshot(
    val runState: CaptureRunState = CaptureRunState.STOPPED,
    val captureMode: CaptureMode = CaptureMode.VAD_ECO,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST,
    val liveRms: Float = 0f,
    val liveVadProb: Float = 0f,
    val isSpeakerPlaying: Boolean = false,
    val isSilenced: Boolean = false,
    val sessionChunksSealed: Int = 0,
    val lastCodec: String = "-",
    val warningBanner: String? = null,
    val startedAtMs: Long = 0L,
    val streamingEngineReady: Boolean = false,
    val livePartialText: String = "",
    val liveRecentText: String = "",
)

/**
 * DayTalk 24 小时自适应低功耗采集前台服务：
 * - 敲板 3A：默认全天校准 Silero VAD 省电监听档（240ms 批读 + -54 dBFS + 1s 预缓冲），
 *   支持通知栏/首页一键切换「高保真连续录音模式」（30s 连续封装）；
 * - 敲板 2A：默认本机外放照常录并标记外放时长占比，支持一键切换「外放不录」；
 * - 生产红线：
 *   1) 手机麦被系统静音（isClientSilenced）时保持 AudioRecord 打开仅丢帧，绝不重启抢断输入法；
 *   2) ZeroPcmWatchdog 20s 僵尸全零麦自动重开 + 3 次后 60s 退避并弹 SILENT_MIC 提醒；
 *   3) 两阶段 .recording/.confirmed PCM 落盘 → 纯 Kotlin OggOpusWriter + OggCrashGuard 24h AAC 回退；
 *   4) 每 10 分钟通过 ThreadCpuTelemetry 采样线程级 CPU 落盘观测。
 */
class CaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val audioDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "daytalk-audio").apply { priority = Thread.NORM_PRIORITY + 1 }
    }.asCoroutineDispatcher()
    private val encoderDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "daytalk-enc")
    }.asCoroutineDispatcher()
    private val streamingDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "daytalk-stream-asr")
    }.asCoroutineDispatcher()

    private lateinit var powerManager: PowerManager
    private lateinit var captureDb: DayTalkDatabase
    private lateinit var oggCrashGuard: OggCrashGuard
    private lateinit var cpuTelemetry: ThreadCpuTelemetry
    private lateinit var playbackMonitor: PlaybackMonitor
    private lateinit var spooler: SegmentSpooler
    private lateinit var encoder: AudioChunkEncoder
    private var vadEngine: SileroVadEngine? = null

    private val localSnapshot = MutableStateFlow(CaptureSnapshot())
    private val ipcClients = CopyOnWriteArraySet<Messenger>()
    @Volatile private var lastBroadcastUptimeMs: Long = 0L
    @Volatile private var waveformObservedLocal: Boolean = false
    @Volatile private var intentionalStop: Boolean = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var captureJob: Job? = null
    private var telemetryJob: Job? = null
    private var heartbeatJob: Job? = null
    private var streamingJob: Job? = null
    private var streamingChannel = Channel<ShortArray>(capacity = 6, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile private var userPaused = false
    @Volatile private var currentMode: CaptureMode = CaptureMode.VAD_ECO
    @Volatile private var currentPlaybackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST
    @Volatile private var dayBoundaryHour: Int = 4

    private val incomingIpcHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_REGISTER_CLIENT -> {
                msg.replyTo?.let { client ->
                    ipcClients.add(client)
                    waveformObservedLocal = (msg.arg1 == 1)
                    sendSnapshotToClient(client, localSnapshot.value)
                }
                true
            }
            MSG_UNREGISTER_CLIENT -> {
                msg.replyTo?.let { ipcClients.remove(it) }
                if (ipcClients.isEmpty()) waveformObservedLocal = false
                true
            }
            MSG_SET_WAVEFORM_OBSERVED -> {
                val nextObserved = (msg.arg1 == 1)
                val turnedOff = waveformObservedLocal && !nextObserved
                waveformObservedLocal = nextObserved
                if (turnedOff) {
                    // 立即唤醒 streamingChannel 跳出 90s 等待，15s 后准时释放 ~250MB 流式 ASR 原生堆
                    streamingChannel.trySend(ShortArray(0))
                }
                true
            }
            MSG_SYNC_CONFIG -> {
                applySyncedConfigBundle(msg.data)
                true
            }
            MSG_ACTION_PAUSE_TOGGLE -> {
                handlePauseToggle()
                true
            }
            MSG_ACTION_TOGGLE_MODE -> {
                handleToggleMode()
                true
            }
            MSG_ACTION_BOOKMARK_NOW -> {
                createQuickBookmarkNow()
                true
            }
            MSG_ACTION_STOP -> {
                handleIntentionalStop()
                true
            }
            else -> false
        }
    }
    private val ipcMessenger = Messenger(incomingIpcHandler)

    override fun onCreate() {
        super.onCreate()
        DayTalkApp.ensureNotificationChannels(this)
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        captureDb = DayTalkDatabase.build(this)
        oggCrashGuard = OggCrashGuard(this).also { it.inspectPreviousCrashOnStartup() }
        cpuTelemetry = ThreadCpuTelemetry(this)
        spooler = SegmentSpooler(this)
        encoder = AudioChunkEncoder(oggCrashGuard)
        playbackMonitor = PlaybackMonitor(this, serviceScope)

        val rt = CaptureRuntimeConfig.read(this)
        currentMode = rt.captureMode
        currentPlaybackPolicy = rt.playbackPolicy
        dayBoundaryHour = rt.dayBoundaryHour

        // 抢救上次崩溃遗留的已确认 PCM
        serviceScope.launch(encoderDispatcher) {
            val orphans = spooler.recoverOrphanedSpools()
            for (pcm in orphans) {
                encodeAndSaveRecovered(pcm)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                handleIntentionalStop()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_TOGGLE -> {
                handlePauseToggle()
                return START_STICKY
            }
            ACTION_TOGGLE_MODE -> {
                handleToggleMode()
                return START_STICKY
            }
            ACTION_CYCLE_PLAYBACK_POLICY -> {
                val next = when (currentPlaybackPolicy) {
                    PlaybackPolicy.DIGEST -> PlaybackPolicy.NO_RECORD
                    PlaybackPolicy.NO_RECORD -> PlaybackPolicy.SKIP_TRANSCRIBE
                    PlaybackPolicy.SKIP_TRANSCRIBE -> PlaybackPolicy.DIGEST
                }
                currentPlaybackPolicy = next
                CaptureRuntimeConfig.update(this) { it.copy(playbackPolicy = next) }
                updateSnapshot(forceImmediate = true) { it.copy(playbackPolicy = next) }
                updateOngoingNotification()
                return START_STICKY
            }
            ACTION_BOOKMARK_NOW -> {
                createQuickBookmarkNow()
                return START_STICKY
            }
            ACTION_SYNC_CONFIG -> {
                intent.extras?.let { applySyncedConfigBundle(it) }
                return START_STICKY
            }
            else -> {
                if (!hasRecordPermission()) {
                    updateSnapshot(forceImmediate = true) { it.copy(warningBanner = "缺少麦克风权限，无法启动 24h 收音") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startCaptureForeground()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // UI 任务卡片被划掉时，独立 `:capture` 进程绝不自行退出，保持前台收音服务存活
        super.onTaskRemoved(rootIntent)
        if (!intentionalStop && captureJob?.isActive == true) {
            runCatching { updateOngoingNotification() }
        }
    }

    private fun handleIntentionalStop() {
        intentionalStop = true
        CaptureRuntimeConfig.update(this) {
            it.copy(
                wasActive = false,
                liveRunning = false,
                liveRunState = CaptureRunState.STOPPED,
                lastHeartbeatMs = 0L,
            )
        }
        stopCaptureInternal()
        DayTalkTileService.requestTileSync(this)
        stopSelf()
    }

    private fun handlePauseToggle() {
        userPaused = !userPaused
        val nextState = if (userPaused) CaptureRunState.PAUSED_USER else CaptureRunState.LISTENING
        updateSnapshot(forceImmediate = true) { it.copy(runState = nextState) }
        CaptureRuntimeConfig.update(this) { it.copy(liveRunState = nextState, lastHeartbeatMs = System.currentTimeMillis()) }
        if (userPaused) releaseWakeLock() else acquireWakeLock()
        updateOngoingNotification()
        DayTalkTileService.requestTileSync(this)
    }

    private fun handleToggleMode() {
        val next = if (currentMode == CaptureMode.VAD_ECO) CaptureMode.CONTINUOUS_HIFI else CaptureMode.VAD_ECO
        currentMode = next
        CaptureRuntimeConfig.update(this) { it.copy(captureMode = next) }
        updateSnapshot(forceImmediate = true) { it.copy(captureMode = next) }
        updateOngoingNotification()
        DayTalkTileService.requestTileSync(this)
    }

    private fun applySyncedConfigBundle(extras: Bundle) {
        extras.getString("captureMode")?.let { raw ->
            runCatching { CaptureMode.valueOf(raw) }.getOrNull()?.let { currentMode = it }
        }
        extras.getString("playbackPolicy")?.let { raw ->
            runCatching { PlaybackPolicy.valueOf(raw) }.getOrNull()?.let { currentPlaybackPolicy = it }
        }
        if (extras.containsKey("dayBoundaryHour")) {
            dayBoundaryHour = extras.getInt("dayBoundaryHour", 4).coerceIn(0, 12)
        }
        CaptureRuntimeConfig.update(this) {
            it.copy(
                captureMode = currentMode,
                playbackPolicy = currentPlaybackPolicy,
                dayBoundaryHour = dayBoundaryHour,
            )
        }
        updateSnapshot(forceImmediate = true) {
            it.copy(captureMode = currentMode, playbackPolicy = currentPlaybackPolicy)
        }
        if (captureJob?.isActive == true) {
            updateOngoingNotification()
        }
    }

    private fun updateSnapshot(
        forceImmediate: Boolean = false,
        transform: (CaptureSnapshot) -> CaptureSnapshot,
    ) {
        val prev = localSnapshot.value
        val next = transform(prev)
        localSnapshot.value = next
        if (ipcClients.isEmpty()) return

        val stateChanged = forceImmediate ||
            prev.runState != next.runState ||
            prev.captureMode != next.captureMode ||
            prev.playbackPolicy != next.playbackPolicy ||
            prev.sessionChunksSealed != next.sessionChunksSealed ||
            prev.livePartialText != next.livePartialText ||
            prev.liveRecentText != next.liveRecentText ||
            prev.warningBanner != next.warningBanner ||
            prev.streamingEngineReady != next.streamingEngineReady

        val nowUptime = SystemClock.uptimeMillis()
        if (!stateChanged && nowUptime - lastBroadcastUptimeMs < 75L) return
        lastBroadcastUptimeMs = nowUptime

        val bundle = CaptureBridge.snapshotToBundle(next)
        for (client in ipcClients) {
            try {
                client.send(Message.obtain(null, MSG_SNAPSHOT_UPDATE).apply { data = Bundle(bundle) })
            } catch (_: DeadObjectException) {
                ipcClients.remove(client)
            } catch (_: Throwable) {
                ipcClients.remove(client)
            }
        }
        if (ipcClients.isEmpty()) waveformObservedLocal = false
    }

    private fun sendSnapshotToClient(client: Messenger, snap: CaptureSnapshot) {
        try {
            val bundle = CaptureBridge.snapshotToBundle(snap)
            client.send(Message.obtain(null, MSG_SNAPSHOT_UPDATE).apply { data = bundle })
        } catch (_: Throwable) {
            ipcClients.remove(client)
        }
    }

    private fun startCaptureForeground() {
        intentionalStop = false
        val rt = CaptureRuntimeConfig.read(this)
        currentMode = rt.captureMode
        currentPlaybackPolicy = rt.playbackPolicy
        dayBoundaryHour = rt.dayBoundaryHour

        val notification = buildOngoingNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_ONGOING,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID_ONGOING, notification)
        }

        if (captureJob?.isActive == true) return
        userPaused = false
        acquireWakeLock()
        playbackMonitor.start()

        val nowMs = System.currentTimeMillis()
        // 若上一次记录在异常强杀/重启后中断超过 90s，自动补记断录缺口，绝不静默丢段
        CaptureRuntimeConfig.detectUnexpectedGap(rt, nowMs)?.let { (gapStart, gapEnd) ->
            serviceScope.launch(Dispatchers.IO) {
                runCatching {
                    captureDb.memoryDao().insertCaptureGap(
                        CaptureGapEntity(
                            logicalDate = LogicalClock.logicalDateOf(gapEnd, dayBoundaryHour),
                            startAtMs = gapStart,
                            endAtMs = gapEnd,
                            reason = "KILLED",
                        ),
                    )
                }
            }
        }

        CaptureRuntimeConfig.update(this) {
            it.copy(
                captureMode = currentMode,
                playbackPolicy = currentPlaybackPolicy,
                dayBoundaryHour = dayBoundaryHour,
                wasActive = true,
                liveRunning = true,
                liveRunState = CaptureRunState.LISTENING,
                lastHeartbeatMs = nowMs,
            )
        }

        updateSnapshot(forceImmediate = true) {
            it.copy(
                runState = CaptureRunState.LISTENING,
                captureMode = currentMode,
                playbackPolicy = currentPlaybackPolicy,
                warningBanner = null,
                startedAtMs = nowMs,
            )
        }
        updateOngoingNotification()
        DayTalkTileService.requestTileSync(this)

        // 30 秒心跳落盘（供开机提醒与异常中断缺口检测使用，极低开销）
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val snap = localSnapshot.value
                CaptureRuntimeConfig.update(this@CaptureService) {
                    it.copy(
                        wasActive = !intentionalStop,
                        liveRunning = true,
                        liveRunState = snap.runState,
                        lastHeartbeatMs = System.currentTimeMillis(),
                    )
                }
            }
        }

        // 10 分钟线程级 CPU 遥测
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch(Dispatchers.IO) {
            cpuTelemetry.sampleAndAppend()
            while (isActive) {
                delay(TELEMETRY_INTERVAL_MS)
                cpuTelemetry.sampleAndAppend()
            }
        }

        captureJob = serviceScope.launch(audioDispatcher) {
            runCaptureLoop()
        }

        // 引擎 A：实时流式字幕协程（单线程顺序消费，切后台 15s 自动释放原生内存）
        streamingJob?.cancel()
        streamingChannel = Channel(capacity = 6, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        streamingJob = serviceScope.launch(streamingDispatcher) {
            runStreamingAsrLoop()
        }
    }

    private suspend fun runStreamingAsrLoop() {
        val engine = StreamingZipformerEngine(this@CaptureService)
        updateSnapshot(forceImmediate = true) { it.copy(streamingEngineReady = engine.isModelAvailable()) }
        try {
            while (serviceScope.isActive) {
                // 切后台或离开首页后 15s 主动释放流式权重 (~160MB RAM)，前台则保活 90s
                val idleTimeout = if (!waveformObservedLocal && currentMode != CaptureMode.CONTINUOUS_HIFI) {
                    STREAMING_BG_RELEASE_MS
                } else {
                    STREAMING_IDLE_RELEASE_MS
                }
                val pcm = withTimeoutOrNull(idleTimeout) {
                    streamingChannel.receive()
                }
                if (pcm == null) {
                    if (engine.isLoaded()) {
                        engine.release()
                        updateSnapshot(forceImmediate = true) { it.copy(livePartialText = "") }
                    }
                    continue
                }
                if (pcm.isEmpty()) {
                    engine.resetStream()
                    updateSnapshot(forceImmediate = true) { it.copy(livePartialText = "") }
                    continue
                }
                val state = runCatching { engine.acceptPcm16(pcm, pcm.size) }.getOrNull()
                if (state != null) {
                    updateSnapshot(forceImmediate = true) {
                        it.copy(
                            streamingEngineReady = true,
                            livePartialText = state.partialText,
                            liveRecentText = state.recentSentences.lastOrNull().orEmpty(),
                        )
                    }
                } else {
                    updateSnapshot(forceImmediate = true) { it.copy(streamingEngineReady = engine.isModelAvailable()) }
                }
            }
        } finally {
            engine.release()
        }
    }

    private suspend fun runCaptureLoop() {
        val vad = runCatching { SileroVadEngine(this@CaptureService) }.getOrNull()
        vadEngine = vad
        val watchdog = ZeroPcmWatchdog()
        val batchClock = PcmBatchClock(CaptureReadPolicy.SAMPLE_RATE_HZ)

        val segmenter = SpeechSegmenter(
            sink = object : SpeechSegmenter.Sink {
                override fun onSegmentOpen(startEpochMs: Long) {
                    spooler.openSegment(startEpochMs)
                    updateSnapshot(forceImmediate = true) { it.copy(runState = CaptureRunState.RECORDING_SPEECH) }
                }

                override fun onSegmentPcm(samples: ShortArray, offset: Int, length: Int, playbackSamples: Int) {
                    spooler.writePcm(samples, offset, length)
                }

                override fun onSegmentConfirmed(voicedSamples: Int) {
                    spooler.markConfirmed(voicedSamples)
                }

                override fun onSegmentClose(
                    endEpochMs: Long,
                    totalSamples: Int,
                    voicedSamples: Int,
                    playbackSamples: Int,
                    confirmed: Boolean,
                ) {
                    val sealed = spooler.closeSegment(
                        endEpochMs = endEpochMs,
                        totalSamples = totalSamples,
                        voicedSamples = voicedSamples,
                        playbackSamples = playbackSamples,
                        confirmed = confirmed,
                    )
                    if (!userPaused) {
                        updateSnapshot(forceImmediate = true) { it.copy(runState = CaptureRunState.LISTENING) }
                    }
                    if (sealed != null) {
                        enqueueEncode(sealed, CaptureMode.VAD_ECO)
                    }
                }
            },
        )

        var hifiActive = false
        var hifiStartMs = 0L
        var hifiSamples = 0
        var hifiPlaybackSamples = 0

        val readBuffer = ShortArray(CaptureReadPolicy.BATCH_READ_SAMPLES)

        while (serviceScope.isActive) {
            if (userPaused) {
                segmenter.flush(System.currentTimeMillis())
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        System.currentTimeMillis(), hifiSamples, hifiSamples, hifiPlaybackSamples, keep
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                }
                streamingChannel.trySend(ShortArray(0))
                delay(250L)
                continue
            }

            // 本机外放策略为 NO_RECORD 且当前扬声器正在外放 -> 暂停录并等停播 2s 稳定后再开
            if (currentPlaybackPolicy == PlaybackPolicy.NO_RECORD && playbackMonitor.isSpeakerPlaying.value) {
                segmenter.flush(System.currentTimeMillis())
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        System.currentTimeMillis(), hifiSamples, hifiSamples, hifiPlaybackSamples, keep
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                }
                streamingChannel.trySend(ShortArray(0))
                updateSnapshot(forceImmediate = true) { it.copy(runState = CaptureRunState.PAUSED_PLAYBACK, isSpeakerPlaying = true) }
                releaseWakeLock()
                while (serviceScope.isActive && !userPaused &&
                    currentPlaybackPolicy == PlaybackPolicy.NO_RECORD &&
                    playbackMonitor.isSpeakerPlaying.value
                ) {
                    delay(300L)
                }
                delay(2_000L) // 停播 2s 稳定防抖
                if (!userPaused) acquireWakeLock()
                continue
            }

            val recorder = createPhoneAudioRecord()
            if (recorder == null) {
                updateSnapshot(forceImmediate = true) { it.copy(warningBanner = "麦克风初始化失败，3 秒后重试") }
                delay(3_000L)
                continue
            }

            batchClock.reset()
            vad?.resetAll()

            try {
                recorder.startRecording()
                var needReopen = false

                while (serviceScope.isActive && !userPaused && !needReopen) {
                    val speakerNow = playbackMonitor.isSpeakerPlaying.value
                    if (currentPlaybackPolicy == PlaybackPolicy.NO_RECORD && speakerNow) {
                        break
                    }

                    val desiredSamples = CaptureReadPolicy.readChunkSamples(
                        screenInteractive = powerManager.isInteractive,
                        waveformObserved = waveformObservedLocal,
                    )
                    val read = recorder.read(readBuffer, 0, desiredSamples, AudioRecord.READ_BLOCKING)
                    val readDoneMs = System.currentTimeMillis()
                    if (read <= 0) {
                        needReopen = true
                        break
                    }

                    val batchStartMs = batchClock.advance(read, readDoneMs)
                    val batchDurationMs = (read * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ
                    val silenced = isRecorderSilenced(recorder)

                    // 红线：手机麦被系统静音时保持 AudioRecord 打开，仅丢弃静音帧，绝不重开抢占输入法！
                    if (silenced) {
                        segmenter.flush(readDoneMs)
                        if (hifiActive) {
                            val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                            val sealed = spooler.closeSegment(
                                readDoneMs, hifiSamples, hifiSamples, hifiPlaybackSamples, keep
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                        }
                        streamingChannel.trySend(ShortArray(0))
                        updateSnapshot(forceImmediate = true) {
                            it.copy(
                                runState = CaptureRunState.SILENCED_SYSTEM,
                                isSilenced = true,
                                liveRms = 0f,
                                liveVadProb = 0f,
                            )
                        }
                        continue
                    }

                    // 20s 僵尸全零麦检测
                    when (watchdog.onBatch(readBuffer, read, batchDurationMs, isSilenced = false)) {
                        ZeroPcmWatchdog.Action.OK -> Unit
                        ZeroPcmWatchdog.Action.REOPEN_MIC -> {
                            needReopen = true
                            break
                        }
                        ZeroPcmWatchdog.Action.REOPEN_AND_ALERT_SILENT_MIC -> {
                            postSilentMicAlert()
                            updateSnapshot(forceImmediate = true) { it.copy(warningBanner = "检测到连续全零麦，已自动退避重连") }
                            needReopen = true
                            break
                        }
                    }

                    val batchRms = SileroVadEngine.computeRms(readBuffer, read)
                    val mode = currentMode

                    // 仅在前台可见或专注会议模式下推送 PCM 给引擎 A（流式实时字幕）；24h 息屏省电档零开销
                    if (waveformObservedLocal || mode == CaptureMode.CONTINUOUS_HIFI) {
                        streamingChannel.trySend(readBuffer.copyOf(read))
                    }

                    if (mode == CaptureMode.CONTINUOUS_HIFI) {
                        // 若刚从 VAD 切换过来，先安全封口 VAD 段
                        if (segmenter.isActive()) segmenter.flush(batchStartMs)

                        if (!hifiActive) {
                            hifiActive = true
                            hifiStartMs = batchStartMs
                            hifiSamples = 0
                            hifiPlaybackSamples = 0
                            spooler.openSegment(hifiStartMs)
                            spooler.markConfirmed(1)
                        }
                        spooler.writePcm(readBuffer, 0, read)
                        hifiSamples += read
                        if (speakerNow) hifiPlaybackSamples += read

                        updateSnapshot {
                            it.copy(
                                runState = CaptureRunState.RECORDING_SPEECH,
                                isSilenced = false,
                                isSpeakerPlaying = speakerNow,
                                liveRms = batchRms,
                                liveVadProb = 1f,
                            )
                        }

                        if (hifiSamples >= HIFI_CHUNK_SAMPLES) {
                            val endMs = batchStartMs + batchDurationMs
                            val sealed = spooler.closeSegment(
                                endMs, hifiSamples, hifiSamples, hifiPlaybackSamples, true
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                        }
                    } else {
                        // VAD_ECO 模式：若刚从高保真连录切回，先封口连录段（过滤 <1s 切换碎段）
                        if (hifiActive) {
                            val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                            val sealed = spooler.closeSegment(
                                batchStartMs, hifiSamples, hifiSamples, hifiPlaybackSamples, keep
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                        }

                        if (vad != null) {
                            var peakProb = 0f
                            vad.processBatch(readBuffer, 0, read, batchStartMs) { framePcm, frameStartMs, prob, _, isSpeech ->
                                if (prob > peakProb) peakProb = prob
                                segmenter.acceptFrame(
                                    samples = framePcm,
                                    offset = 0,
                                    length = SileroVadEngine.FRAME_SAMPLES,
                                    frameStartEpochMs = frameStartMs,
                                    isSpeech = isSpeech,
                                    isPlayback = speakerNow,
                                )
                            }
                            updateSnapshot {
                                it.copy(
                                    runState = if (segmenter.isActive()) CaptureRunState.RECORDING_SPEECH else CaptureRunState.LISTENING,
                                    isSilenced = false,
                                    isSpeakerPlaying = speakerNow,
                                    liveRms = batchRms,
                                    liveVadProb = peakProb,
                                )
                            }
                        } else {
                            // 若 Silero 模型缺失，退化为能量门限分段防崩溃
                            val energySpeech = batchRms >= SileroVadEngine.DEFAULT_RMS_GATE * 3f
                            segmenter.acceptFrame(readBuffer, 0, read, batchStartMs, energySpeech, speakerNow)
                        }
                    }
                }
            } catch (_: Throwable) {
                // 异常时走安全释放与退避重开
            } finally {
                segmenter.flush(System.currentTimeMillis())
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        System.currentTimeMillis(), hifiSamples, hifiSamples, hifiPlaybackSamples, keep
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI)
                }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }

            if (serviceScope.isActive && !userPaused) {
                delay(watchdog.recommendedRetryDelayMs())
            }
        }

        vad?.close()
        vadEngine = null
    }

    private fun enqueueEncode(sealed: SegmentSpooler.SealedPcm, mode: CaptureMode) {
        serviceScope.launch(encoderDispatcher) {
            val baseName = "chunk_${sealed.startEpochMs}"
            val encoded = runCatching {
                encoder.encodePcmFile(sealed.pcmFile, spooler.audioDir, baseName)
            }.getOrNull()
            sealed.pcmFile.delete()
            if (encoded == null) return@launch

            val durationMs = ((sealed.totalSamples * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ).coerceAtLeast(1L)
            val playbackMs = (sealed.playbackSamples * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ
            val skipPlayback = currentPlaybackPolicy == PlaybackPolicy.SKIP_TRANSCRIBE &&
                playbackMs * 2L >= durationMs

            val entity = AudioChunkEntity(
                startAtMs = sealed.startEpochMs,
                endAtMs = sealed.endEpochMs,
                durationMs = durationMs,
                logicalDate = LogicalClock.logicalDateOf(sealed.startEpochMs, dayBoundaryHour),
                captureMode = mode.name,
                sourceId = SOURCE_PHONE_MIC,
                codec = encoded.codec,
                filePath = encoded.file.absolutePath,
                fileSizeBytes = encoded.sizeBytes,
                playbackMs = playbackMs,
                asrStatus = if (skipPlayback) "SKIPPED_PLAYBACK" else "PENDING",
                voiceprintStatus = "PENDING",
            )
            // Room WAL + enableMultiInstanceInvalidation() 会自动通知主进程 AsrQueueCoordinator 立刻接手转写
            captureDb.audioChunkDao().insert(entity)
            updateSnapshot(forceImmediate = true) {
                it.copy(
                    sessionChunksSealed = it.sessionChunksSealed + 1,
                    lastCodec = encoded.codec,
                )
            }
            updateOngoingNotification()
        }
    }

    private suspend fun encodeAndSaveRecovered(pcmFile: File) {
        val startMs = pcmFile.nameWithoutExtension.substringBefore('_').toLongOrNull()
            ?: System.currentTimeMillis()
        val samples = (pcmFile.length() / 2L).toInt()
        val durationMs = ((samples * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ).coerceAtLeast(1L)
        val encoded = runCatching {
            encoder.encodePcmFile(pcmFile, spooler.audioDir, "recovered_$startMs")
        }.getOrNull()
        pcmFile.delete()
        if (encoded == null) return
        captureDb.audioChunkDao().insert(
            AudioChunkEntity(
                startAtMs = startMs,
                endAtMs = startMs + durationMs,
                durationMs = durationMs,
                logicalDate = LogicalClock.logicalDateOf(startMs, dayBoundaryHour),
                captureMode = CaptureMode.VAD_ECO.name,
                sourceId = SOURCE_PHONE_MIC,
                codec = encoded.codec,
                filePath = encoded.file.absolutePath,
                fileSizeBytes = encoded.sizeBytes,
                playbackMs = 0L,
                asrStatus = "PENDING",
                voiceprintStatus = "PENDING",
            ),
        )
    }

    private fun createQuickBookmarkNow() {
        val now = System.currentTimeMillis()
        serviceScope.launch(Dispatchers.IO) {
            captureDb.memoryDao().insertBookmark(
                BookmarkEntity(
                    createdAtMs = now,
                    logicalDate = LogicalClock.logicalDateOf(now, dayBoundaryHour),
                    windowStartMs = now - 30_000L,
                    windowEndMs = now + 30_000L,
                    note = "",
                    source = "NOTIFICATION",
                ),
            )
        }
    }

    private fun createPhoneAudioRecord(): AudioRecord? {
        if (!hasRecordPermission()) return null
        val minBuf = AudioRecord.getMinBufferSize(
            CaptureReadPolicy.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufBytes = CaptureReadPolicy.recommendedBufferBytes(minBuf)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val builtinMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC }

        for (src in sources) {
            val rec = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(CaptureReadPolicy.SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .build()
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                if (builtinMic != null) {
                    rec.preferredDevice = builtinMic
                }
                return rec
            }
            rec?.release()
        }
        return null
    }

    private fun isRecorderSilenced(recorder: AudioRecord): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { recorder.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)
        } else {
            false
        }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daytalk:capture").apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(12L * 60L * 60L * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
    }

    private fun stopCaptureInternal() {
        userPaused = true
        captureJob?.cancel()
        captureJob = null
        streamingJob?.cancel()
        streamingJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        playbackMonitor.stop()
        spooler.abortActive()
        releaseWakeLock()
        updateSnapshot(forceImmediate = true) {
            it.copy(
                runState = CaptureRunState.STOPPED,
                liveRms = 0f,
                liveVadProb = 0f,
                livePartialText = "",
            )
        }
    }

    private fun buildOngoingNotification(): Notification {
        val snap = localSnapshot.value
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val markPi = serviceActionPi(ACTION_BOOKMARK_NOW, 1)
        val modePi = serviceActionPi(ACTION_TOGGLE_MODE, 2)
        val pausePi = serviceActionPi(ACTION_PAUSE_TOGGLE, 3)

        val title = "DayTalk · ${snap.runState.label}（${snap.captureMode.label}）"
        val body = "外放：${snap.playbackPolicy.label} · 本次已存 ${snap.sessionChunksSealed} 段"
        return NotificationCompat.Builder(this, DayTalkApp.CHANNEL_CAPTURE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "📍记一下", markPi)
            .addAction(0, if (snap.captureMode == CaptureMode.VAD_ECO) "切高保真" else "切省电档", modePi)
            .addAction(0, if (userPaused) "继续" else "暂停", pausePi)
            .build()
    }

    private fun updateOngoingNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID_ONGOING, buildOngoingNotification())
    }

    private fun postSilentMicAlert() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, DayTalkApp.CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("DayTalk 检测到僵尸全零麦")
            .setContentText("连续 3 次 20 秒无声，已自动退避重连，请确认麦克风未被其他应用锁死")
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID_ALERT, notif)
    }

    private fun serviceActionPi(action: String, reqCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            reqCode,
            Intent(this, CaptureService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    override fun onDestroy() {
        if (!intentionalStop) {
            // 非主动停止（例如被系统强杀）保留 wasActive 与 lastHeartbeatMs 供重启提醒与缺口补记
            CaptureRuntimeConfig.update(this) {
                it.copy(liveRunning = false, liveRunState = CaptureRunState.STOPPED)
            }
        }
        stopCaptureInternal()
        ipcClients.clear()
        incomingIpcHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        audioDispatcher.close()
        encoderDispatcher.close()
        streamingDispatcher.close()
        runCatching { captureDb.close() }
        DayTalkTileService.requestTileSync(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = ipcMessenger.binder

    companion object {
        const val SOURCE_PHONE_MIC = "phone_builtin_mic"
        private const val HIFI_CHUNK_SAMPLES = 30 * CaptureReadPolicy.SAMPLE_RATE_HZ // 30s
        private const val HIFI_MIN_SAVE_SAMPLES = 1 * CaptureReadPolicy.SAMPLE_RATE_HZ // 1s，滤掉切换模式瞬态碎段
        private const val STREAMING_IDLE_RELEASE_MS = 90_000L
        private const val STREAMING_BG_RELEASE_MS = 15_000L
        private const val TELEMETRY_INTERVAL_MS = 10L * 60L * 1000L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val NOTIFICATION_ID_ONGOING = 1001
        private const val NOTIFICATION_ID_ALERT = 1002

        const val ACTION_START = "com.daytalk.app.action.START"
        const val ACTION_STOP = "com.daytalk.app.action.STOP"
        const val ACTION_PAUSE_TOGGLE = "com.daytalk.app.action.PAUSE_TOGGLE"
        const val ACTION_TOGGLE_MODE = "com.daytalk.app.action.TOGGLE_MODE"
        const val ACTION_CYCLE_PLAYBACK_POLICY = "com.daytalk.app.action.CYCLE_PLAYBACK_POLICY"
        const val ACTION_BOOKMARK_NOW = "com.daytalk.app.action.BOOKMARK_NOW"
        const val ACTION_SYNC_CONFIG = "com.daytalk.app.action.SYNC_CONFIG"

        const val MSG_REGISTER_CLIENT = 101
        const val MSG_UNREGISTER_CLIENT = 102
        const val MSG_SET_WAVEFORM_OBSERVED = 103
        const val MSG_SYNC_CONFIG = 104
        const val MSG_ACTION_PAUSE_TOGGLE = 105
        const val MSG_ACTION_TOGGLE_MODE = 106
        const val MSG_ACTION_BOOKMARK_NOW = 107
        const val MSG_ACTION_STOP = 108
        const val MSG_SNAPSHOT_UPDATE = 201

        val snapshot: StateFlow<CaptureSnapshot>
            get() = CaptureBridge.snapshot

        fun setWaveformObserved(context: Context, observed: Boolean) {
            CaptureBridge.setWaveformObserved(context, observed)
        }

        fun start(context: Context) {
            CaptureBridge.startCapture(context)
        }

        fun stop(context: Context) {
            CaptureBridge.stopCapture(context)
        }

        fun togglePause(context: Context) {
            CaptureBridge.togglePause(context)
        }

        fun toggleCaptureMode(context: Context) {
            CaptureBridge.toggleCaptureMode(context)
        }

        fun quickBookmark(context: Context) {
            CaptureBridge.quickBookmark(context)
        }
    }
}
