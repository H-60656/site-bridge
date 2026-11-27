package com.asmr.player.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.asmr.player.AsmrApp
import com.asmr.player.BuildConfig
import com.asmr.player.MainActivity
import com.asmr.player.ui.screens.player.Cue
import com.asmr.player.ui.screens.player.ScriptParser
import com.asmr.player.ui.screens.player.SubtitleTimeline
import com.asmr.player.util.AppLog
import com.asmr.player.data.prefs.AudioPreset
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.data.translate.SubtitleTranslationCache
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.data.prefs.AudioTuning
import com.asmr.player.data.remote.Upstream
import com.asmr.player.domain.AudioTrack
import com.asmr.player.domain.forTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PlaybackService : MediaSessionService() {

    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private var restoring = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var historyJob: Job? = null
    private var backgroundTranslationJob: Job? = null
    private val audioEffects = PlaybackAudioEffects()
    private fun hideLyrics() {
        lyricsOverlay.hide()
    }

    private val lyricsOverlay by lazy {
        LyricsOverlay(
            context = this,
            onMove = { x, y ->
                lyricsScope.launch {
                    val density = resources.displayMetrics.density
                    AsmrApp.instance.settings.setSubtitleX((x / density).roundToInt())
                    AsmrApp.instance.settings.setSubtitleOffset((y / density).roundToInt())
                }
            },
            onPrevious = { lyricsScope.launch { PlayerConnection.previous() } },
            onToggle = { lyricsScope.launch { PlayerConnection.togglePlay() } },
            onNext = { lyricsScope.launch { PlayerConnection.next() } },
            onClose = {
                lyricsScope.launch { AsmrApp.instance.settings.setSystemLyrics(false) }
            },
        )
    }
    private val lyricsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val playerListener = object : Player.Listener {
        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            audioEffects.attach(audioSessionId)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) applyAutoFavorite(1)
            if (!isPlaying) {
                persistHistory()
                saveSession()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                persistHistory()
                saveSession()
                applyAutoFavorite(2)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
            ) {
                persistHistory()
                saveSession()
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) saveSession()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        startLyrics()
        val attributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    DefaultDataSource.Factory(
                        this,
                        OkHttpDataSource.Factory(Upstream.media)
                            // 版本号取自 build.gradle.kts，避免再出现 UA 永久停在 1.0 的情况。
                            .setUserAgent("AsmrPlayer/${BuildConfig.VERSION_NAME} (Android)"),
                    ),
                ),
            )
            .setAudioAttributes(attributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        player.addListener(playerListener)
        audioEffects.attach(player.audioSessionId)
        scope.launch {
            AsmrApp.instance.settings.settings.collect { value ->
                audioEffects.apply(AudioTuning(value.audioGainDb, AudioPreset.fromId(value.audioPreset)))
            }
        }
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openAppIntent())
            .build()
        SleepTimer.bind(player)
        startHistoryTicker()
        restoreSession()
        startBackgroundTranslation()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistHistory()
        val current = session?.player
        if (current == null || !current.playWhenReady || current.mediaItemCount == 0) {
            stopSelf()
        }
    }

    private fun startBackgroundTranslation() {
        if (backgroundTranslationJob?.isActive == true) return
        backgroundTranslationJob = scope.launch {
            while (isActive) {
                val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
                QueueSubtitlePrefetcher.prefetch(items, firstIndex = player.currentMediaItemIndex)
                delay(60_000L)
            }
        }
    }

    private fun startLyrics() {
        lyricsScope.launch {
            var enabled = false
            var timingOffsetMs = 0
            var autoTranslate = false
            var translateConfig: TranslationConfig? = null
            launch {
                AsmrApp.instance.settings.settings.collect { value ->
                    // 用户重新打开开关时才解除"手动关闭"，而不是任何设置变动都解除。
                    if (value.systemLyrics && !enabled) lyricsOverlay.resetDismiss()
                    enabled = value.systemLyrics
                    timingOffsetMs = value.subtitleTimingOffset
                    autoTranslate = value.autoTranslateJapanese
                    translateConfig = value.translationConfig()
                    lyricsOverlay.applyStyle(
                        value.subtitleSize,
                        value.subtitleAlpha,
                        value.subtitleX,
                        value.subtitleOffset,
                        value.overlayLocked,
                        value.overlayClickThrough,
                        value.subtitleColor,
                    )
                    if (!enabled) lyricsOverlay.hide()
                }
            }
            var cachedUrl = ""
            var cachedText = ""
            var cachedRawText = ""
            var cachedAutoTranslate = false
            var cachedTranslateConfig: TranslationConfig? = null
            var cues = emptyList<Cue>()
            combine(PlayerConnection.state, SubtitlePlaybackCache.state) { state, cache -> state to cache }
                .collect { (state, cache) ->
                    if (!enabled || !android.provider.Settings.canDrawOverlays(this@PlaybackService) || state.scripts.isEmpty()) {
                        lyricsOverlay.hide()
                        return@collect
                    }
                    val candidates = state.scripts.forTrack(state.album, state.sourceTrackTitle)
                    val urls = candidates.mapTo(HashSet()) { it.url }
                    val cached = cache?.takeIf {
                        it.mediaId != null && it.mediaId == state.mediaId && it.url in urls
                    }
                    val url = cached?.url ?: candidates.minByOrNull { it.language.rank }?.url
                        ?: run {
                            lyricsOverlay.hide()
                            return@collect
                        }
                    val rawText = cached?.text ?: AsmrApp.instance.asmr.scriptText(url).getOrNull().orEmpty()
                    val needsResolve = url != cachedUrl || rawText != cachedRawText ||
                        autoTranslate != cachedAutoTranslate || translateConfig != cachedTranslateConfig
                    val text = if (!needsResolve) {
                        cachedText
                    } else if (cached?.translated == true) {
                        rawText
                    } else {
                        translatedOverlayText(rawText, autoTranslate, translateConfig) ?: rawText
                    }
                    cachedRawText = rawText
                    cachedAutoTranslate = autoTranslate
                    cachedTranslateConfig = translateConfig
                    if (url != cachedUrl || text != cachedText) {
                        cachedUrl = url
                        cachedText = text
                        cues = ScriptParser.parse(text)
                    }
                    val cue = SubtitleTimeline.activeCue(cues, state.positionMs, timingOffsetMs)
                    val lyric = cue?.text
                    if (lyric.isNullOrBlank()) lyricsOverlay.hide() else lyricsOverlay.show(lyric)
                }
        }
    }

    private fun translatedOverlayText(
        raw: String,
        enabled: Boolean,
        config: TranslationConfig?,
    ): String? {
        if (!enabled || config == null || !config.ready || raw.isBlank()) return null
        val source = SubtitleTranslationCache.sourceLang(ScriptParser.detect(raw)) ?: return null
        return SubtitleTranslationCache.get(SubtitleTranslationCache.key(raw, source, config))
    }

    override fun onDestroy() {
        historyJob?.cancel()
        persistHistory()
        AsmrApp.instance.listeningStats.persist()
        SleepTimer.unbind(player)
        scope.cancel()
        lyricsScope.cancel()
        hideLyrics()
        player.removeListener(playerListener)
        audioEffects.release()
        session?.release()
        player.release()
        session = null
        super.onDestroy()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun startHistoryTicker() {
        historyJob = scope.launch {
            while (isActive) {
                delay(4_000L)
                if (player.isPlaying) {
                    AsmrApp.instance.listeningStats.add(4_000L)
                    persistHistory()
                    saveSession()
                }
            }
        }
    }

    private fun applyAutoFavorite(status: Int) {
        val workId = player.currentMediaItem?.mediaMetadata?.extras
            ?.getLong(PlaybackExtras.KEY_WORK_ID) ?: return
        if (workId <= 0L) return
        scope.launch {
            val enabled = AsmrApp.instance.settings.settings.first().autoFavoriteStatus
            if (enabled) AsmrApp.instance.library.updateFavoriteStatus(workId, status)
        }
    }

    private fun saveSession() {
        if (restoring) return
        if (player.mediaItemCount <= 0) return
        val items = (0 until player.mediaItemCount).mapNotNull { position ->
            val item = runCatching { player.getMediaItemAt(position) }.getOrNull()
                ?: return@mapNotNull null
            val extras = item.mediaMetadata.extras ?: return@mapNotNull null
            val workId = extras.getLong(PlaybackExtras.KEY_WORK_ID)
            if (workId <= 0L) return@mapNotNull null
            SavedQueueItem(
                workId = workId,
                hash = extras.getString(PlaybackExtras.KEY_TRACK_HASH) ?: item.mediaId,
                title = item.mediaMetadata.title?.toString().orEmpty(),
                artist = item.mediaMetadata.artist?.toString().orEmpty(),
                coverPath = extras.getString(PlaybackExtras.KEY_COVER_PATH).orEmpty(),
                nsfw = extras.getBoolean(PlaybackExtras.KEY_NSFW),
                folders = item.mediaMetadata.albumTitle?.toString().orEmpty(),
            )
        }
        if (items.isEmpty()) return
        PlayerSession.save(
            this,
            SavedSession(
                items = items,
                index = player.currentMediaItemIndex,
                positionMs = player.currentPosition,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun restoreSession() {
        scope.launch {
            delay(1_200L)
            if (player.mediaItemCount > 0) return@launch
            val saved = PlayerSession.load(this@PlaybackService)
            if (saved == null) {
                AppLog.i("PLAY", "无可恢复会话")
                return@launch
            }
            val asmr = AsmrApp.instance.asmr
            val tracksByWork = mutableMapOf<Long, List<AudioTrack>?>()
            val resolved = saved.items.mapNotNull { entry ->
                val tracks = tracksByWork.getOrPut(entry.workId) {
                    asmr.tracks(entry.workId).getOrNull()
                }
                val track = tracks?.firstOrNull { it.hash == entry.hash }
                if (track == null) null else entry to track
            }
            if (resolved.isEmpty()) return@launch
            val queue = PlaybackQueue(asmr, AsmrApp.instance.library)
            val built = resolved.groupBy { it.second.workId }.flatMap { (_, group) ->
                val items = queue.build(
                    group.map { it.second },
                    group.first().first.coverPath,
                    group.first().first.nsfw,
                )
                group.mapIndexedNotNull { position, pair ->
                    items.getOrNull(position)?.let {
                        "${pair.second.workId}:${pair.second.hash}" to it
                    }
                }
            }.toMap()
            val items = saved.items.mapNotNull { built["${it.workId}:${it.hash}"] }
            if (items.isEmpty()) return@launch
            val target = saved.items.getOrNull(saved.index)
                ?.let { built["${it.workId}:${it.hash}"] }
            val index = target?.let { items.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            restoring = true
            player.setMediaItems(items, index, if (target != null) saved.positionMs.coerceAtLeast(0L) else 0L)
            player.playWhenReady = false
            player.prepare()
            QueueSubtitlePrefetcher.prefetch(items, index)
            scope.launch {
                delay(2_000L)
                restoring = false
            }
            AppLog.i(
                "PLAY",
                "恢复会话 队列=${items.size} index=$index pos=${saved.positionMs}ms",
            )
        }
    }

    private fun persistHistory() {
        val item = player.currentMediaItem ?: return
        val extras = item.mediaMetadata.extras ?: return
        val position = player.currentPosition
        val duration = player.duration
        if (position < 1_000L) return
        val track = AudioTrack(
            hash = extras.getString(PlaybackExtras.KEY_TRACK_HASH) ?: item.mediaId,
            workId = extras.getLong(PlaybackExtras.KEY_WORK_ID),
            workTitle = extras.getString(PlaybackExtras.KEY_SOURCE_WORK_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.artist?.toString().orEmpty(),
            title = extras.getString(PlaybackExtras.KEY_SOURCE_TRACK_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.title?.toString().orEmpty(),
            streamUrl = "",
            downloadUrl = "",
            durationSec = if (duration > 0) duration / 1000.0 else 0.0,
            size = 0L,
            nsfw = extras.getBoolean(PlaybackExtras.KEY_NSFW),
            // folders 由 MediaItemFactory 写进 albumTitle，重建轨道时要取回来，
            // 否则历史记录里版本目录为空，续播时按版本分组的过滤会失效。
            folders = item.mediaMetadata.albumTitle?.toString()
                ?.split(" / ")
                ?.filter { it.isNotBlank() }
                .orEmpty(),
        )
        val coverPath = extras.getString(PlaybackExtras.KEY_COVER_PATH).orEmpty()
        val library = AsmrApp.instance.library
        AsmrApp.instance.appScope.launch {
            library.recordHistory(
                track = track,
                coverPath = coverPath,
                positionMs = position,
                durationMs = if (duration > 0) duration else 0L,
            )
        }
    }
}
