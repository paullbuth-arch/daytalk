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
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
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
import com.daytalk.app.core.AudioInputMode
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

enum class CaptureRunState(val label: String) {
    STOPPED("未录音"),
    LISTENING("正在监听"),
    RECORDING_SPEECH("正在录人声"),
    PAUSED_USER("已手动暂停"),
    PAUSED_PLAYBACK("外放暂停中"),
    PAUSED_CALL("通话中让麦"),
    PAUSED_SELF_PLAYBACK("回放中暂停"),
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
    val activeSourceId: String = CaptureService.SOURCE_PHONE_MIC,
    val activeSourceLabel: String = "手机麦克风",
    val warningBanner: String? = null,
    val startedAtMs: Long = 0L,
    val streamingEngineReady: Boolean = false,
    val livePartialText: String = "",
    val liveRecentText: String = "",
)

/**
 * DayTalk 24 小时自适应低功耗采集前台服务（独立进程 `:capture`）：
 * - WakeLock 20 分钟滚动续期，突破 12h 上限；
 * - Android 14–16 FGS 启动异常安全降级提醒，永不因 START_STICKY / 锁屏磁贴直接崩溃；
 * - 停服务有序打断阻塞读 → flush 尾段 → 等编码落库 → 关库，零尾段丢失与并发竞态；
 * - 支持蓝牙耳机 / USB / 有线外接麦自动切换与断开无缝回切手机麦；
 * - 剩余存储 < 500 MB 自动保护停录；完整记录 USER_PAUSED / SILENCED / PLAYBACK_PAUSED / SILENT_MIC / KILLED 缺口。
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
    private lateinit var audioManager: AudioManager
    private lateinit var captureDb: DayTalkDatabase
    private lateinit var oggCrashGuard: OggCrashGuard
    private lateinit var cpuTelemetry: ThreadCpuTelemetry
    private lateinit var playbackMonitor: PlaybackMonitor
    private lateinit var spooler: SegmentSpooler
    private lateinit var encoder: AudioChunkEncoder
    private var vadEngine: SileroVadEngine? = null

    private val localSnapshot = MutableStateFlow(CaptureSnapshot())
    private val ipcClients = CopyOnWriteArraySet<Messenger>()
    private val pendingEncodes = AtomicInteger(0)

    @Volatile private var lastBroadcastUptimeMs: Long = 0L
    @Volatile private var waveformObservedLocal: Boolean = false
    @Volatile private var intentionalStop: Boolean = false
    @Volatile private var activeRecorder: AudioRecord? = null
    @Volatile private var inputDeviceChanged: Boolean = false
    @Volatile private var currentSourceId: String = SOURCE_PHONE_MIC
    @Volatile private var currentSourceLabel: String = "手机麦克风"

    private var wakeLock: PowerManager.WakeLock? = null
    private var captureJob: Job? = null
    private var telemetryJob: Job? = null
    private var heartbeatJob: Job? = null
    private var streamingJob: Job? = null
    private var callWatcherJob: Job? = null
    private var streamingChannel = Channel<ShortArray>(capacity = 6, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile private var userPaused = false
    @Volatile private var userPauseStartMs: Long = 0L
    @Volatile private var currentMode: CaptureMode = CaptureMode.VAD_ECO
    @Volatile private var currentPlaybackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST
    @Volatile private var currentAudioInputMode: AudioInputMode = AudioInputMode.AUTO_EXTERNAL
    @Volatile private var allowBluetoothMic: Boolean = false
    @Volatile private var externalMicFallbackToBuiltin: Boolean = false
    @Volatile private var streamingCaptionEnabled: Boolean = false
    @Volatile private var dayBoundaryHour: Int = 4
    @Volatile private var selfPlaybackActive: Boolean = false
    @Volatile private var selfPlaybackCooldownUntilUptimeMs: Long = 0L

    private val inputDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { isUsableExternalInputDevice(it) } &&
                currentAudioInputMode == AudioInputMode.AUTO_EXTERNAL
            ) {
                externalMicFallbackToBuiltin = false
                inputDeviceChanged = true
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { isExternalInputDevice(it) }) {
                externalMicFallbackToBuiltin = false
                if (currentSourceId != SOURCE_PHONE_MIC) {
                    inputDeviceChanged = true
                }
            }
        }
    }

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
                if (ipcClients.isEmpty()) {
                    waveformObservedLocal = false
                    selfPlaybackActive = false
                }
                true
            }
            MSG_SET_WAVEFORM_OBSERVED -> {
                val nextObserved = (msg.arg1 == 1)
                val turnedOff = waveformObservedLocal && !nextObserved
                waveformObservedLocal = nextObserved
                if (turnedOff) {
                    streamingChannel.trySend(ShortArray(0))
                }
                true
            }
            MSG_SET_SELF_PLAYBACK -> {
                val active = (msg.arg1 == 1)
                selfPlaybackActive = active
                if (active) {
                    runCatching { activeRecorder?.stop() }
                } else {
                    selfPlaybackCooldownUntilUptimeMs = SystemClock.uptimeMillis() + SELF_PLAYBACK_COOLDOWN_MS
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
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        captureDb = DayTalkDatabase.build(this)
        oggCrashGuard = OggCrashGuard(this).also { it.inspectPreviousCrashOnStartup() }
        cpuTelemetry = ThreadCpuTelemetry(this)
        spooler = SegmentSpooler(this)
        encoder = AudioChunkEncoder(oggCrashGuard)
        playbackMonitor = PlaybackMonitor(this, serviceScope)

        val rt = CaptureRuntimeConfig.read(this)
        currentMode = rt.captureMode
        currentPlaybackPolicy = rt.playbackPolicy
        currentAudioInputMode = rt.audioInputMode
        allowBluetoothMic = rt.allowBluetoothMic
        streamingCaptionEnabled = rt.streamingCaptionEnabled
        dayBoundaryHour = rt.dayBoundaryHour

        runCatching { audioManager.registerAudioDeviceCallback(inputDeviceCallback, Handler(Looper.getMainLooper())) }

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
                val ok = startCaptureForeground()
                return if (ok) START_STICKY else START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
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
        val now = System.currentTimeMillis()
        if (!userPaused) {
            userPaused = true
            userPauseStartMs = now
        } else {
            userPaused = false
            val pauseStart = userPauseStartMs
            userPauseStartMs = 0L
            if (pauseStart > 0L && now - pauseStart >= MIN_RECORDABLE_GAP_MS) {
                recordGapAsync(pauseStart, now, "USER_PAUSED")
            }
        }
        val nextState = if (userPaused) CaptureRunState.PAUSED_USER else CaptureRunState.LISTENING
        updateSnapshot(forceImmediate = true) { it.copy(runState = nextState) }
        CaptureRuntimeConfig.update(this) { it.copy(liveRunState = nextState, lastHeartbeatMs = now) }
        if (userPaused) {
            runCatching { activeRecorder?.stop() }
            releaseWakeLock()
        } else {
            acquireOrRenewWakeLock()
        }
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
        extras.getString("audioInputMode")?.let { raw ->
            runCatching { AudioInputMode.valueOf(raw) }.getOrNull()?.let { nextInput ->
                if (nextInput != currentAudioInputMode) {
                    currentAudioInputMode = nextInput
                    externalMicFallbackToBuiltin = false
                    inputDeviceChanged = true
                }
            }
        }
        if (extras.containsKey("allowBluetoothMic")) {
            val nextAllowBt = extras.getBoolean("allowBluetoothMic", false)
            if (nextAllowBt != allowBluetoothMic) {
                allowBluetoothMic = nextAllowBt
                externalMicFallbackToBuiltin = false
                inputDeviceChanged = true
            }
        }
        if (extras.containsKey("streamingCaptionEnabled")) {
            val nextStream = extras.getBoolean("streamingCaptionEnabled", false)
            if (streamingCaptionEnabled && !nextStream) {
                streamingChannel.trySend(ShortArray(0))
            }
            streamingCaptionEnabled = nextStream
        }
        if (extras.containsKey("dayBoundaryHour")) {
            dayBoundaryHour = extras.getInt("dayBoundaryHour", 4).coerceIn(0, 12)
        }
        CaptureRuntimeConfig.update(this) {
            it.copy(
                captureMode = currentMode,
                playbackPolicy = currentPlaybackPolicy,
                audioInputMode = currentAudioInputMode,
                allowBluetoothMic = allowBluetoothMic,
                streamingCaptionEnabled = streamingCaptionEnabled,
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
            prev.activeSourceId != next.activeSourceId ||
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
        if (ipcClients.isEmpty()) {
            waveformObservedLocal = false
            selfPlaybackActive = false
        }
    }

    private fun sendSnapshotToClient(client: Messenger, snap: CaptureSnapshot) {
        try {
            val bundle = CaptureBridge.snapshotToBundle(snap)
            client.send(Message.obtain(null, MSG_SNAPSHOT_UPDATE).apply { data = bundle })
        } catch (_: Throwable) {
            ipcClients.remove(client)
        }
    }

    private fun startCaptureForeground(): Boolean {
        intentionalStop = false
        val rt = CaptureRuntimeConfig.read(this)
        currentMode = rt.captureMode
        currentPlaybackPolicy = rt.playbackPolicy
        currentAudioInputMode = rt.audioInputMode
        allowBluetoothMic = rt.allowBluetoothMic
        streamingCaptionEnabled = rt.streamingCaptionEnabled
        dayBoundaryHour = rt.dayBoundaryHour

        if (isStorageCriticallyLow()) {
            updateSnapshot(forceImmediate = true) {
                it.copy(
                    runState = CaptureRunState.STOPPED,
                    warningBanner = "手机剩余空间不足 500 MB，已自动停止录音保护数据",
                )
            }
            stopSelf()
            return false
        }

        val notification = buildOngoingNotification()
        val fgsOk = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID_ONGOING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID_ONGOING, notification)
            }
            true
        }.getOrElse { e ->
            // Android 14–16 禁止后台直接启动麦克风前台服务时，安全降级为高优通知一键恢复，绝不崩溃
            postFgsRecoveryAlert(e.message ?: "系统限制后台开麦")
            CaptureRuntimeConfig.update(this) {
                it.copy(liveRunning = false, liveRunState = CaptureRunState.STOPPED)
            }
            stopSelf()
            false
        }
        if (!fgsOk) return false

        if (captureJob?.isActive == true) return true
        userPaused = false
        userPauseStartMs = 0L
        acquireOrRenewWakeLock()
        playbackMonitor.start()

        val nowMs = System.currentTimeMillis()
        CaptureRuntimeConfig.detectUnexpectedGap(rt, nowMs)?.let { (gapStart, gapEnd) ->
            recordGapAsync(gapStart, gapEnd, "KILLED")
        }

        CaptureRuntimeConfig.update(this) {
            it.copy(
                captureMode = currentMode,
                playbackPolicy = currentPlaybackPolicy,
                audioInputMode = currentAudioInputMode,
                allowBluetoothMic = allowBluetoothMic,
                streamingCaptionEnabled = streamingCaptionEnabled,
                dayBoundaryHour = dayBoundaryHour,
                wasActive = true,
                liveRunning = true,
                liveRunState = CaptureRunState.LISTENING,
                lastHeartbeatMs = nowMs,
            )
        }

        // 启动成功后自动清除历史恢复通知（含开机提醒与 FGS 降级提醒）
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID_FGS_RECOVERY)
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

        callWatcherJob?.cancel()
        callWatcherJob = serviceScope.launch {
            playbackMonitor.callState.collect { callState ->
                if (callState != CallAudioState.NONE) {
                    // 来电 / VoIP 语音会议切入瞬间立刻打断阻塞读并释放麦克风，零冲突
                    runCatching { activeRecorder?.stop() }
                }
            }
        }

        // 30 秒心跳落盘 + 滚动续租 WakeLock + 低空间保护监测
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val snap = localSnapshot.value
                val wakeAllowed = !userPaused && !intentionalStop &&
                    snap.runState != CaptureRunState.PAUSED_PLAYBACK &&
                    snap.runState != CaptureRunState.PAUSED_CALL &&
                    snap.runState != CaptureRunState.PAUSED_SELF_PLAYBACK
                if (wakeAllowed) {
                    acquireOrRenewWakeLock()
                }
                if (isStorageCriticallyLow() && !userPaused) {
                    userPaused = true
                    userPauseStartMs = System.currentTimeMillis()
                    runCatching { activeRecorder?.stop() }
                    releaseWakeLock()
                    updateSnapshot(forceImmediate = true) {
                        it.copy(
                            runState = CaptureRunState.PAUSED_USER,
                            warningBanner = "剩余空间不足 500 MB，已自动暂停录音，请在「我的」清理旧音频",
                        )
                    }
                    updateOngoingNotification()
                }
                CaptureRuntimeConfig.update(this@CaptureService) {
                    it.copy(
                        wasActive = !intentionalStop,
                        liveRunning = true,
                        liveRunState = localSnapshot.value.runState,
                        lastHeartbeatMs = System.currentTimeMillis(),
                    )
                }
            }
        }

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

        streamingJob?.cancel()
        streamingChannel = Channel(capacity = 6, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        streamingJob = serviceScope.launch(streamingDispatcher) {
            runStreamingAsrLoop()
        }
        return true
    }

    private suspend fun runStreamingAsrLoop() {
        val engine = StreamingZipformerEngine(this@CaptureService)
        updateSnapshot(forceImmediate = true) { it.copy(streamingEngineReady = engine.isModelAvailable()) }
        try {
            while (serviceScope.isActive) {
                // 仅在用户显式开启实时字幕且停留在首页时保活，其余 15s 内立即释放 ~180MB 原生权重
                val idleTimeout = if (!streamingCaptionEnabled || !waveformObservedLocal) {
                    STREAMING_BG_RELEASE_MS
                } else {
                    STREAMING_IDLE_RELEASE_MS
                }
                val pcm = withTimeoutOrNull(idleTimeout) {
                    streamingChannel.receive()
                }
                if (pcm == null || !streamingCaptionEnabled) {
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
                        enqueueEncode(sealed, CaptureMode.VAD_ECO, currentSourceId)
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
                        System.currentTimeMillis(), hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
                }
                streamingChannel.trySend(ShortArray(0))
                delay(250L)
                continue
            }

            if (selfPlaybackActive || SystemClock.uptimeMillis() < selfPlaybackCooldownUntilUptimeMs) {
                val pauseTs = System.currentTimeMillis()
                segmenter.flush(pauseTs)
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        pauseTs, hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
                }
                streamingChannel.trySend(ShortArray(0))
                updateSnapshot(forceImmediate = true) {
                    it.copy(
                        runState = CaptureRunState.PAUSED_SELF_PLAYBACK,
                        liveRms = 0f,
                        liveVadProb = 0f,
                    )
                }
                while (serviceScope.isActive && !userPaused &&
                    (selfPlaybackActive || SystemClock.uptimeMillis() < selfPlaybackCooldownUntilUptimeMs)
                ) {
                    delay(150L)
                }
                continue
            }

            val initialCallState = playbackMonitor.refreshCallStateNow()
            if (initialCallState != CallAudioState.NONE) {
                val callGapStart = System.currentTimeMillis()
                var callReason = if (initialCallState == CallAudioState.CELLULAR_CALL) "CALL_PAUSED" else "VOIP_PAUSED"
                segmenter.flush(callGapStart)
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        callGapStart, hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
                }
                streamingChannel.trySend(ShortArray(0))
                updateSnapshot(forceImmediate = true) {
                    it.copy(
                        runState = CaptureRunState.PAUSED_CALL,
                        isSilenced = false,
                        liveRms = 0f,
                        liveVadProb = 0f,
                    )
                }
                updateOngoingNotification()
                releaseWakeLock()
                while (serviceScope.isActive && !userPaused) {
                    val stateNow = playbackMonitor.refreshCallStateNow()
                    if (stateNow == CallAudioState.NONE) break
                    if (stateNow == CallAudioState.CELLULAR_CALL) callReason = "CALL_PAUSED"
                    delay(300L)
                }
                delay(1_500L)
                val callGapEnd = System.currentTimeMillis()
                if (callGapEnd - callGapStart >= MIN_RECORDABLE_GAP_MS) {
                    recordGapAsync(callGapStart, callGapEnd, callReason)
                }
                if (!userPaused) acquireOrRenewWakeLock()
                continue
            }

            if (currentPlaybackPolicy == PlaybackPolicy.NO_RECORD && playbackMonitor.isSpeakerPlaying.value) {
                val pbGapStart = System.currentTimeMillis()
                segmenter.flush(pbGapStart)
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        pbGapStart, hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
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
                delay(2_000L)
                val pbGapEnd = System.currentTimeMillis()
                if (pbGapEnd - pbGapStart >= MIN_RECORDABLE_GAP_MS) {
                    recordGapAsync(pbGapStart, pbGapEnd, "PLAYBACK_PAUSED")
                }
                if (!userPaused) acquireOrRenewWakeLock()
                continue
            }

            inputDeviceChanged = false
            val selection = createBestAudioRecord()
            if (selection == null) {
                updateSnapshot(forceImmediate = true) { it.copy(warningBanner = "麦克风初始化失败，3 秒后重试") }
                delay(3_000L)
                continue
            }

            val recorder = selection.recorder
            activeRecorder = recorder
            currentSourceId = selection.sourceId
            currentSourceLabel = selection.sourceLabel
            updateSnapshot(forceImmediate = true) {
                it.copy(
                    activeSourceId = selection.sourceId,
                    activeSourceLabel = selection.sourceLabel,
                    warningBanner = if (externalMicFallbackToBuiltin) {
                        "外接/蓝牙麦无音频信号，已自动回切手机麦克风"
                    } else {
                        null
                    },
                )
            }
            updateOngoingNotification()

            batchClock.reset()
            vad?.resetAll()
            var silencedStartMs = 0L

            try {
                recorder.startRecording()
                var needReopen = false

                while (serviceScope.isActive && !userPaused && !needReopen && !inputDeviceChanged && !selfPlaybackActive) {
                    if (playbackMonitor.refreshCallStateNow() != CallAudioState.NONE) {
                        break
                    }
                    val speakerNow = playbackMonitor.isSpeakerPlaying.value
                    val sustainedSpeakerNow = playbackMonitor.isSustainedSpeakerPlayback.value
                    if (currentPlaybackPolicy == PlaybackPolicy.NO_RECORD && speakerNow) {
                        break
                    }
                    val effectivePlaybackFlag = when (currentPlaybackPolicy) {
                        PlaybackPolicy.DIGEST -> sustainedSpeakerNow
                        PlaybackPolicy.SKIP_TRANSCRIBE -> speakerNow
                        PlaybackPolicy.NO_RECORD -> speakerNow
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

                    if (silenced) {
                        if (silencedStartMs == 0L) silencedStartMs = readDoneMs
                        segmenter.flush(readDoneMs)
                        if (hifiActive) {
                            val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                            val sealed = spooler.closeSegment(
                                readDoneMs, hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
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
                        if (playbackMonitor.refreshCallStateNow() != CallAudioState.NONE) {
                            break
                        }
                        continue
                    } else if (silencedStartMs > 0L) {
                        val silencedDuration = readDoneMs - silencedStartMs
                        if (silencedDuration >= MIN_RECORDABLE_GAP_MS) {
                            recordGapAsync(silencedStartMs, readDoneMs, "SILENCED")
                        }
                        silencedStartMs = 0L
                        if (silencedDuration >= 1_500L) {
                            // 系统解除静音后主动重开 AudioRecord，防止部分 ROM/HAL 会话假死
                            needReopen = true
                            break
                        }
                    }

                    when (watchdog.onBatch(readBuffer, read, batchDurationMs, isSilenced = false)) {
                        ZeroPcmWatchdog.Action.OK -> Unit
                        ZeroPcmWatchdog.Action.REOPEN_MIC -> {
                            if (currentSourceId != SOURCE_PHONE_MIC) {
                                externalMicFallbackToBuiltin = true
                            }
                            needReopen = true
                            break
                        }
                        ZeroPcmWatchdog.Action.REOPEN_AND_ALERT_SILENT_MIC -> {
                            if (currentSourceId != SOURCE_PHONE_MIC) {
                                externalMicFallbackToBuiltin = true
                            }
                            recordGapAsync(readDoneMs - 60_000L, readDoneMs, "SILENT_MIC")
                            postSilentMicAlert()
                            updateSnapshot(forceImmediate = true) {
                                it.copy(
                                    warningBanner = if (externalMicFallbackToBuiltin) {
                                        "外接/蓝牙麦连续无声，已自动回切手机麦克风"
                                    } else {
                                        "检测到连续无声麦，已自动退避重连"
                                    },
                                )
                            }
                            needReopen = true
                            break
                        }
                    }

                    val batchRms = SileroVadEngine.computeRms(readBuffer, read)
                    val mode = currentMode

                    // 仅当用户显式开启实时字幕且停留在首页时推送流式引擎，零后台常驻开销
                    if (streamingCaptionEnabled && waveformObservedLocal) {
                        streamingChannel.trySend(readBuffer.copyOf(read))
                    }

                    if (mode == CaptureMode.CONTINUOUS_HIFI) {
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
                        if (effectivePlaybackFlag) hifiPlaybackSamples += read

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
                                endMs, hifiSamples, hifiSamples, hifiPlaybackSamples, true,
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
                        }
                    } else {
                        if (hifiActive) {
                            val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                            val sealed = spooler.closeSegment(
                                batchStartMs, hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                            )
                            hifiActive = false
                            if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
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
                                    isPlayback = effectivePlaybackFlag,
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
                            val energySpeech = batchRms >= SileroVadEngine.DEFAULT_RMS_GATE * 3f
                            segmenter.acceptFrame(readBuffer, 0, read, batchStartMs, energySpeech, effectivePlaybackFlag)
                        }
                    }
                }
            } catch (_: Throwable) {
                // 异常时走安全释放与退避重开
            } finally {
                if (silencedStartMs > 0L) {
                    val now = System.currentTimeMillis()
                    if (now - silencedStartMs >= MIN_RECORDABLE_GAP_MS) {
                        recordGapAsync(silencedStartMs, now, "SILENCED")
                    }
                }
                segmenter.flush(System.currentTimeMillis())
                if (hifiActive) {
                    val keep = hifiSamples >= HIFI_MIN_SAVE_SAMPLES
                    val sealed = spooler.closeSegment(
                        System.currentTimeMillis(), hifiSamples, hifiSamples, hifiPlaybackSamples, keep,
                    )
                    hifiActive = false
                    if (sealed != null) enqueueEncode(sealed, CaptureMode.CONTINUOUS_HIFI, currentSourceId)
                }
                activeRecorder = null
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }

            if (serviceScope.isActive && !userPaused) {
                val retryDelay = if (inputDeviceChanged) 200L else watchdog.recommendedRetryDelayMs()
                delay(retryDelay)
            }
        }

        vad?.close()
        vadEngine = null
    }

    private fun enqueueEncode(sealed: SegmentSpooler.SealedPcm, mode: CaptureMode, sourceId: String) {
        pendingEncodes.incrementAndGet()
        serviceScope.launch(encoderDispatcher) {
            try {
                val baseName = "chunk_${sealed.startEpochMs}"
                val encoded = runCatching {
                    encoder.encodePcmFile(sealed.pcmFile, spooler.audioDir, baseName)
                }.getOrNull()
                sealed.pcmFile.delete()
                if (encoded == null) return@launch

                val durationMs = ((sealed.totalSamples * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ).coerceAtLeast(1L)
                val playbackMs = (sealed.playbackSamples * 1000L) / CaptureReadPolicy.SAMPLE_RATE_HZ
                val skipPlayback = (currentPlaybackPolicy == PlaybackPolicy.SKIP_TRANSCRIBE ||
                    currentPlaybackPolicy == PlaybackPolicy.DIGEST) &&
                    playbackMs * 2L >= durationMs

                val entity = AudioChunkEntity(
                    startAtMs = sealed.startEpochMs,
                    endAtMs = sealed.endEpochMs,
                    durationMs = durationMs,
                    logicalDate = LogicalClock.logicalDateOf(sealed.startEpochMs, dayBoundaryHour),
                    captureMode = mode.name,
                    sourceId = sourceId,
                    codec = encoded.codec,
                    filePath = encoded.file.absolutePath,
                    fileSizeBytes = encoded.sizeBytes,
                    playbackMs = playbackMs,
                    asrStatus = if (skipPlayback) "SKIPPED_PLAYBACK" else "PENDING",
                    voiceprintStatus = "PENDING",
                )
                captureDb.audioChunkDao().insert(entity)
                updateSnapshot(forceImmediate = true) {
                    it.copy(
                        sessionChunksSealed = it.sessionChunksSealed + 1,
                        lastCodec = encoded.codec,
                    )
                }
                updateOngoingNotification()
            } finally {
                pendingEncodes.decrementAndGet()
            }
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

    private fun recordGapAsync(startMs: Long, endMs: Long, reason: String) {
        if (endMs <= startMs) return
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                captureDb.memoryDao().insertCaptureGap(
                    CaptureGapEntity(
                        logicalDate = LogicalClock.logicalDateOf(endMs, dayBoundaryHour),
                        startAtMs = startMs,
                        endAtMs = endMs,
                        reason = reason,
                    ),
                )
            }
        }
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

    private data class SelectedRecorder(
        val recorder: AudioRecord,
        val sourceId: String,
        val sourceLabel: String,
    )

    private fun isBluetoothInputDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isExternalInputDevice(info: AudioDeviceInfo): Boolean = when (info.type) {
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> true
        else -> isBluetoothInputDevice(info)
    }

    private fun isUsableExternalInputDevice(info: AudioDeviceInfo): Boolean =
        isExternalInputDevice(info) && (allowBluetoothMic || !isBluetoothInputDevice(info))

    private fun createBestAudioRecord(): SelectedRecorder? {
        if (!hasRecordPermission()) return null
        val minBuf = AudioRecord.getMinBufferSize(
            CaptureReadPolicy.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufBytes = CaptureReadPolicy.recommendedBufferBytes(minBuf)

        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val builtinMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val preferredExternal = if (currentAudioInputMode == AudioInputMode.AUTO_EXTERNAL && !externalMicFallbackToBuiltin) {
            inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE }
                ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                ?: if (allowBluetoothMic) {
                    inputs.firstOrNull { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                        ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                } else {
                    null
                }
        } else {
            null
        }

        // 先尝试外接麦（若启用且存在），失败则自动无感回退机身内置麦
        if (preferredExternal != null) {
            val extRec = buildRecorderForDevice(preferredExternal, bufBytes)
            if (extRec != null) {
                val isBt = preferredExternal.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && preferredExternal.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                val name = preferredExternal.productName?.toString()?.trim().orEmpty()
                val label = when {
                    isBt -> if (name.isNotEmpty()) "蓝牙麦 · $name" else "蓝牙耳机麦"
                    else -> if (name.isNotEmpty()) "外接麦 · $name" else "外接麦克风"
                }
                return SelectedRecorder(
                    recorder = extRec,
                    sourceId = if (isBt) SOURCE_BT_HEADSET else SOURCE_EXTERNAL_MIC,
                    sourceLabel = label,
                )
            }
        }

        val builtinRec = buildRecorderForDevice(builtinMic, bufBytes) ?: return null
        return SelectedRecorder(
            recorder = builtinRec,
            sourceId = SOURCE_PHONE_MIC,
            sourceLabel = "手机麦克风",
        )
    }

    private fun buildRecorderForDevice(preferred: AudioDeviceInfo?, bufBytes: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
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
                if (preferred != null) {
                    rec.preferredDevice = preferred
                }
                return rec
            }
            rec?.release()
        }
        return null
    }

    private fun isStorageCriticallyLow(): Boolean = runCatching {
        spooler.audioDir.usableSpace in 1L until MIN_FREE_STORAGE_BYTES
    }.getOrDefault(false)

    private fun isRecorderSilenced(recorder: AudioRecord): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { recorder.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)
        } else {
            false
        }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun acquireOrRenewWakeLock() {
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "daytalk:capture").apply {
                setReferenceCounted(false)
            }
        }
        // 非引用计数 WakeLock 每次心跳滚动续租 20 分钟，24h 永不过期且崩溃时系统自动兜底释放
        runCatching { wakeLock?.acquire(WAKELOCK_ROLLING_MS) }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
    }

    private fun stopCaptureInternal() {
        userPaused = true
        runCatching { activeRecorder?.stop() }
        val job = captureJob
        captureJob = null
        job?.cancel()
        if (job != null) {
            runBlocking {
                withTimeoutOrNull(1_500L) { job.join() }
            }
        }
        streamingJob?.cancel()
        streamingJob = null
        callWatcherJob?.cancel()
        callWatcherJob = null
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
        val pausePi = serviceActionPi(ACTION_PAUSE_TOGGLE, 2)
        val stopPi = serviceActionPi(ACTION_STOP, 3)

        val title = "DayTalk · ${snap.runState.label}（${snap.captureMode.label}）"
        val body = "${snap.activeSourceLabel} · 外放：${snap.playbackPolicy.label} · 已存 ${snap.sessionChunksSealed} 段"
        return NotificationCompat.Builder(this, DayTalkApp.CHANNEL_CAPTURE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "记一下", markPi)
            .addAction(0, if (userPaused) "继续" else "暂停", pausePi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    private fun updateOngoingNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID_ONGOING, buildOngoingNotification()) }
    }

    private fun postFgsRecoveryAlert(reason: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_AUTO_START_CAPTURE, true)
        }
        val pi = PendingIntent.getActivity(
            this,
            1009,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(this, DayTalkApp.CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("点击恢复 DayTalk 伴随录音")
            .setContentText("系统限制后台直接启动麦克风（$reason），轻点通知立即继续")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOngoing(true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .addAction(0, "一键恢复监听", pi)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID_FGS_RECOVERY, notif) }
    }

    private fun postSilentMicAlert() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, DayTalkApp.CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("DayTalk 检测到僵尸全零麦")
            .setContentText("连续 3 次 20 秒无声，已自动退避重连，请确认麦克风未被其他应用锁死")
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID_ALERT, notif) }
    }

    private fun serviceActionPi(action: String, reqCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            reqCode,
            Intent(this, CaptureService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    override fun onDestroy() {
        runCatching { audioManager.unregisterAudioDeviceCallback(inputDeviceCallback) }
        if (!intentionalStop) {
            CaptureRuntimeConfig.update(this) {
                it.copy(liveRunning = false, liveRunState = CaptureRunState.STOPPED)
            }
        }
        stopCaptureInternal()
        // 等待最后一段编码落库完成，防止关闭 DB 导致尾段丢失或 SQLite 已关闭异常
        runBlocking {
            withTimeoutOrNull(2_500L) {
                while (pendingEncodes.get() > 0) {
                    delay(50L)
                }
            }
        }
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
        const val SOURCE_BT_HEADSET = "bt_headset"
        const val SOURCE_EXTERNAL_MIC = "external_mic"
        const val SOURCE_IMPORTED = "imported_audio"

        private const val HIFI_CHUNK_SAMPLES = 30 * CaptureReadPolicy.SAMPLE_RATE_HZ
        private const val HIFI_MIN_SAVE_SAMPLES = 1 * CaptureReadPolicy.SAMPLE_RATE_HZ
        private const val STREAMING_IDLE_RELEASE_MS = 90_000L
        private const val STREAMING_BG_RELEASE_MS = 15_000L
        private const val TELEMETRY_INTERVAL_MS = 10L * 60L * 1000L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val WAKELOCK_ROLLING_MS = 20L * 60L * 1000L
        private const val MIN_FREE_STORAGE_BYTES = 500L * 1024L * 1024L
        private const val MIN_RECORDABLE_GAP_MS = 15_000L
        private const val SELF_PLAYBACK_COOLDOWN_MS = 1_000L

        private const val NOTIFICATION_ID_ONGOING = 1001
        private const val NOTIFICATION_ID_ALERT = 1002
        private const val NOTIFICATION_ID_FGS_RECOVERY = 1003

        const val ACTION_START = "com.daytalk.app.action.START"
        const val ACTION_STOP = "com.daytalk.app.action.STOP"
        const val ACTION_PAUSE_TOGGLE = "com.daytalk.app.action.PAUSE_TOGGLE"
        const val ACTION_TOGGLE_MODE = "com.daytalk.app.action.TOGGLE_MODE"
        const val ACTION_CYCLE_PLAYBACK_POLICY = "com.daytalk.app.action.CYCLE_PLAYBACK_POLICY"
        const val ACTION_BOOKMARK_NOW = "com.daytalk.app.action.BOOKMARK_NOW"
        const val ACTION_SYNC_CONFIG = "com.daytalk.app.action.SYNC_CONFIG"

        const val MSG_REGISTER_CLIENT = 1
        const val MSG_UNREGISTER_CLIENT = 2
        const val MSG_SET_WAVEFORM_OBSERVED = 3
        const val MSG_SYNC_CONFIG = 4
        const val MSG_ACTION_PAUSE_TOGGLE = 5
        const val MSG_ACTION_TOGGLE_MODE = 6
        const val MSG_ACTION_BOOKMARK_NOW = 7
        const val MSG_ACTION_STOP = 8
        const val MSG_SET_SELF_PLAYBACK = 9
        const val MSG_SNAPSHOT_UPDATE = 100

        val snapshot: StateFlow<CaptureSnapshot> get() = CaptureBridge.snapshot

        fun start(context: Context, mode: CaptureMode? = null) = CaptureBridge.startCapture(context, mode)
        fun stop(context: Context) = CaptureBridge.stopCapture(context)
        fun togglePause(context: Context) = CaptureBridge.togglePause(context)
        fun toggleCaptureMode(context: Context) = CaptureBridge.toggleCaptureMode(context)
        fun quickBookmark(context: Context) = CaptureBridge.quickBookmark(context)
        fun setWaveformObserved(context: Context, observed: Boolean) = CaptureBridge.setWaveformObserved(context, observed)
    }
}
