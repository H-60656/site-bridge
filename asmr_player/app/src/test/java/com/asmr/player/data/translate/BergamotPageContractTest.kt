package com.asmr.player.data.translate

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BergamotPageContractTest {

    private fun asset(name: String): String = listOf(
        File("src/main/assets/bergamot/$name"),
        File("app/src/main/assets/bergamot/$name"),
    ).first { it.isFile }.readText()

    @Test
    fun pageUsesIsolatedBatchFallback() {
        val page = asset("index.html")
        assertTrue(page.contains("import { translateTexts } from \"./batch.js\""))
        assertTrue(page.contains("await translateTexts(translator, texts, from, \"zh\")"))
        assertTrue(!page.contains("Promise.all(texts.map((text)"))
    }

    @Test
    fun fallbackRetriesEachText() {
        val batch = asset("batch.js")
        assertTrue(batch.contains("for (let index = 0"))
        assertTrue(batch.contains("catch (_)"))
    }
}
