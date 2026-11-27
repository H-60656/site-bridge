package com.asmr.player.data.translate

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BergamotRegistryContractTest {

    private val registry: String = listOf(
        File("src/main/assets/bergamot/registry.json"),
        File("app/src/main/assets/bergamot/registry.json"),
    ).first { it.isFile }.readText()

    @Test
    fun registryExposesFileEntriesDirectly() {
        listOf("jaen", "enzh").forEach { key ->
            assertTrue(registry.contains("\"$key\""))
            assertTrue(Regex("\"$key\"\\s*:\\s*\\{\\s*\"model\"").containsMatchIn(registry))
        }
        assertTrue(registry.contains("model.jaen.intgemm.alphas.bin"))
        assertTrue(registry.contains("vocab.jaen.spm"))
        assertTrue(registry.contains("srcvocab.enzh.spm"))
        assertTrue(registry.contains("trgvocab.enzh.spm"))
    }

    @Test
    fun registryDoesNotWrapFilesTwice() {
        assertTrue(!registry.contains("\"files\""))
    }
}
