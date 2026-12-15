package com.daytalk.app.audio

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackUiState(
    val active: Boolean = false,
    val isPlaying: Boolean = false,
    val titleLine: String = "",
    val subtitle: String = "",
    val filePath: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
) {
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * 基于 Media3 ExoPlayer 的原声精听播放器，支持精准 seekToMs、拖动进度、快进/快退 10 秒、倍速切换与关闭。
 */
class DayTalkPlayer(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var exoPlayer: ExoPlayer? = null
    private var progressJob: Job? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    fun playFile(
        filePath: String,
        titleLine: String,
        subtitle: String,
        seekToMs: Long = 0L,
    ) {
        val file = File(filePath)
        if (!file.exists()) return
        val safeSeek = seekToMs.coerceAtLeast(0L)
        val player = ensurePlayer()
        val sameFile = _state.value.active && _state.value.filePath == filePath
        if (sameFile && player.playbackState != Player.STATE_IDLE) {
            player.seekTo(safeSeek)
            player.playWhenReady = true
            player.play()
        } else {
            player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)), safeSeek)
            player.prepare()
            player.playbackParameters = PlaybackParameters(_state.value.speed)
            player.playWhenReady = true
        }

        _state.update {
            it.copy(
                active = true,
                isPlaying = true,
                titleLine = titleLine,
                subtitle = subtitle,
                filePath = filePath,
                positionMs = safeSeek,
            )
        }
        CaptureBridge.setSelfPlaybackActive(context, true)
        startProgressTicker()
    }

    fun seekTo(positionMs: Long) {
        val player = exoPlayer ?: return
        val dur = player.duration.coerceAtLeast(0L)
        val target = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        player.seekTo(target)
        _state.update { it.copy(positionMs = target) }
    }

    fun seekToFraction(fraction: Float) {
        val dur = _state.value.durationMs
        if (dur <= 0L) return
        seekTo((dur * fraction.coerceIn(0f, 1f)).toLong())
    }

    fun seekBy(deltaMs: Long) {
        val cur = exoPlayer?.currentPosition ?: _state.value.positionMs
        seekTo(cur + deltaMs)
    }

    fun togglePlayPause() {
        val player = exoPlayer ?: return
        if (player.isPlaying) {
            player.pause()
            _state.update { it.copy(isPlaying = false) }
            CaptureBridge.setSelfPlaybackActive(context, false)
        } else {
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekTo(0L)
            }
            player.play()
            _state.update { it.copy(isPlaying = true) }
            CaptureBridge.setSelfPlaybackActive(context, true)
            startProgressTicker()
        }
    }

    fun cycleSpeed(): Float {
        val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
        val cur = _state.value.speed
        val next = speeds[(speeds.indexOfFirst { kotlin.math.abs(it - cur) < 0.05f } + 1) % speeds.size]
        exoPlayer?.playbackParameters = PlaybackParameters(next)
        _state.update { it.copy(speed = next) }
        return next
    }

    fun stopAndDismiss() {
        progressJob?.cancel()
        exoPlayer?.stop()
        _state.value = PlaybackUiState()
        CaptureBridge.setSelfPlaybackActive(context, false)
    }

    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        return ExoPlayer.Builder(context.applicationContext).build().apply {
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _state.update { it.copy(isPlaying = isPlaying) }
                    CaptureBridge.setSelfPlaybackActive(context, isPlaying)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        _state.update { it.copy(isPlaying = false, positionMs = it.durationMs) }
                        CaptureBridge.setSelfPlaybackActive(context, false)
                    }
                }
            })
            exoPlayer = this
        }
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                val p = exoPlayer
                if (p != null) {
                    _state.update {
                        it.copy(
                            positionMs = p.currentPosition.coerceAtLeast(0L),
                            durationMs = p.duration.coerceAtLeast(0L),
                        )
                    }
                }
                delay(200L)
            }
        }
    }
}
