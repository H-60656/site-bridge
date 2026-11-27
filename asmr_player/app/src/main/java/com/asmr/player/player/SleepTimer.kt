package com.asmr.player.player

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SleepState(
    val active: Boolean = false,
    val remainingMs: Long = 0,
    val untilTrackEnd: Boolean = false,
    val fadeOut: Boolean = true,
)

object SleepTimer {

    private const val FADE_STEPS = 20
    private const val FADE_STEP_MS = 300L

    private var player: ExoPlayer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var trackEndListener: Player.Listener? = null
    private val _state = MutableStateFlow(SleepState())
    val state: StateFlow<SleepState> = _state

    fun bind(exoPlayer: ExoPlayer) {
        player = exoPlayer
    }

    fun unbind(exoPlayer: ExoPlayer) {
        if (player === exoPlayer) {
            reset()
            player = null
        }
    }

    fun startCountdown(minutes: Int, fade: Boolean) {
        val exoPlayer = player ?: return
        reset()
        // 用绝对截止时间而不是累减，避免 delay 抖动与主线程卡顿累积成秒级漂移。
        val deadline = SystemClock.elapsedRealtime() + minutes * 60_000L
        _state.value = SleepState(active = true, remainingMs = minutes * 60_000L, fadeOut = fade)
        job = scope.launch {
            while (isActive) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                _state.value = _state.value.copy(remainingMs = remaining)
                delay(500L.coerceAtMost(remaining))
            }
            if (isActive) {
                stopPlayback(exoPlayer, fade)
            }
        }
    }

    fun startUntilTrackEnd(fade: Boolean) {
        val exoPlayer = player ?: return
        reset()
        _state.value = SleepState(active = true, untilTrackEnd = true, fadeOut = fade)
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && job == null) {
                    job = scope.launch { stopPlayback(exoPlayer, fade) }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && job == null) {
                    job = scope.launch { stopPlayback(exoPlayer, fade) }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION && job == null) {
                    job = scope.launch { stopPlayback(exoPlayer, fade) }
                }
            }
        }
        trackEndListener = listener
        exoPlayer.addListener(listener)
    }

    fun cancel() = reset()

    private fun reset() {
        job?.cancel()
        job = null
        trackEndListener?.let { player?.removeListener(it) }
        trackEndListener = null
        _state.value = SleepState()
        player?.let { if (it.volume < 1f) it.volume = 1f }
    }

    private suspend fun stopPlayback(exoPlayer: ExoPlayer, fade: Boolean) {
        if (fade) {
            val start = exoPlayer.volume
            for (step in 1..FADE_STEPS) {
                exoPlayer.volume = (start * (1f - step.toFloat() / FADE_STEPS)).coerceIn(0f, 1f)
                delay(FADE_STEP_MS)
            }
        }
        exoPlayer.pause()
        delay(200L)
        exoPlayer.volume = 1f
        job = null
        trackEndListener?.let { exoPlayer.removeListener(it) }
        trackEndListener = null
        _state.value = SleepState()
    }
}
