package com.nightread.pixiv

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.core.CrashHandler
import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.PixivCrypto

class NightReadApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.28).build() }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("image_cache"))
                .maxSizeBytes(96L * 1024 * 1024)
                .build()
        }
        .crossfade(true)
        .okHttpClient {
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val host = request.url.host
                    if (host.endsWith("pximg.net")) {
                        chain.proceed(
                            request.newBuilder()
                                .header("Referer", "https://app-api.pixiv.net/")
                                .header("User-Agent", PixivCrypto.IMAGE_USER_AGENT)
                                .build(),
                        )
                    } else {
                        chain.proceed(request)
                    }
                }
                .build()
        }
        .build()

    override fun onCreate() {
        super.onCreate()
        Logx.init(this)
        Container.init(this)
        CrashHandler.install(this)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch { runCatching { Container.tempCache.prune() } }
        if (Container.settings.loggedIn) {
            scope.launch {
                runCatching { Container.repository.recommended() }
                runCatching { Container.repository.trendingTags() }
            }
        }
    }
}
