package com.asmr.player.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class WorkIdQueryTest {

    @Test
    fun readsAPlainNumericWorkId() {
        assertEquals(1698229L, workIdQuery("1698229"))
        assertEquals(1698229L, workIdQuery(" 1698229 "))
    }

    @Test
    fun readsRjCodeAsHentaiWorkId() {
        assertEquals(SourceId.hentaiId("RJ245055"), workIdQuery("RJ245055"))
        assertEquals(SourceId.hentaiId("RJ245055"), workIdQuery(" rj245055 "))
        assertEquals("RJ245055", SourceId.hentaiCode(workIdQuery("RJ245055")!!))
        assertTrue(SourceId.isHentai(workIdQuery("RJ245055")!!))
    }

    @Test
    fun onlyHentaiSourceDirectlyResolvesRjCodes() {
        assertNull(searchWorkId("RJ245055", SourceId.ASMR_ONE, 1))
        assertEquals(SourceId.hentaiId("RJ245055"), searchWorkId("RJ245055", SourceId.ASMR_HENTAI, 1))
        assertNull(searchWorkId("RJ245055", SourceId.ASMR_HENTAI, 2))
        assertEquals(1698229L, searchWorkId("1698229", SourceId.ASMR_ONE, 1))
    }

    @Test
    fun moonIdsAreNamespacedSeparatelyFromHentai() {
        val moon = SourceId.moonId(1698229L)
        assertEquals(SourceId.ASMR_MOON, SourceId.ofId(moon))
        assertEquals(1698229L, SourceId.moonRawId(moon)!!)
        assertFalse(SourceId.isHentai(moon))
        assertNull(searchWorkId("1698229", SourceId.ASMR_MOON, 1))
        assertNull(searchWorkId("RJ245055", SourceId.ASMR_MOON, 1))
    }

    @Test
    fun moonSequenceIdsRoundTripWithoutCollidingWithLegacyIds() {
        val sequence = 7L
        val id = SourceId.moonSequenceId(sequence)
        assertEquals(sequence, SourceId.moonSequence(id))
        assertEquals(SourceId.ASMR_MOON, SourceId.ofId(id))
        assertNull(SourceId.moonSequence(SourceId.moonId(123L)))
    }

    @Test
    fun rejectsMixedTextAndInvalidNumbers() {
        assertNull(workIdQuery("RJ245055A"))
        assertNull(workIdQuery("RJ"))
        assertNull(workIdQuery("1698229a"))
        assertNull(workIdQuery("0"))
        assertNull(workIdQuery("0000"))
        assertNull(workIdQuery(""))
        assertNull(workIdQuery("999999999999999999999"))
    }
}
