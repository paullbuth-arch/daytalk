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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 事件驱动本机外放监听器（零空闲轮询）：
 * - 通过 AudioPlaybackCallback + AudioDeviceCallback 驱动，无外放会话时完全阻塞零唤醒；
 * - 严格校验：isMusicActive && configs 非空 && 媒体音量 > 0 && 路由指向内置扬声器（插耳机时不误判）；
 * - 兼容部分 OEM 返回 AudioDeviceInfo.TYPE_UNKNOWN (0) 的路由兜底；
 * - 收到回调后执行 2×500ms settle 检测消除 isMusicActive 延迟，仅当残影会话挂起时按 3s 兜底复查。
 */
class PlaybackMonitor(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val signal = Channel<Unit>(Channel.CONFLATED)

    private val _isSpeakerPlaying = MutableStateFlow(false)
    val isSpeakerPlaying: StateFlow<Boolean> = _isSpeakerPlaying.asStateFlow()

    private var monitorJob: Job? = null
    private var registered = false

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
        signal.trySend(Unit)

        monitorJob = scope.launch {
            while (isActive) {
                val hasConfigs = evaluateOnce()
                // 若回调触发后有变化，做 2×500ms settle 检测，消除 isMusicActive 滞后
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
                    if (stillHasConfigs) {
                        // 仅当有未释放的播放器配置时才 3s 兜底复查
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
        monitorJob?.cancel()
        monitorJob = null
        _isSpeakerPlaying.value = false
    }

    private fun evaluateOnce(): Boolean {
        val configs = runCatching { audioManager.activePlaybackConfigurations }.getOrDefault(emptyList())
        val musicActive = runCatching { audioManager.isMusicActive }.getOrDefault(false)
        val mediaVol = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())

        val speakerPlaying = musicActive &&
            configs.isNotEmpty() &&
            mediaVol > 0 &&
            configs.any { isSpeakerMediaConfig(it, outputs) }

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
    }
}
