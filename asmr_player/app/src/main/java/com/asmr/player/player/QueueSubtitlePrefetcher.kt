package com.asmr.player.player

import androidx.media3.common.MediaItem
import com.asmr.player.AsmrApp
import com.asmr.player.data.prefs.translationConfig
import com.asmr.player.data.translate.SubtitleTranslationCache
import com.asmr.player.data.translate.TranslationConfig
import com.asmr.player.domain.AudioTrack
import com.asmr.player.data.local.DownloadEntity
import com.asmr.player.data.local.DownloadState
import com.asmr.player.data.local.storedLocation
import com.asmr.player.domain.ScriptRef
import com.asmr.player.domain.forTrack
import com.asmr.player.ui.screens.player.JapaneseScript
import com.asmr.player.ui.screens.player.ScriptParser
import com.asmr.player.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

object QueueSubtitlePrefetcher {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = PrefetchQueue()
    private val drainLock = Any()
    private var drainJob: Job? = null

    fun prefetch(items: List<MediaItem>, skipIndex: Int = -1, firstIndex: Int = -1) {
        if (items.isEmpty()) return
        val app = runCatching { AsmrApp.instance }.getOrNull() ?: return
        scope.launch {
            val settings = app.settings.settings.first()
            if (!settings.autoTranslateJapanese) return@launch
            val config = settings.translationConfig()
            if (!config.ready) return@launch
            val order = items.indices
                .filter { it != skipIndex }
                .sortedBy { if (it == firstIndex) 0 else it + 1 }
            order.forEach { index ->
                val item = items[index]
                val extras = item.mediaMetadata.extras ?: return@forEach
                val scripts = ScriptRef.decode(extras.getString(PlaybackExtras.KEY_SCRIPTS).orEmpty())
                val title = extras.getString(PlaybackExtras.KEY_SOURCE_TRACK_TITLE).orEmpty()
                val album = item.mediaMetadata.albumTitle?.toString().orEmpty()
                val ref = selectScript(scripts, album, title) ?: return@forEach
                enqueue(ref.url, priority = index == firstIndex)
            }
        }
    }

    fun prefetchDownloads(entities: List<DownloadEntity>) {
        if (entities.isEmpty()) return
        prefetchTracks(entities.donePrefetchTracks(), priority = false)
    }

    fun reset() {
        queue.clear()
    }

    fun prefetchTracks(tracks: List<AudioTrack>, priority: Boolean = false) {
        if (tracks.isEmpty()) return
        val app = runCatching { AsmrApp.instance }.getOrNull() ?: return
        scope.launch {
            val settings = app.settings.settings.first()
            if (!settings.autoTranslateJapanese) return@launch
            val config = settings.translationConfig()
            if (!config.ready) return@launch
            tracks.forEach { track ->
                val ref = selectScript(
                    track.scripts,
                    track.folders.joinToString(" / "),
                    track.title,
                ) ?: return@forEach
                enqueue(ref.url, priority)
            }
        }
    }

    private fun enqueue(url: String, priority: Boolean) {
        if (!queue.offer(url, priority)) return
        synchronized(drainLock) {
            if (drainJob?.isActive == true) return
            drainJob = scope.launch { drain() }
        }
    }

    private suspend fun drain() {
        while (true) {
            val url = queue.poll() ?: break
            val app = runCatching { AsmrApp.instance }.getOrNull()
            if (app == null) {
                queue.finish(url, false)
                continue
            }
            val completed = runCatching {
                val settings = app.settings.settings.first()
                if (!settings.autoTranslateJapanese) return@runCatching false
                val config = settings.translationConfig()
                config.ready && pretranslate(app, url, config)
            }.getOrDefault(false)
            queue.finish(url, completed)
        }
        synchronized(drainLock) {
            drainJob = null
            if (queue.hasPending()) drainJob = scope.launch { drain() }
        }
    }

    private suspend fun pretranslate(
        app: AsmrApp,
        url: String,
        config: TranslationConfig,
    ): Boolean {
        val raw = app.asmr.scriptText(url).getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        val sourceLang = SubtitleTranslationCache.sourceLang(ScriptParser.detect(raw)) ?: return false
        val key = SubtitleTranslationCache.key(raw, sourceLang, config)
        if (SubtitleTranslationCache.get(key) != null) return true
        val cues = ScriptParser.parse(raw)
        if (cues.isEmpty()) return false
        val originals = cues.associateBy { it.startMs }
        val translated = JapaneseScript.translate(cues, config, sourceLang)
        val complete = translated.all { cue ->
            val source = originals[cue.startMs]?.text.orEmpty()
            !source.any { it.isLetterOrDigit() } || cue.text != source
        }
        if (!complete) {
            AppLog.w("TRANSLATE", "队列字幕预翻译未完成 ${url.substringBefore('?')}")
            return false
        }
        SubtitleTranslationCache.put(key, ScriptParser.toSrt(translated))
        AppLog.i("TRANSLATE", "队列字幕预翻译完成 ${url.substringBefore('?')}")
        return true
    }
}

internal class PrefetchQueue(private val maxPending: Int = 64) {

    private val lock = Any()
    private val priority = ArrayDeque<String>()
    private val normal = ArrayDeque<String>()
    private val active = mutableSetOf<String>()

    fun offer(url: String, priorityFirst: Boolean = false): Boolean = synchronized(lock) {
        if (!active.add(url)) return false
        if (this.priority.size + normal.size >= maxPending) {
            if (!priorityFirst) {
                active.remove(url)
                return false
            }
            val dropped = normal.removeFirstOrNull()
            if (dropped == null) {
                active.remove(url)
                return false
            }
            active.remove(dropped)
        }
        if (priorityFirst) this.priority.addLast(url) else normal.addLast(url)
        true
    }

    fun poll(): String? = synchronized(lock) {
        this.priority.removeFirstOrNull() ?: normal.removeFirstOrNull()
    }

    fun finish(url: String, completed: Boolean) = synchronized(lock) {
        if (!completed) active.remove(url)
    }

    fun hasPending(): Boolean = synchronized(lock) { priority.isNotEmpty() || normal.isNotEmpty() }

    fun clear() = synchronized(lock) {
        priority.clear()
        normal.clear()
        active.clear()
    }
}

internal fun List<DownloadEntity>.donePrefetchTracks(): List<AudioTrack> =
    asSequence()
        .filter { it.state == DownloadState.DONE }
        .mapNotNull { it.toPrefetchTrack() }
        .toList()

internal fun DownloadEntity.toPrefetchTrack(): AudioTrack? {
    val folders = folders.split("/").filter { it.isNotBlank() }
    val refs = ScriptRef.decode(scripts).ifEmpty {
        scriptPath.takeIf { it.isNotBlank() }?.let {
            val url = when {
                it.startsWith("content:") || it.startsWith("file:") -> it
                else -> "file://$it"
            }
            listOf(ScriptRef(url, trackTitle, folders))
        }.orEmpty()
    }
    if (refs.isEmpty()) return null
    return AudioTrack(
        hash = trackHash,
        workId = workId,
        workTitle = workTitle,
        title = trackTitle,
        streamUrl = sourceUrl,
        downloadUrl = sourceUrl,
        durationSec = 0.0,
        size = totalBytes,
        folders = folders,
        localPath = storedLocation(),
        scripts = refs,
        nsfw = nsfw,
    )
}

internal fun selectScript(scripts: List<ScriptRef>, album: String, title: String): ScriptRef? =
    scripts.forTrack(album, title).firstOrNull() ?: scripts.minByOrNull { it.language.rank }
