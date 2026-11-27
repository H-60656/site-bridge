package com.asmr.player.data.translate

import org.junit.Assert.assertEquals
import org.junit.Test

class TranslationTextTest {

    @Test
    fun unescapesTranslationServiceHtmlEntities() {
        val raw = "&quot;你好&quot; &amp; &#39;世界&#39; &lt;3 &gt;1"

        assertEquals("\"你好\" & '世界' <3 >1", TranslationText.unescapeHtml(raw))
    }

    @Test
    fun doesNotDoubleDecodeEscapedAmpersand() {
        assertEquals("&quot;", TranslationText.unescapeHtml("&amp;quot;"))
    }
}
