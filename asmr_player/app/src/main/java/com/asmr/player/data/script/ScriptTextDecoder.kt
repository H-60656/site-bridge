package com.asmr.player.data.script

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object ScriptTextDecoder {

    private val UTF8 = Charsets.UTF_8
    private val UTF16LE = Charsets.UTF_16LE
    private val UTF16BE = Charsets.UTF_16BE
    private val FALLBACK_CHARSETS = listOfNotNull(
        UTF16LE,
        UTF16BE,
        runCatching { Charset.forName("Shift_JIS") }.getOrNull(),
        runCatching { Charset.forName("GB18030") }.getOrNull(),
        runCatching { Charset.forName("EUC-JP") }.getOrNull(),
        runCatching { Charset.forName("Big5") }.getOrNull(),
    )
    private val CHARSET_PATTERN = Regex("charset\\s*=\\s*[\"']?([^;\"']+)", RegexOption.IGNORE_CASE)
    private val KANA = Regex("[\\u3040-\\u30ff\\uff66-\\uff9f]")
    private val CJK = Regex("[\\u3400-\\u9fff]")

    fun decode(bytes: ByteArray, contentType: String? = null): String {
        if (bytes.isEmpty()) return ""
        val bom = bom(bytes)
        if (bom != null) {
            decodeStrict(bytes, bom.second, bom.first)?.let { return it.normalize() }
        }
        val declared = declaredCharset(contentType)
        if (declared != null) {
            decodeStrict(bytes, 0, declared)?.let { return it.normalize() }
        }
        decodeStrict(bytes, 0, UTF8)?.let { return it.normalize() }
        detectUtf16(bytes)?.let { charset ->
            decodeStrict(bytes, 0, charset)?.let { return it.normalize() }
        }
        val candidates = FALLBACK_CHARSETS.mapNotNull { charset ->
            decodeStrict(bytes, 0, charset)?.let { charset to it }
        }
        val japanese = candidates.filter { (charset, text) ->
            charset.name() == "Shift_JIS" || charset.name() == "EUC-JP"
        }.filter { (_, text) -> isJapaneseText(text) }
        if (japanese.isNotEmpty()) return japanese.maxByOrNull { score(it.second) }!!.second.normalize()
        val best = candidates.maxByOrNull { score(it.second) }?.second
        return (best ?: bytes.toString(UTF8)).normalize()
    }

    private fun bom(bytes: ByteArray): Pair<Charset, Int>? = when {
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> UTF8 to 3

        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() -> UTF16LE to 2

        bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte() -> UTF16BE to 2

        else -> null
    }

    private fun declaredCharset(contentType: String?): Charset? {
        val name = contentType?.let { CHARSET_PATTERN.find(it)?.groupValues?.get(1) } ?: return null
        return runCatching { Charset.forName(name.trim()) }.getOrNull()
    }

    private fun detectUtf16(bytes: ByteArray): Charset? {
        if (bytes.size < 8 || bytes.size % 2 != 0) return null
        val pairs = bytes.size / 2
        val evenZeros = bytes.indices.count { it % 2 == 0 && bytes[it] == 0.toByte() }
        val oddZeros = bytes.indices.count { it % 2 == 1 && bytes[it] == 0.toByte() }
        return when {
            oddZeros > pairs / 3 && evenZeros < pairs / 8 -> UTF16LE
            evenZeros > pairs / 3 && oddZeros < pairs / 8 -> UTF16BE
            else -> null
        }
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, charset: Charset): String? = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun isJapaneseText(text: String): Boolean {
        val kana = KANA.findAll(text).count()
        val cjk = CJK.findAll(text).count()
        return kana >= 2 && kana * 6 >= cjk
    }

    private fun score(text: String): Int {
        val kana = KANA.findAll(text).count()
        val cjk = CJK.findAll(text).count()
        val replacement = text.count { it == '\uFFFD' }
        val control = text.count { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' }
        val letters = text.count { it.isLetter() }
        val kanaWeight = if (kana >= 2 && kana * 6 >= cjk) 6 else 1
        return kana * kanaWeight + cjk * 2 + letters - replacement * 30 - control * 8
    }

    private fun String.normalize(): String = trimStart('\uFEFF')
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trim('\u0000')
}
