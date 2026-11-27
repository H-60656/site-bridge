package com.asmr.player.data.remote

import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object Upstream {
    const val API_ORIGIN = "https://api.asmr.one"
    const val API_HOST = "api.asmr.one"
    const val MEDIA_HOST = "raw.kiko-play-niptan.one"

    val fallbackSeeds: List<String> = listOf(
        "104.18.10.118",
        "104.18.11.118",
        "104.20.28.232",
        "172.66.170.170",
        "104.16.5.35",
        "172.66.40.1",
        "104.18.42.118",
        "172.66.41.1",
    )

    val seedAddresses: List<String> get() = fallbackSeeds

    class PinnedDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!hostname.endsWith(".asmr.one", true) && !hostname.contains("niptan", true)) {
                return Dns.SYSTEM.lookup(hostname)
            }
            val pinned = SeedProvider.addresses(hostname).mapNotNull { ip ->
                runCatching { InetAddress.getByName(ip) }.getOrNull()
            }
            if (pinned.isNotEmpty()) return pinned
            val fallback = fallbackSeeds.mapNotNull { ip ->
                runCatching { InetAddress.getByName(ip) }.getOrNull()
            }
            if (fallback.isNotEmpty()) return fallback
            throw java.net.UnknownHostException(hostname)
        }
    }

    private fun dispatcher(): Dispatcher = Dispatcher().apply {
        maxRequests = 6
        maxRequestsPerHost = 6
    }

    val api: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(dispatcher())
            .addInterceptor(TunnelGuard.GuardInterceptor())
            .cookieJar(MoonCookieStore)
            .dns(PinnedDns())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    val media: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(dispatcher())
            .addInterceptor(TunnelGuard.GuardInterceptor())
            .cookieJar(MoonCookieStore)
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.url.host.endsWith("asmrhentai.net") -> {
                        val builder = request.newBuilder().header("Referer", "https://asmrhentai.net/")
                        if (request.method == "GET" &&
                            request.url.encodedPath.endsWith(".opus") &&
                            request.header("Range") == null
                        ) {
                            builder.header("Range", "bytes=0-")
                        }
                        chain.proceed(builder.build())
                    }

                    request.url.host.endsWith("asmrmoon.com") -> {
                        val builder = request.newBuilder()
                            .header("Referer", "https://asmrmoon.com/")
                            .header("Accept", "image/avif,image/webp,image/*,audio/*,*/*;q=0.8")
                        chain.proceed(builder.build())
                    }

                    else -> chain.proceed(request)
                }
            }
            .dns(PinnedDns())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    fun coverUrl(workId: Long, type: String = "240x240"): String =
        "$API_ORIGIN/api/cover/$workId.jpg?type=$type"
}
