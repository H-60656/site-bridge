package com.asmr.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchQueueTest {

    @Test
    fun duplicateUrlIsIgnoredWhileActive() {
        val queue = PrefetchQueue()
        assertTrue(queue.offer("a"))
        assertFalse(queue.offer("a"))
        assertEquals("a", queue.poll())
    }

    @Test
    fun successfulUrlStaysDeduplicated() {
        val queue = PrefetchQueue()
        assertTrue(queue.offer("a"))
        queue.poll()
        queue.finish("a", true)
        assertFalse(queue.offer("a"))
    }

    @Test
    fun failedUrlCanBeRetried() {
        val queue = PrefetchQueue()
        assertTrue(queue.offer("a"))
        queue.poll()
        queue.finish("a", false)
        assertTrue(queue.offer("a"))
        assertEquals("a", queue.poll())
    }

    @Test
    fun pendingCapacityRejectsWithoutLosingLaterRetry() {
        val queue = PrefetchQueue(maxPending = 1)
        assertTrue(queue.offer("a"))
        assertFalse(queue.offer("b"))
        assertEquals("a", queue.poll())
        assertTrue(queue.offer("b"))
        assertEquals("b", queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun priorityWorkRunsBeforeBackgroundAndEvictsWhenFull() {
        val queue = PrefetchQueue(maxPending = 2)
        assertTrue(queue.offer("background"))
        assertTrue(queue.offer("playing", priorityFirst = true))
        assertEquals("playing", queue.poll())
        assertEquals("background", queue.poll())
        assertTrue(queue.offer("background2"))
        assertTrue(queue.offer("urgent", priorityFirst = true))
        assertEquals("urgent", queue.poll())
        assertEquals("background2", queue.poll())
    }

    @Test
    fun priorityRejectsWhenOnlyPriorityPendingAndFull() {
        val queue = PrefetchQueue(maxPending = 1)
        assertTrue(queue.offer("a", priorityFirst = true))
        assertFalse(queue.offer("b", priorityFirst = true))
        assertFalse(queue.offer("b"))
        assertEquals("a", queue.poll())
        assertTrue(queue.offer("b"))
        assertEquals("b", queue.poll())
    }

    @Test
    fun clearRemovesPendingAndActive() {
        val queue = PrefetchQueue()
        assertTrue(queue.offer("a"))
        queue.clear()
        assertNull(queue.poll())
        assertTrue(queue.offer("a"))
    }
}
