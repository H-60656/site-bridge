package com.asmr.player.data.remote

object EchNative {

    val available: Boolean by lazy {
        runCatching { System.loadLibrary("asmr_ech") }.isSuccess
    }

    external fun setStrict(strict: Boolean)

    external fun open(
        host: String,
        path: String,
        ip: String,
        echConfig: String,
        range: String?,
        userAgent: String?,
    ): Long

    external fun status(handle: Long): Int

    external fun header(handle: Long, name: String): String?

    external fun read(handle: Long, buffer: ByteArray): Int

    external fun close(handle: Long)

    external fun lastError(): String?
}
