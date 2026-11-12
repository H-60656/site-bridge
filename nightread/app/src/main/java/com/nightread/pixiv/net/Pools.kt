package com.nightread.pixiv.net

object Pools {

    const val API_HOST = "app-api.pixiv.net"
    const val OAUTH_HOST = "oauth.secure.pixiv.net"
    const val IMAGE_HOST = "i.pximg.net"
    const val WEB_HOST = "www.pixiv.net"
    const val ECH_PUBLIC_NAME = "cloudflare-ech.com"

    private val api = listOf(
        "104.18.10.118",
        "104.18.11.118",
        "210.140.139.155",
    )

    private val oauth = listOf(
        "104.18.10.118",
        "104.18.11.118",
        "210.140.139.155",
    )

    private val image = listOf(
        "210.140.139.133",
        "210.140.139.134",
        "210.140.139.130",
        "210.140.139.136",
        "210.140.139.137",
        "210.140.139.138",
        "210.140.139.131",
        "210.140.139.129",
    )

    val cloudflare = listOf(
        "104.18.10.118",
        "104.18.11.118",
    )

    @Volatile
    var imageOverride: String = ""

    private fun imageDynamic(): List<String> =
        if (imageOverride.isBlank()) image else listOf(imageOverride) + image.filter { it != imageOverride }

    fun known(host: String): List<String> = when {
        host.equals(API_HOST, true) -> api
        host.equals(OAUTH_HOST, true) -> oauth
        host.equals(IMAGE_HOST, true) -> imageDynamic()
        else -> emptyList()
    }

    /** 与 [known] 同义，保留这个名字给旧的调用点。 */
    fun ips(host: String): List<String> = known(host)
}
