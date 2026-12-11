package com.daytalk.app.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.content.ContextCompat
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.PlaybackPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 主进程 ↔ 独立采集进程 (`:capture`) 的轻量 Binder Messenger 桥接器：
 * - 使用 `flags = 0` 绑定（绝不会在用户未点开录时误拉起 `:capture` 进程）；
 * - 若 UI 主进程被系统回收或划掉后重新打开，`connect()` 会秒级重连已在后台持续录音的 `:capture`，无缝恢复波形、实时字幕与段数；
 * - 配置同步通过 Binder + 原子文件双通道送达，零 DataStore 跨进程冲突、零后台 `startService` 限制风险。
 */
object CaptureBridge {

    private val _snapshot = MutableStateFlow(CaptureSnapshot())
    val snapshot: StateFlow<CaptureSnapshot> = _snapshot.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clientMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            if (msg.what == CaptureService.MSG_SNAPSHOT_UPDATE) {
                _snapshot.value = bundleToSnapshot(msg.data)
                true
            } else {
                false
            }
        },
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var remoteMessenger: Messenger? = null
    @Volatile private var isBoundAttempted: Boolean = false
    @Volatile private var desiredWaveformObserved: Boolean = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val remote = Messenger(service)
            remoteMessenger = remote
            sendRegister(remote)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteMessenger = null
            _snapshot.value = CaptureSnapshot()
        }

        override fun onBindingDied(name: ComponentName?) {
            remoteMessenger = null
            isBoundAttempted = false
            _snapshot.value = CaptureSnapshot()
            appContext?.let { ctx ->
                mainHandler.postDelayed({ connect(ctx) }, 400L)
            }
        }
    }

    /**
     * 尝试挂接已经在运行的 `:capture` 服务（flags = 0，不会主动创建未启动的服务）。
     */
    @Synchronized
    fun connect(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        if (remoteMessenger != null) {
            sendRegister(remoteMessenger!!)
            return
        }
        if (isBoundAttempted) return
        val intent = Intent(appCtx, CaptureService::class.java)
        isBoundAttempted = runCatching {
            appCtx.bindService(intent, connection, 0)
        }.getOrDefault(false)
    }

    fun startCapture(context: Context) {
        val appCtx = context.applicationContext
        connect(appCtx)
        val intent = Intent(appCtx, CaptureService::class.java).setAction(CaptureService.ACTION_START)
        ContextCompat.startForegroundService(appCtx, intent)
    }

    fun stopCapture(context: Context) {
        val appCtx = context.applicationContext
        val remote = remoteMessenger
        if (remote != null) {
            val ok = runCatching {
                remote.send(Message.obtain(null, CaptureService.MSG_ACTION_STOP))
                true
            }.getOrDefault(false)
            if (ok) return
        }
        if (CaptureRuntimeConfig.read(appCtx).liveRunning) {
            runCatching {
                appCtx.startService(Intent(appCtx, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            }
        } else {
            CaptureRuntimeConfig.update(appCtx) {
                it.copy(wasActive = false, liveRunning = false, liveRunState = CaptureRunState.STOPPED, lastHeartbeatMs = 0L)
            }
            _snapshot.value = CaptureSnapshot()
        }
    }

    fun togglePause(context: Context) {
        val appCtx = context.applicationContext
        val remote = remoteMessenger
        if (remote != null) {
            val ok = runCatching {
                remote.send(Message.obtain(null, CaptureService.MSG_ACTION_PAUSE_TOGGLE))
                true
            }.getOrDefault(false)
            if (ok) return
        }
        if (CaptureRuntimeConfig.read(appCtx).liveRunning) {
            runCatching {
                appCtx.startService(Intent(appCtx, CaptureService::class.java).setAction(CaptureService.ACTION_PAUSE_TOGGLE))
            }
        }
    }

    fun toggleCaptureMode(context: Context) {
        val appCtx = context.applicationContext
        val remote = remoteMessenger
        if (remote != null) {
            val ok = runCatching {
                remote.send(Message.obtain(null, CaptureService.MSG_ACTION_TOGGLE_MODE))
                true
            }.getOrDefault(false)
            if (ok) return
        }
        if (CaptureRuntimeConfig.read(appCtx).liveRunning) {
            runCatching {
                appCtx.startService(Intent(appCtx, CaptureService::class.java).setAction(CaptureService.ACTION_TOGGLE_MODE))
            }
        }
    }

    fun quickBookmark(context: Context) {
        val appCtx = context.applicationContext
        val remote = remoteMessenger
        if (remote != null) {
            val ok = runCatching {
                remote.send(Message.obtain(null, CaptureService.MSG_ACTION_BOOKMARK_NOW))
                true
            }.getOrDefault(false)
            if (ok) return
        }
        if (CaptureRuntimeConfig.read(appCtx).liveRunning) {
            runCatching {
                appCtx.startService(Intent(appCtx, CaptureService::class.java).setAction(CaptureService.ACTION_BOOKMARK_NOW))
            }
        }
    }

    fun setWaveformObserved(context: Context, observed: Boolean) {
        desiredWaveformObserved = observed
        connect(context)
        val remote = remoteMessenger ?: return
        runCatching {
            remote.send(
                Message.obtain(null, CaptureService.MSG_SET_WAVEFORM_OBSERVED, if (observed) 1 else 0, 0),
            )
        }
    }

    /**
     * 主进程设置页变更采集模式/外放策略/凌晨日界线时，原子写入共享配置文件并实时经 Binder 推送到 `:capture`。
     */
    fun syncConfig(context: Context, settings: DayTalkSettings) {
        val appCtx = context.applicationContext
        CaptureRuntimeConfig.update(appCtx) {
            it.copy(
                captureMode = settings.captureMode,
                playbackPolicy = settings.playbackPolicy,
                dayBoundaryHour = settings.dayBoundaryHour,
            )
        }
        val remote = remoteMessenger ?: return
        runCatching {
            val msg = Message.obtain(null, CaptureService.MSG_SYNC_CONFIG).apply {
                data = Bundle().apply {
                    putString("captureMode", settings.captureMode.name)
                    putString("playbackPolicy", settings.playbackPolicy.name)
                    putInt("dayBoundaryHour", settings.dayBoundaryHour)
                }
            }
            remote.send(msg)
        }
    }

    private fun sendRegister(remote: Messenger) {
        runCatching {
            val msg = Message.obtain(
                null,
                CaptureService.MSG_REGISTER_CLIENT,
                if (desiredWaveformObserved) 1 else 0,
                0,
            ).apply {
                replyTo = clientMessenger
            }
            remote.send(msg)
        }
    }

    fun snapshotToBundle(snap: CaptureSnapshot): Bundle = Bundle().apply {
        putString("runState", snap.runState.name)
        putString("captureMode", snap.captureMode.name)
        putString("playbackPolicy", snap.playbackPolicy.name)
        putFloat("liveRms", snap.liveRms)
        putFloat("liveVadProb", snap.liveVadProb)
        putBoolean("isSpeakerPlaying", snap.isSpeakerPlaying)
        putBoolean("isSilenced", snap.isSilenced)
        putInt("sessionChunksSealed", snap.sessionChunksSealed)
        putString("lastCodec", snap.lastCodec)
        putString("warningBanner", snap.warningBanner)
        putLong("startedAtMs", snap.startedAtMs)
        putBoolean("streamingEngineReady", snap.streamingEngineReady)
        putString("livePartialText", snap.livePartialText)
        putString("liveRecentText", snap.liveRecentText)
    }

    fun bundleToSnapshot(b: Bundle): CaptureSnapshot = CaptureSnapshot(
        runState = b.getString("runState")?.let { runCatching { CaptureRunState.valueOf(it) }.getOrNull() }
            ?: CaptureRunState.STOPPED,
        captureMode = b.getString("captureMode")?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() }
            ?: CaptureMode.VAD_ECO,
        playbackPolicy = b.getString("playbackPolicy")?.let { runCatching { PlaybackPolicy.valueOf(it) }.getOrNull() }
            ?: PlaybackPolicy.DIGEST,
        liveRms = b.getFloat("liveRms", 0f),
        liveVadProb = b.getFloat("liveVadProb", 0f),
        isSpeakerPlaying = b.getBoolean("isSpeakerPlaying", false),
        isSilenced = b.getBoolean("isSilenced", false),
        sessionChunksSealed = b.getInt("sessionChunksSealed", 0),
        lastCodec = b.getString("lastCodec") ?: "-",
        warningBanner = b.getString("warningBanner"),
        startedAtMs = b.getLong("startedAtMs", 0L),
        streamingEngineReady = b.getBoolean("streamingEngineReady", false),
        livePartialText = b.getString("livePartialText").orEmpty(),
        liveRecentText = b.getString("liveRecentText").orEmpty(),
    )
}
