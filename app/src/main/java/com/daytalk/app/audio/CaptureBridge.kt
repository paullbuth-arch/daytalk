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
import com.daytalk.app.core.AudioInputMode
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.PlaybackPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 主进程 ↔ 独立采集进程 (`:capture`) 的轻量 Binder Messenger 桥接器。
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
    @Volatile private var desiredSelfPlaybackActive: Boolean = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val remote = Messenger(service)
            remoteMessenger = remote
            sendRegister(remote)
            if (desiredSelfPlaybackActive) {
                runCatching {
                    remote.send(Message.obtain(null, CaptureService.MSG_SET_SELF_PLAYBACK, 1, 0))
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteMessenger = null
            isBoundAttempted = false
            _snapshot.value = CaptureSnapshot()
            appContext?.let { ctx ->
                mainHandler.postDelayed({ connect(ctx) }, 600L)
            }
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

    fun startCapture(context: Context, mode: CaptureMode? = null) {
        val appCtx = context.applicationContext
        if (mode != null) {
            // 同步先写入共享配置，彻底消除切换模式启动时的 DataStore 异步竞态
            CaptureRuntimeConfig.update(appCtx) { it.copy(captureMode = mode) }
        }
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

    fun setSelfPlaybackActive(context: Context, active: Boolean) {
        desiredSelfPlaybackActive = active
        val remote = remoteMessenger ?: return
        runCatching {
            remote.send(
                Message.obtain(null, CaptureService.MSG_SET_SELF_PLAYBACK, if (active) 1 else 0, 0),
            )
        }
    }

    fun syncConfig(context: Context, settings: DayTalkSettings) {
        val appCtx = context.applicationContext
        CaptureRuntimeConfig.update(appCtx) {
            it.copy(
                captureMode = settings.captureMode,
                playbackPolicy = settings.playbackPolicy,
                audioInputMode = settings.audioInputMode,
                allowBluetoothMic = settings.allowBluetoothMic,
                streamingCaptionEnabled = settings.streamingCaptionEnabled,
                dayBoundaryHour = settings.dayBoundaryHour,
            )
        }
        val remote = remoteMessenger ?: return
        runCatching {
            val msg = Message.obtain(null, CaptureService.MSG_SYNC_CONFIG).apply {
                data = Bundle().apply {
                    putString("captureMode", settings.captureMode.name)
                    putString("playbackPolicy", settings.playbackPolicy.name)
                    putString("audioInputMode", settings.audioInputMode.name)
                    putBoolean("allowBluetoothMic", settings.allowBluetoothMic)
                    putBoolean("streamingCaptionEnabled", settings.streamingCaptionEnabled)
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
        putString("activeSourceId", snap.activeSourceId)
        putString("activeSourceLabel", snap.activeSourceLabel)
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
        activeSourceId = b.getString("activeSourceId") ?: CaptureService.SOURCE_PHONE_MIC,
        activeSourceLabel = b.getString("activeSourceLabel") ?: "手机麦克风",
        warningBanner = b.getString("warningBanner"),
        startedAtMs = b.getLong("startedAtMs", 0L),
        streamingEngineReady = b.getBoolean("streamingEngineReady", false),
        livePartialText = b.getString("livePartialText").orEmpty(),
        liveRecentText = b.getString("liveRecentText").orEmpty(),
    )
}
