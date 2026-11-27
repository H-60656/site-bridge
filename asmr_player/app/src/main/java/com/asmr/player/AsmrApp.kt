package com.asmr.player

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.asmr.player.util.AppLog
import com.asmr.player.util.NetworkPolicy
import com.asmr.player.BuildConfig
import com.asmr.player.data.prefs.SettingsStore
import com.asmr.player.data.remote.EchNative
import com.asmr.player.data.remote.EchTunnel
import com.asmr.player.data.remote.SourceRouter
import com.asmr.player.data.remote.SeedProvider
import com.asmr.player.data.remote.Upstream
import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.data.translate.BergamotEngine
import com.asmr.player.data.translate.MetadataTranslator
import com.asmr.player.data.translate.OnlineTranslator
import com.asmr.player.data.translate.SubtitleTranslationCache
import com.asmr.player.data.translate.TranslationProvider
import com.asmr.player.data.local.BookmarkStore
import com.asmr.player.data.local.CacheJanitor
import com.asmr.player.data.local.FileSweeper
import com.asmr.player.data.local.ListeningStatsStore
import com.asmr.player.data.repo.LibraryRepository
import com.asmr.player.download.DownloadManager
import com.asmr.player.download.LocalImporter
import com.asmr.player.download.OfflineCacheSync
import com.asmr.player.player.TranslationBackgroundMonitor
import com.asmr.player.ui.screens.player.ChineseScript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class AsmrApp : Application(), ImageLoaderFactory {

    lateinit var settings: SettingsStore
        private set
    lateinit var asmr: AsmrRepository
        private set
    lateinit var library: LibraryRepository
        private set
    lateinit var downloads: DownloadManager
        private set
    lateinit var bookmarks: BookmarkStore
        private set
    lateinit var listeningStats: ListeningStatsStore
        private set

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLog.installCrashHandler()
        AppLog.section("启动 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        settings = SettingsStore(this)
        SubtitleTranslationCache.attach(this)
        BergamotEngine.init(this)
        asmr = AsmrRepository(SourceRouter(settings), settings)
        library = LibraryRepository(this)
        downloads = DownloadManager(this, library)
        bookmarks = BookmarkStore(this)
        listeningStats = ListeningStatsStore(this)
        EchTunnel.start()
        appScope.launch { ChineseScript.preload() }
        // 两个清理任务互不依赖：串行会让启动时白等一次全量文件校验。
        appScope.launch {
            runCatching { LocalImporter.scan(this@AsmrApp, library) }
                .onFailure { AppLog.w("LOCAL", "启动扫描本地作品失败", it) }
            FileSweeper.run(this@AsmrApp, library)
        }
        appScope.launch {
            runCatching { AppLog.cleanup(settings.settings.first().logRetentionDays) }
        }
        appScope.launch {
            delay(2_500L)
            runCatching { library.backfillLibraryCovers() }
                .onFailure { AppLog.w("COVER", "库封面补写失败", it) }
        }
        appScope.launch { CacheJanitor.cleanup(this@AsmrApp, library) }
        appScope.launch { runCatching { OnlineTranslator.pruneCache() } }
        MetadataTranslator.start(this)
        TranslationBackgroundMonitor.start(this)
        appScope.launch {
            val current = settings.settings.first()
            if (current.translationProvider == TranslationProvider.FIREFOX.id &&
                current.autoTranslateJapanese &&
                NetworkPolicy.isWifiOrEthernet(this@AsmrApp)
            ) {
                runCatching { BergamotEngine.preload() }
                    .onFailure { AppLog.w("BERGAMOT", "启动预下载本地翻译模型失败", it) }
            }
        }
        appScope.launch { runCatching { library.repairHistoryTitles() } }
        appScope.launch {
            delay(1_500L)
            runCatching { OfflineCacheSync.run(this@AsmrApp, asmr, library) }
                .onFailure { AppLog.w("CACHE", "启动同步失败", it) }
        }
        appScope.launch {
            var lastStrictTls: Boolean? = null
            settings.settings.collect { value ->
                runCatching {
                    if (EchNative.available && value.strictTls != lastStrictTls) {
                        EchNative.setStrict(value.strictTls)
                        lastStrictTls = value.strictTls
                    }
                }
            }
        }
        appScope.launch {
            runCatching {
                SeedProvider.addresses(Upstream.API_HOST)
                SeedProvider.addresses(Upstream.MEDIA_HOST)
            }
        }
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(
            Upstream.media.newBuilder()
                .dispatcher(okhttp3.Dispatcher().apply {
                    maxRequests = 2
                    maxRequestsPerHost = 2
                })
                .build(),
        )
        .crossfade(220)
        .respectCacheHeaders(false)
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.15).build() }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("image_cache"))
                .maxSizeBytes(200L * 1024 * 1024)
                .build()
        }
        .build()

    companion object {
        lateinit var instance: AsmrApp
            private set
    }
}
