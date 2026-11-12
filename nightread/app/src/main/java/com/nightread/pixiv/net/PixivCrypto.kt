package com.nightread.pixiv.net

import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object PixivCrypto {

    const val CLIENT_ID = "MOBrBDS8blbauoSck0ZfDbtuzpyT"
    const val CLIENT_SECRET = "lsACyCD94FhDUtGTXi3QzcFE2uU1hqtDaKeqrdwj"
    const val HASH_SALT = "28c1fdd170a5204386cb1313c7077b34f83e4aaf4aa829ce78c231e05b0bae2c"
    const val USER_AGENT = "PixivAndroidApp/5.0.166 (Android 13; Pixel 7)"
    const val IMAGE_USER_AGENT = "PixivIOSApp/5.8.0"
    const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"
    const val REDIRECT_URI = "https://app-api.pixiv.net/web/v1/users/auth/pixiv/callback"

    const val API_BASE = "https://app-api.pixiv.net"
    const val OAUTH_BASE = "https://oauth.secure.pixiv.net"
    const val IMAGE_BASE = "https://i.pximg.net"
    const val IMAGE_REFERER = "https://app-api.pixiv.net/"

    fun clientTime(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss+00:00", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    fun clientHash(time: String = clientTime()): String {
        val md = MessageDigest.getInstance("MD5")
        val bytes = md.digest((time + HASH_SALT).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { String.format("%02x", it) }
    }

    fun baseHeaders(accessToken: String? = null): MutableMap<String, String> {
        val time = clientTime()
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "App-OS" to "android",
            "App-OS-Version" to "13",
            "App-Version" to "5.0.166",
            "Accept-Language" to ACCEPT_LANGUAGE,
            "X-Client-Time" to time,
            "X-Client-Hash" to clientHash(time),
        )
        if (!accessToken.isNullOrEmpty()) headers["Authorization"] = "Bearer $accessToken"
        return headers
    }

    fun randomString(length: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val random = java.security.SecureRandom()
        return (0 until length).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
    }

    fun s256Challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }
}
