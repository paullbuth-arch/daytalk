package com.daytalk.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class CallAudioState {
    NONE,
    CELLULAR_CALL,
    VOIP_CALL,
}

/**
 * 事件驱动声学环境监听器（零空闲轮询、零额外权限）：
 * - 通过 AudioPlaybackCallback + AudioDeviceCallback + OnModeChangedListener(API 31+) 驱动；
 * - 区分短外放（≤15s 如微信语音条）与持续外放（>15s 如抖音/酷狗/播客）；
 * - 忽略导航播报/闹钟/提示音，避免开车聊天被误打断；
 * - 实时识别蜂窝电话（MODE_IN_CALL/MODE_RINGTONE）与 VoIP 语音会议（MODE_IN_COMMUNICATION），主动让麦防冲突。
 */
class PlaybackMonitor(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val signal = Channel<Unit>(Channel.CONFLATED)

    private val _isSpeakerPlaying = MutableStateFlow(false)
    val isSpeakerPlaying: StateFlow<Boolean> = _isSpeakerPlaying.asStateFlow()

    private val _isSustainedSpeakerPlayback = MutableStateFlow(false)
    val isSustainedSpeakerPlayback: StateFlow<Boolean> = _isSustainedSpeakerPlayback.asStateFlow()

    private val _callState = MutableStateFlow(CallAudioState.NONE)
    val callState: StateFlow<CallAudioState> = _callState.asStateFlow()

    @Volatile private var speakerStartUptimeMs: Long = 0L
    private var monitorJob: Job? = null
    private var registered = false
    private var modeListener: Any? = null

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            signal.trySend(Unit)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            signal.trySend(Unit)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            signal.trySend(Unit)
        }
    }

    fun start() {
        if (registered) return
        registered = true
        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                _callState.value = classifyAudioMode(mode)
                signal.trySend(Unit)
            }
            modeListener = listener
            runCatching { audioManager.addOnModeChangedListener(appContext.mainExecutor, listener) }
        }
        signal.trySend(Unit)

        monitorJob = scope.launch {
            while (isActive) {
                val hasConfigs = evaluateOnce()
                var settled = false
                if (hasConfigs) {
                    repeat(2) {
                        val woken = withTimeoutOrNull(SETTLE_DELAY_MS) { signal.receive() }
                        evaluateOnce()
                        if (woken != null) settled = true
                    }
                }
                if (!settled) {
                    val stillHasConfigs = evaluateOnce()
                    val speakerNow = _isSpeakerPlaying.value
                    val sustainedNow = _isSustainedSpeakerPlayback.value
                    val callNow = _callState.value != CallAudioState.NONE
                    if (speakerNow && !sustainedNow) {
                        // 等待满 15 秒判定为持续媒体外放
                        val elapsed = SystemClock.uptimeMillis() - speakerStartUptimeMs
                        val waitMs = (SUSTAINED_SPEAKER_PLAYBACK_MS - elapsed).coerceIn(250L, FALLBACK_POLL_MS)
                        withTimeoutOrNull(waitMs) { signal.receive() }
                    } else if (stillHasConfigs || callNow) {
                        // 仅当有未释放的播放器配置或处于通话态时才按 3s 兜底复查
                        withTimeoutOrNull(FALLBACK_POLL_MS) { signal.receive() }
                    } else {
                        // 空闲完全挂起：零 CPU / 零轮询
                        signal.receive()
                    }
                }
            }
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let { listener ->
                runCatching { audioManager.removeOnModeChangedListener(listener) }
            }
        }
        modeListener = null
        monitorJob?.cancel()
        monitorJob = null
        speakerStartUptimeMs = 0L
        _isSpeakerPlaying.value = false
        _isSustainedSpeakerPlayback.value = false
        _callState.value = CallAudioState.NONE
    }

    /**
     * 供采集线程按需刷新音频模式（兼容 API 29-30 无 OnModeChangedListener 机型）。
     */
    fun refreshCallStateNow(): CallAudioState {
        val state = runCatching { classifyAudioMode(audioManager.mode) }.getOrDefault(CallAudioState.NONE)
        if (_callState.value != state) {
            _callState.value = state
            signal.trySend(Unit)
        }
        return state
    }

    private fun evaluateOnce(): Boolean {
        val configs = runCatching { audioManager.activePlaybackConfigurations }.getOrDefault(emptyList())
        val musicActive = runCatching { audioManager.isMusicActive }.getOrDefault(false)
        val mediaVol = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
        val mode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)

        val currentCall = classifyAudioMode(mode)
        _callState.value = currentCall

        val speakerPlaying = currentCall == CallAudioState.NONE &&
            musicActive &&
            configs.isNotEmpty() &&
            mediaVol > 0 &&
            configs.any { isSpeakerMediaConfig(it, outputs) }

        val nowUptime = SystemClock.uptimeMillis()
        if (speakerPlaying) {
            if (speakerStartUptimeMs == 0L) {
                speakerStartUptimeMs = nowUptime
            }
            _isSustainedSpeakerPlayback.value = (nowUptime - speakerStartUptimeMs) >= SUSTAINED_SPEAKER_PLAYBACK_MS
        } else {
            speakerStartUptimeMs = 0L
            _isSustainedSpeakerPlayback.value = false
        }
        _isSpeakerPlaying.value = speakerPlaying
        return configs.isNotEmpty()
    }

    private fun isSpeakerMediaConfig(
        cfg: AudioPlaybackConfiguration,
        outputs: Array<AudioDeviceInfo>,
    ): Boolean {
        val usage = cfg.audioAttributes.usage
        if (usage != AudioAttributes.USAGE_MEDIA &&
            usage != AudioAttributes.USAGE_GAME &&
            usage != AudioAttributes.USAGE_UNKNOWN
        ) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            val routedType = cfg.audioDeviceInfo?.type
            // 某些 OEM（如魅族等）会返回 TYPE_UNKNOWN(0)，视为未知走全局输出兜底
            if (routedType != null && routedType != AudioDeviceInfo.TYPE_UNKNOWN) {
                return routedType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    routedType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
            }
        }

        val hasBuiltinSpeaker = outputs.any {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
        }
        val hasExternalOutput = outputs.any { d ->
            d.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                d.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE &&
                d.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
                d.type != AudioDeviceInfo.TYPE_TELEPHONY &&
                d.type != AudioDeviceInfo.TYPE_UNKNOWN
        }
        return hasBuiltinSpeaker && !hasExternalOutput
    }

    companion object {
        private const val SETTLE_DELAY_MS = 500L
        private const val FALLBACK_POLL_MS = 3_000L
        const val SUSTAINED_SPEAKER_PLAYBACK_MS = 15_000L

        fun classifyAudioMode(mode: Int): CallAudioState = when (mode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_RINGTONE,
            -> CallAudioState.CELLULAR_CALL
            AudioManager.MODE_IN_COMMUNICATION -> CallAudioState.VOIP_CALL
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING) {
                CallAudioState.CELLULAR_CALL
            } else {
                CallAudioState.NONE
            }
        }
    }
}
