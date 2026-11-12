package com.nightread.pixiv.export

import android.content.Context
import com.nightread.pixiv.core.Container
import com.nightread.pixiv.data.NovelRepository
import com.nightread.pixiv.net.HttpRequest
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubExporter(
    private val context: Context,
    private val repository: NovelRepository,
) {

    data class Result(val file: File, val chapters: Int, val images: Int)

    suspend fun export(
        bookTitle: String,
        author: String,
        chapters: List<Novel>,
        onProgress: (String) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        val outputDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "NightRead").apply { mkdirs() }
        val safeName = bookTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { "novel" }
        val file = File(outputDir, "$safeName.epub")
        val imageIndex = linkedMapOf<String, String>()
        val chapterBodies = mutableListOf<Pair<String, String>>()
        val imageDir = File(outputDir, ".images-${System.nanoTime()}").apply { mkdirs() }

        try {
            chapters.forEachIndexed { index, chapter ->
                onProgress("正在整理第 ${index + 1}/${chapters.size} 章")
                val text = runCatching {
                    if (Container.safArchive.ready()) Container.safArchive.readText(chapter.id) else null
                }.getOrNull() ?: runCatching { repository.text(chapter.id) }.getOrNull()
                val body = StringBuilder()
                val paragraphs = text?.text.orEmpty().split("[newpage]")
                paragraphs.forEach { page ->
                    page.split("\n").forEach { line ->
                        if (line.isBlank()) return@forEach
                        val chapterTag = Regex("^\\[chapter:(.*)]$").find(line.trim())
                        if (chapterTag != null) {
                            body.append("<h2>").append(escape(chapterTag.groupValues[1])).append("</h2>\n")
                            return@forEach
                        }
                        val built = StringBuilder()
                        val regex = Regex("\\[uploadedimage:([^]]+)]")
                        var last = 0
                        regex.findAll(line).forEach { match ->
                            built.append(escape(line.substring(last, match.range.first)))
                            val id = match.groupValues[1].trim()
                            val url = text?.imageUrl(id) ?: ""
                            val name = imageIndex.getOrPut(url) { imageName(url, imageIndex.size + 1) }
                            if (url.isNotEmpty()) {
                                built.append("<img src=\"images/").append(name).append("\" alt=\"\"/>")
                            }
                            last = match.range.last + 1
                        }
                        built.append(escape(line.substring(last)))
                        val cleaned = built.toString().replace(Regex("\\[\\[rb:(.+?)>(.+?)]]"), "$1（$2）")
                        body.append("<p>").append(cleaned).append("</p>\n")
                    }
                }
                chapterBodies.add((if (chapter.title.isBlank()) "第 ${index + 1} 章" else chapter.title) to body.toString())
            }

            // 先把插图落到临时目录：content.opf 的 manifest 必须列出每一张图，
            // 否则 EPUB3 校验直接报 RSC-012，严格阅读器会把插图全部丢掉。
            val written = mutableListOf<String>()
            imageIndex.forEach { (url, name) ->
                if (url.isBlank()) return@forEach
                val bytes = runCatching { download(url) }.getOrNull() ?: return@forEach
                runCatching { File(imageDir, name).writeBytes(bytes) }.getOrNull() ?: return@forEach
                written.add(name)
            }

            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                val mime = "application/epub+zip".toByteArray()
                val crc = CRC32().apply { update(mime) }
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mime.size.toLong()
                    compressedSize = mime.size.toLong()
                    this.crc = crc.value
                }
                zip.putNextEntry(mimeEntry)
                zip.write(mime)
                zip.closeEntry()

                put(zip, "META-INF/container.xml", containerXml())
                put(zip, "OEBPS/style.css", style())
                put(zip, "OEBPS/content.opf", contentOpf(bookTitle, author, chapterBodies.size, written))
                put(zip, "OEBPS/nav.xhtml", navXhtml(bookTitle, chapterBodies.map { it.first }))
                chapterBodies.forEachIndexed { index, (title, body) ->
                    put(zip, "OEBPS/chapter${index + 1}.xhtml", chapterXhtml(title, body))
                }
                written.forEach { name ->
                    put(zip, "OEBPS/images/$name", File(imageDir, name).readBytes())
                }
            }
            Result(file, chapterBodies.size, written.size)
        } catch (t: Throwable) {
            // 半成品 epub 不能留在导出目录里冒充成功产物。
            runCatching { file.delete() }
            throw t
        } finally {
            runCatching { imageDir.deleteRecursively() }
        }
    }

    private fun imageName(url: String, ordinal: Int): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("jpg", "jpeg", "png", "gif", "webp") } ?: "jpg"
        return "img$ordinal.$ext"
    }

    private fun mediaTypeFor(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    private suspend fun download(url: String): ByteArray? {
        val response = Container.transport.execute(
            HttpRequest(
                method = "GET",
                url = url,
                headers = mapOf("Referer" to "https://app-api.pixiv.net/"),
                timeoutMs = 20000,
            ),
        )
        return if (response.code in 200..299) response.body else null
    }

    private fun put(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun put(zip: ZipOutputStream, name: String, content: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content)
        zip.closeEntry()
    }

    private fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun style(): String = """
        body { font-family: serif; line-height: 1.8; margin: 2em; color: #1f1f1f; }
        h2 { font-size: 1.2em; margin: 1.6em 0 0.8em; }
        p { text-indent: 1.5em; margin: 0 0 0.9em; }
        img { max-width: 100%; height: auto; display: block; margin: 1em auto; }
    """.trimIndent()

    private fun containerXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    private fun contentOpf(title: String, author: String, chapters: Int, images: List<String>): String {
        val items = buildString {
            append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
            append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>\n")
            for (i in 1..chapters) {
                append("<item id=\"c$i\" href=\"chapter$i.xhtml\" media-type=\"application/xhtml+xml\"/>\n")
            }
            images.forEachIndexed { index, name ->
                append("<item id=\"i").append(index + 1).append("\" href=\"images/").append(name)
                    .append("\" media-type=\"").append(mediaTypeFor(name)).append("\"/>\n")
            }
        }
        val refs = buildString {
            append("<itemref idref=\"nav\"/>\n")
            for (i in 1..chapters) append("<itemref idref=\"c$i\"/>\n")
        }
        val modified = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date())
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">nightread-${System.currentTimeMillis()}</dc:identifier>
                <dc:title>${escape(title)}</dc:title>
                <dc:creator>${escape(author)}</dc:creator>
                <dc:language>zh</dc:language>
                <!-- EPUB3 强制要求 dcterms:modified，缺了 epubcheck 每次导出都失败。 -->
                <meta property="dcterms:modified">$modified</meta>
              </metadata>
              <manifest>
                $items
              </manifest>
              <spine>
                $refs
              </spine>
            </package>
        """.trimIndent()
    }

    private fun navXhtml(title: String, chapters: List<String>): String {
        val links = chapters.mapIndexed { index, chapter ->
            "<li><a href=\"chapter${index + 1}.xhtml\">${escape(chapter)}</a></li>"
        }.joinToString("\n")
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <head><title>${escape(title)}</title></head>
            <body>
              <nav epub:type="toc"><h1>${escape(title)}</h1><ol>
              $links
              </ol></nav>
            </body>
            </html>
        """.trimIndent()
    }

    private fun chapterXhtml(title: String, body: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml">
        <head><title>${escape(title)}</title><link rel="stylesheet" type="text/css" href="style.css"/></head>
        <body>
          <h2>${escape(title)}</h2>
          $body
        </body>
        </html>
    """.trimIndent()
}
