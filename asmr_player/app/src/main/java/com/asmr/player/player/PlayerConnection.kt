package com.asmr.player.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.asmr.player.domain.ScriptRef
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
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

data class QueueEntry(
    val mediaId: String,
    val title: String,
    val artist: String,
    val isCurrent: Boolean,
)

data class PlayerUiState(
    val connected: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val mediaId: String? = null,
    val title: String = "",
    val album: String = "",
    val scripts: List<ScriptRef> = emptyList(),
    val artist: String = "",
    val sourceWorkTitle: String = "",
    val sourceTrackTitle: String = "",
    val artworkUri: String? = null,
    val coverPath: String? = null,
    val workId: Long = 0L,
    val nsfw: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1f,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val queue: List<QueueEntry> = emptyList(),
    val currentIndex: Int = 0,
    val abStartMs: Long = -1L,
    val abEndMs: Long = -1L,
    val error: String? = null,
) {
    val abLoopActive: Boolean
        get() = AbLoopRange(abStartMs, abEndMs).valid
}

object PlayerConnection {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var controller: MediaController? = null
    private var connecting: ListenableFuture<MediaController>? = null
    private var ticker: Job? = null
    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private var lastError: String? = null
    private var cachedQueue: List<QueueEntry> = emptyList()
    private var cachedIndex: Int = -1
    private var appContext: Context? = null
    private var reconnectAttempts = 0
    private var playRetries = 0
    private var reconnectJob: Job? = null
    private var retryJob: Job? = null
    private var abStartMs = -1L
    private var abEndMs = -1L

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            clearAbLoop()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) playRetries = 0
        }

        override fun onEvents(player: Player, events: Player.Events) {
            // 时间线变化才需要重建队列；否则复用缓存（每次 getMediaItemAt 都是一次跨进程调用）。
            pushState(
                player,
                rebuildQueue = events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                    cachedQueue.size != player.mediaItemCount,
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            com.asmr.player.util.AppLog.e(
                "PLAY",
                "播放失败 ${error.errorCodeName} media=${_state.value.mediaId} uri=${controller?.currentMediaItem?.localConfiguration?.uri}",
                error,
            )
            lastError = error.errorCodeName
            _state.update { it.copy(error = error.errorCodeName) }
            val retryable = error.errorCodeName.contains("IO") ||
                error.errorCodeName.contains("RUNTIME_CHECK") ||
                error.errorCodeName.contains("UNSPECIFIED")
            if (retryable && playRetries < 2) {
                com.asmr.player.util.AppLog.w(
                    "PLAY",
                    "第 ${playRetries + 1} 次重试 ${error.errorCodeName}",
                )
                val attempt = playRetries
                playRetries++
                val resumeAt = controller?.currentPosition ?: 0L
                val captured = controller
                // 新错误到来时先取消上一次还没触发的延迟重试。
                retryJob?.cancel()
                retryJob = scope.launch {
                    delay(1_500L * (attempt + 1))
                    // 只有出错时那个控制器仍是「当前且已连接」的控制器才重试；
                    // 重连换了控制器后，旧的延迟任务必须作废，避免作用到错配/陈旧的控制器。
                    val target = captured ?: return@launch
                    if (controller !== target || !target.isConnected) return@launch
                    target.seekTo(resumeAt)
                    target.prepare()
                    target.play()
                }
            }
        }
    }

    fun warmUp(context: Context) {
        if (controller?.isConnected == true) return
        // 已断开但还没释放的旧控制器：buildAsync 成功后回调会直接覆盖 controller 字段，
        // 不先释放就会泄漏。release() 非幂等，必须先把字段置空再释放，
        // 这样 ticker 的 detach 分支或重入的 warmUp 都不会再释放同一个实例。
        // 同时取消针对旧控制器的挂起重试（重连/新错误到来时旧重试必须作废）。
        val stale = controller
        if (stale != null && !stale.isConnected) {
            controller = null
            retryJob?.cancel()
            retryJob = null
            runCatching {
                stale.removeListener(listener)
                stale.release()
            }
        }
        if (connecting != null) return
        val appContext = context.applicationContext
        this.appContext = appContext
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        connecting = future
        future.addListener({
            connecting = null
            runCatching { future.get() }.onSuccess { mediaController ->
                controller = mediaController
                reconnectAttempts = 0
                mediaController.addListener(listener)
                pushState(mediaController)
                startTicker()
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    /**
     * 系统回收播放服务（低内存、电池优化）后 MediaController 会静默断开。
     * 之前这里只清空 UI 状态就结束，用户必须手动来回切换页面才能恢复；
     * 现在如果断开时还有内容在播，就自动重连几次。
     */
    private fun scheduleReconnect(context: Context) {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            while (reconnectAttempts < MAX_RECONNECT) {
                reconnectAttempts++
                delay(RECONNECT_DELAY_MS)
                if (controller?.isConnected == true) break
                warmUp(context)
                delay(RECONNECT_DELAY_MS)
                if (controller?.isConnected == true) break
            }
        }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                delay(if (_state.value.abLoopActive) 200L else 400L)
                val current = controller
                if (current == null || !current.isConnected) {
                    val wasPlaying = _state.value.mediaId != null
                    runCatching {
                        current?.removeListener(listener)
                        current?.release()
                    }
                    controller = null
                    lastError = null
                    cachedQueue = emptyList()
                    cachedIndex = -1
                    abStartMs = -1L
                    abEndMs = -1L
                    _state.value = PlayerUiState()
                    if (wasPlaying) {
                        appContext?.let { scheduleReconnect(it) }
                    }
                    break
                }
                val range = AbLoopRange(abStartMs, abEndMs)
                var position = current.currentPosition.coerceAtLeast(0L)
                if (current.isPlaying && range.shouldLoop(position)) {
                    current.seekTo(range.startMs)
                    position = range.startMs
                }
                val duration = current.duration
                _state.update {
                    it.copy(
                        positionMs = position,
                        durationMs = if (duration > 0) duration else it.durationMs,
                        isPlaying = current.isPlaying,
                        isBuffering = current.playbackState == Player.STATE_BUFFERING,
                        currentIndex = current.currentMediaItemIndex,
                    )
                }
            }
        }
    }

    private fun pushState(player: Player, rebuildQueue: Boolean = true) {
        val duration = player.duration
        val index = player.currentMediaItemIndex
        val queue = when {
            rebuildQueue -> buildQueue(player).also {
                cachedQueue = it
                cachedIndex = index
            }
            index == cachedIndex -> cachedQueue
            // 只切换了当前曲目：复用条目，仅更新 isCurrent，避免重建整张列表。
            else -> cachedQueue.mapIndexed { position, entry ->
                entry.copy(isCurrent = position == index)
            }.also {
                cachedQueue = it
                cachedIndex = index
            }
        }
        _state.value = PlayerUiState(
            connected = true,
            isPlaying = player.isPlaying,
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            mediaId = player.currentMediaItem?.mediaId,
            title = player.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty(),
            artist = player.currentMediaItem?.mediaMetadata?.artist?.toString().orEmpty(),
            sourceWorkTitle = player.currentMediaItem?.mediaMetadata?.extras
                ?.getString(PlaybackExtras.KEY_SOURCE_WORK_TITLE).orEmpty(),
            sourceTrackTitle = player.currentMediaItem?.mediaMetadata?.extras
                ?.getString(PlaybackExtras.KEY_SOURCE_TRACK_TITLE).orEmpty(),
            album = player.currentMediaItem?.mediaMetadata?.albumTitle?.toString().orEmpty(),
            artworkUri = player.currentMediaItem?.mediaMetadata?.artworkUri?.toString(),
            coverPath = player.currentMediaItem?.mediaMetadata?.extras
                ?.getString(PlaybackExtras.KEY_COVER_PATH),
            workId = player.currentMediaItem?.mediaMetadata?.extras
                ?.getLong(PlaybackExtras.KEY_WORK_ID) ?: 0L,
            nsfw = player.currentMediaItem?.mediaMetadata?.extras
                ?.getBoolean(PlaybackExtras.KEY_NSFW) ?: false,
            scripts = ScriptRef.decode(
                player.currentMediaItem?.mediaMetadata?.extras
                    ?.getString(PlaybackExtras.KEY_SCRIPTS).orEmpty(),
            ),
            positionMs = player.currentPosition.coerceAtLeast(0L),
            // TIME_UNSET（C.TIME_UNSET）等非正时长表示「暂时未知」，
            // 与 ticker 一样保留上一次已知的时长，避免进度条塌缩 / coerceAtLeast(1L) 显示满格。
            durationMs = if (duration > 0) duration else _state.value.durationMs,
            speed = player.playbackParameters.speed,
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
            queue = queue,
            currentIndex = index,
            abStartMs = abStartMs,
            abEndMs = abEndMs,
            // 播放错误要一直保留到用户处理，否则下一次事件（含 ticker）就会把提示抹掉。
            error = lastError,
        )
    }

    private fun buildQueue(player: Player): List<QueueEntry> {
        val count = player.mediaItemCount
        if (count <= 0) return emptyList()
        val index = player.currentMediaItemIndex
        return (0 until count).mapNotNull { position ->
            val item = runCatching { player.getMediaItemAt(position) }.getOrNull() ?: return@mapNotNull null
            QueueEntry(
                mediaId = item.mediaId,
                title = item.mediaMetadata.title?.toString().orEmpty(),
                artist = item.mediaMetadata.artist?.toString().orEmpty(),
                isCurrent = position == index,
            )
        }
    }

    suspend fun awaitController(): MediaController? {
        controller?.takeIf { it.isConnected }?.let { return it }
        var attempts = 0
        while (attempts < 20) {
            val current = controller
            if (current?.isConnected == true) return current
            delay(120L)
            attempts++
        }
        return controller?.takeIf { it.isConnected }
    }

    suspend fun playQueue(items: List<MediaItem>, startIndex: Int, startPositionMs: Long = 0L) {
        val mediaController = awaitController() ?: return
        val index = startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        mediaController.setMediaItems(items, index, startPositionMs.coerceAtLeast(0L))
        mediaController.prepare()
        mediaController.play()
        QueueSubtitlePrefetcher.prefetch(items, index)
    }

    suspend fun togglePlay() {
        val mediaController = awaitController() ?: return
        if (mediaController.isPlaying) {
            mediaController.pause()
        } else {
            if (mediaController.playbackState == Player.STATE_IDLE) mediaController.prepare()
            mediaController.play()
        }
    }

    suspend fun pause() {
        awaitController()?.pause()
    }


    suspend fun next() {
        awaitController()?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() }
    }

    suspend fun previous() {
        awaitController()?.let { controller ->
            if (controller.currentPosition > 5_000L) {
                controller.seekTo(0L)
            } else if (controller.hasPreviousMediaItem()) {
                controller.seekToPreviousMediaItem()
            } else {
                controller.seekTo(0L)
            }
        }
    }

    suspend fun seekTo(positionMs: Long) {
        awaitController()?.seekTo(positionMs.coerceAtLeast(0L))
    }

    suspend fun seekToIndex(index: Int) {
        awaitController()?.let { it.seekToDefaultPosition(index) }
    }

    suspend fun addToQueue(items: List<MediaItem>, playNext: Boolean): Int {
        if (items.isEmpty()) return -1
        val mediaController = awaitController() ?: return -1
        if (mediaController.mediaItemCount <= 0) {
            mediaController.setMediaItems(items, 0, 0L)
            mediaController.playWhenReady = false
            mediaController.prepare()
            QueueSubtitlePrefetcher.prefetch(items, 0)
            return 0
        }
        val insert = if (playNext) {
            (mediaController.currentMediaItemIndex + 1).coerceIn(0, mediaController.mediaItemCount)
        } else {
            mediaController.mediaItemCount
        }
        mediaController.addMediaItems(insert, items)
        if (mediaController.playbackState == Player.STATE_IDLE) mediaController.prepare()
        QueueSubtitlePrefetcher.prefetch(items)
        return insert
    }

    suspend fun removeQueueItem(index: Int) {
        val mediaController = awaitController() ?: return
        if (index !in 0 until mediaController.mediaItemCount) return
        mediaController.removeMediaItem(index)
    }

    suspend fun moveQueueItem(from: Int, to: Int) {
        val mediaController = awaitController() ?: return
        if (from !in 0 until mediaController.mediaItemCount) return
        if (to !in 0 until mediaController.mediaItemCount) return
        mediaController.moveMediaItem(from, to)
    }

    suspend fun clearQueueExceptCurrent() {
        val mediaController = awaitController() ?: return
        while (mediaController.mediaItemCount > 1) {
            val current = mediaController.currentMediaItemIndex
            if (current < 0) return
            val target = if (current == 0) 1 else 0
            mediaController.removeMediaItem(target)
        }
    }

    suspend fun setSpeed(speed: Float) {
        awaitController()?.setPlaybackSpeed(speed)
    }

    suspend fun setRepeatMode(mode: Int) {
        awaitController()?.repeatMode = mode
    }

    suspend fun setAbStart(positionMs: Long) {
        val duration = controller?.duration ?: 0L
        val maxStart = if (duration > 0) (duration - AbLoopRange.MIN_SPAN_MS).coerceAtLeast(0L) else Long.MAX_VALUE
        abStartMs = positionMs.coerceIn(0L, maxStart)
        if (abEndMs < abStartMs + AbLoopRange.MIN_SPAN_MS) {
            abEndMs = -1L
        }
        publishAbLoop()
    }

    suspend fun setAbEnd(positionMs: Long) {
        if (abStartMs < 0L) return
        val duration = controller?.duration ?: 0L
        val minEnd = abStartMs + AbLoopRange.MIN_SPAN_MS
        var end = positionMs.coerceAtLeast(minEnd)
        if (duration > 0) {
            end = end.coerceAtMost(duration)
        }
        if (end - abStartMs < AbLoopRange.MIN_SPAN_MS) return
        abEndMs = end
        publishAbLoop()
    }

    fun clearAbLoop() {
        if (abStartMs < 0L && abEndMs < 0L) return
        abStartMs = -1L
        abEndMs = -1L
        publishAbLoop()
    }

    private fun publishAbLoop() {
        _state.update { it.copy(abStartMs = abStartMs, abEndMs = abEndMs) }
    }

    suspend fun setShuffle(enabled: Boolean) {
        awaitController()?.shuffleModeEnabled = enabled
    }

    suspend fun clearError() {
        // lastError 是错误提示的真源，只清 state 的话下一次 pushState 又会把错误带回来。
        lastError = null
        _state.update { it.copy(error = null) }
    }

    private const val MAX_RECONNECT = 3
    private const val RECONNECT_DELAY_MS = 1_200L
}
