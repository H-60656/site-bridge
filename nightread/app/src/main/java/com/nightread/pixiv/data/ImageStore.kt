package com.nightread.pixiv.data

import android.content.Context
import com.nightread.pixiv.core.Logx
import java.io.File
import java.security.MessageDigest

class ImageStore(context: Context) {

    private val root = File(context.filesDir, "novelimg").apply { mkdirs() }

    fun read(url: String): ByteArray? {
        variantsOf(url).forEach { candidate ->
            val file = fileFor(candidate)
            if (file.exists() && file.length() > 0L) {
                return runCatching { file.readBytes() }.getOrNull()
            }
        }
        return null
    }

    fun put(url: String, bytes: ByteArray) {
        runCatching { fileFor(canonical(url)).writeBytes(bytes) }
        trim()
    }

    private fun trim() {
        val cap = 400L * 1024L * 1024L
        val files = root.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        if (total <= cap) return
        // 原来是"只有超过 7 天的才删"，于是文件都还新的时候上限永远不生效（400 MB 只是个数字）。
        // 现在按最旧优先删到上限以下，7 天保护只在还有余量时保留偏好。
        var removed = 0
        val protectAfter = System.currentTimeMillis() - 7L * 24L * 3600 * 1000
        files.filter { it.lastModified() < protectAfter }.forEach { file ->
            if (total > cap) {
                total -= file.length()
                if (file.delete()) removed++
            }
        }
        if (total > cap) {
            files.filter { it.lastModified() >= protectAfter }.forEach { file ->
                if (total > cap) {
                    total -= file.length()
                    if (file.delete()) removed++
                }
            }
        }
        if (removed > 0) Logx.i("Image", "插图超限清理 $removed 个旧文件，剩余 ${total / 1024} KB")
    }

    fun path(url: String): File? {
        variantsOf(url).forEach { candidate ->
            val file = fileFor(candidate)
            if (file.exists() && file.length() > 0L) return file
        }
        return null
    }

    fun contains(url: String): Boolean = path(url) != null

    fun sizeBytes(): Long = root.listFiles()?.sumOf { it.length() } ?: 0L

    fun count(): Int = root.listFiles()?.count { it.length() > 0L } ?: 0

    fun removeByHash(hash: String) {
        fileForHash(hash)?.delete()
    }

    fun clear() {
        root.listFiles()?.forEach { it.delete() }
    }

    fun cleanup(keep: Set<String>) {
        root.listFiles()?.forEach { file ->
            if (file.name !in keep) file.delete()
        }
    }

    private fun variantsOf(url: String): List<String> = listOf(canonicalUrl(url), url).distinct()

    private fun canonical(url: String): String = canonicalUrl(url)

    private fun fileFor(url: String): File = File(root, hash(url))

    private fun fileForHash(hash: String): File? = root.listFiles()?.firstOrNull { it.name == hash }

    companion object {
        const val TEMP_TTL_MS = 24L * 60L * 60L * 1000L

        /** 去掉 pixiv 的 `/c/540x540_70/` 尺寸段——同一张图的不同尺寸要落到同一个文件名。 */
        fun canonicalUrl(url: String): String =
            url.replace(Regex("/c/[0-9]+x[0-9]+(_[0-9]+)?/"), "/")

        /**
         * 磁盘上真正用的键。`offline_images.url_hash` 必须存这个值：曾经存的是 hash(原始 url)，
         * 而文件落在 hash(canonicalUrl)，于是 cleanup(remainingRefs()) 认为所有图都不在引用里，
         * 把已下载作品的插图全删了。
         */
        fun keyOf(url: String): String = hash(canonicalUrl(url))

        fun hash(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            return digest.joinToString("") { String.format("%02x", it) }
        }
    }
}
