// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.pairing.ReplayWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 64-wide sliding replay window: in-order, out-of-order, replays, the window edge, zero,
 * negative numbers and sequences close to the end of the `Long` range.
 */
class ReplayWindowTest {

    @Test
    fun `in order frames are accepted exactly once`() {
        val window = ReplayWindow()
        for (seq in 0L until 10L) {
            assertTrue("seq $seq should be fresh", window.offer(seq))
            assertEquals(seq, window.highest)
        }
        assertEquals(9L, window.highest)
        assertFalse("seq 5 is a replay", window.offer(5L))
        assertFalse(window.accept(5L))
        assertEquals(9L, window.highest)
    }

    @Test
    fun `accept is a pure check and markSeen commits`() {
        val window = ReplayWindow()
        assertTrue(window.accept(3L))
        assertTrue("accept must not mutate the window", window.accept(3L))
        assertFalse(window.isSeen(3L))
        assertEquals(-1L, window.highest)

        assertTrue(window.markSeen(3L))
        assertTrue(window.isSeen(3L))
        assertEquals(3L, window.highest)
        assertFalse(window.markSeen(3L))
        assertFalse(window.accept(3L))
    }

    @Test
    fun `out of order frames inside the window are accepted`() {
        val window = ReplayWindow()
        assertTrue(window.offer(1L))
        assertTrue(window.offer(3L))
        assertTrue("2 arrives late but is still inside the window", window.offer(2L))
        assertEquals(3L, window.highest)
        assertFalse(window.offer(2L))
        assertFalse(window.offer(3L))
        assertTrue(window.offer(4L))
    }

    @Test
    fun `frames older than the window are rejected`() {
        val window = ReplayWindow()
        assertTrue(window.offer(0L))
        assertTrue(window.offer(70L))
        assertEquals(70L, window.highest)

        assertTrue("offset 60 is inside the window", window.offer(10L))
        assertTrue("offset 63 is the last slot still inside", window.accept(7L))
        assertFalse("offset 64 is exactly outside the window", window.accept(6L))
        assertFalse("offset 65 is outside the window", window.accept(5L))
        assertTrue(window.offer(7L))
        assertFalse(window.accept(7L))
    }

    @Test
    fun `zero is a valid sequence and negatives never are`() {
        val window = ReplayWindow()
        assertTrue(window.accept(0L))
        assertTrue(window.offer(0L))
        assertEquals(0L, window.highest)
        assertFalse(window.offer(0L))

        assertFalse(window.accept(-1L))
        assertFalse(window.offer(-1L))
        assertFalse(window.markSeen(-1L))
        assertFalse(window.isSeen(-1L))
        assertEquals(0L, window.highest)

        assertFalse(window.accept(Long.MIN_VALUE))
        assertFalse(window.markSeen(Long.MIN_VALUE))
        assertFalse(window.offer(-64L))
        assertFalse(window.isSeen(-64L))
    }

    @Test
    fun `a large jump slides the window and forgets everything older`() {
        val window = ReplayWindow()
        for (seq in 0L until 4L) assertTrue(window.offer(seq))
        assertTrue(window.offer(1_000L))
        assertEquals(1_000L, window.highest)

        assertTrue("999 is inside the new window", window.accept(999L))
        assertTrue(window.offer(999L))
        assertFalse("936 is exactly outside the new window", window.accept(936L))
        assertTrue("937 is the oldest sequence still inside", window.accept(937L))
        assertFalse("the pre-jump sequences are gone", window.accept(3L))
    }

    @Test
    fun `sequences at the end of the long range stay ordered`() {
        val window = ReplayWindow()
        val last = Long.MAX_VALUE
        assertTrue(window.offer(last - 1L))
        assertTrue(window.offer(last))
        assertEquals(last, window.highest)
        assertFalse("replay of the highest sequence", window.offer(last))
        assertFalse("replay of the second highest sequence", window.offer(last - 1L))

        assertTrue("offset 63 is still inside", window.accept(last - 63L))
        assertFalse("offset 64 is outside", window.accept(last - 64L))
        assertTrue(window.offer(last - 63L))
        assertFalse(window.offer(last - 63L))
    }

    @Test
    fun `reset clears the window`() {
        val window = ReplayWindow()
        assertTrue(window.offer(5L))
        assertTrue(window.isSeen(5L))
        window.reset()
        assertEquals(-1L, window.highest)
        assertFalse(window.isSeen(5L))
        assertTrue(window.accept(5L))
        assertTrue(window.offer(5L))
        assertEquals(5L, window.highest)
    }

    @Test
    fun `a narrow window honours its own width`() {
        val narrow = ReplayWindow(width = 1)
        assertTrue(narrow.offer(5L))
        assertTrue(narrow.offer(6L))
        assertFalse("with width 1 the previous sequence is already outside", narrow.accept(5L))
        assertFalse(narrow.offer(5L))
        assertTrue(narrow.offer(7L))
        assertEquals(7L, narrow.highest)

        val eight = ReplayWindow(width = 8)
        assertTrue(eight.offer(20L))
        assertTrue(eight.offer(27L))
        assertFalse("20 is the oldest slot still inside, but it was already seen", eight.accept(20L))
        assertTrue("21 was not seen yet", eight.accept(21L))
        assertFalse("19 is outside a width-8 window", eight.accept(19L))
        assertTrue(eight.offer(21L))
        assertFalse(eight.offer(21L))
    }

    @Test
    fun `the window width is validated`() {
        assertThrows(IllegalArgumentException::class.java) { ReplayWindow(width = 0) }
        assertThrows(IllegalArgumentException::class.java) { ReplayWindow(width = -1) }
        assertThrows(IllegalArgumentException::class.java) { ReplayWindow(width = 65) }
        assertEquals(64, ReplayWindow.DEFAULT_WIDTH)
        assertEquals(64, ReplayWindow.MAX_WIDTH)
    }

    @Test
    fun `an arrival shuffle converges on the same accepted set`() {
        val window = ReplayWindow()
        val order = (0L until 64L).sortedByDescending { (it * 37) % 64 }
        val outcomes = order.map { window.offer(it) }
        assertEquals("every first sight of a sequence must be accepted", 64, outcomes.count { it })
        assertFalse("nothing is fresh after the full sequence", (0L until 64L).any { window.accept(it) })
    }
}
