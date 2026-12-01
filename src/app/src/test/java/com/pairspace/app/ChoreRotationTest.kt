// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ChoreRotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Contract for the chore rotation rules (`domain/ChoreRotation.kt`).
 *
 * Weekly chores alternate between the two people, the alternation survives a year boundary,
 * a chore that was not done in the current week is due, and the no-partner case must always
 * stay with the local user instead of rendering an empty owner.
 */
class ChoreRotationTest {

    private val self = "me"
    private val partner = "them"

    @Test
    fun `a chore alternates owners on consecutive weeks`() {
        val start = 100L
        val first = ChoreRotation.assigneeFor("dishes", start, self, partner)
        val second = ChoreRotation.assigneeFor("dishes", start + 1L, self, partner)
        assertTrue("every week must flip the owner", first != second)
        assertEquals(first, ChoreRotation.assigneeFor("dishes", start + 2L, self, partner))
        assertEquals(second, ChoreRotation.assigneeFor("dishes", start + 3L, self, partner))
    }

    @Test
    fun `different chores can start on different sides`() {
        assertEquals(
            "the starting side comes from the chore id, so identical chores would collide",
            ChoreRotation.assigneeFor("a", 100L, self, partner),
            ChoreRotation.assigneeFor("a", 100L, self, partner),
        )
        assertTrue(
            "two ids with different hashes should not always get the same owner",
            ChoreRotation.assigneeFor("a", 100L, self, partner) !=
                ChoreRotation.assigneeFor("b", 100L, self, partner),
        )
        assertEquals(ChoreRotation.startsWithSelf("a"), ChoreRotation.assigneeFor("a", 0L, self, partner) == self)
    }

    @Test
    fun `assignment is deterministic for every week`() {
        for (week in 0L..30L) {
            val owner = ChoreRotation.assigneeFor("vacuum", week, self, partner)
            assertEquals(owner, ChoreRotation.assigneeFor("vacuum", week, self, partner))
            assertTrue("owner must be one of the pair", owner == self || owner == partner)
        }
        assertEquals(ChoreRotation.stableHash("vacuum"), ChoreRotation.stableHash("vacuum"))
        assertTrue(ChoreRotation.stableHash("") >= 0L)
    }

    @Test
    fun `without a partner every chore stays with self`() {
        for (week in 0L..20L) {
            assertEquals(self, ChoreRotation.assigneeFor("dishes", week, self, null))
            assertEquals(self, ChoreRotation.assigneeFor("dishes", week, self, ""))
            assertEquals(self, ChoreRotation.assigneeFor("dishes", week, self, "   "))
            assertEquals(self, ChoreRotation.assigneeFor("dishes", week, self, self))
        }
    }

    @Test
    fun `a blank self id falls back to the partner`() {
        assertEquals(partner, ChoreRotation.assigneeFor("dishes", 3L, "", partner))
    }

    @Test
    fun `next assignee flips and keeps the pair`() {
        assertEquals(partner, ChoreRotation.nextAssignee(self, self, partner))
        assertEquals(self, ChoreRotation.nextAssignee(partner, self, partner))
        assertEquals(self, ChoreRotation.nextAssignee(self, self, null))
        assertEquals(self, ChoreRotation.nextAssignee(self, self, ""))
        assertEquals(self, ChoreRotation.nextAssignee("", self, partner))
    }

    @Test
    fun `is due when never completed`() {
        assertTrue(ChoreRotation.isDue(10L, null))
        assertTrue(ChoreRotation.isDue(0L, null))
    }

    @Test
    fun `a completion in the current week clears the due flag`() {
        assertFalse(ChoreRotation.isDue(10L, 10L))
        assertFalse(ChoreRotation.isDue(10L, 11L))
        assertTrue("a weekly chore is due again the next week", ChoreRotation.isDue(10L, 9L))
    }

    @Test
    fun `overdue counts whole weeks behind`() {
        assertFalse("never completed is due, not overdue", ChoreRotation.isOverdue(10L, null))
        assertFalse(ChoreRotation.isOverdue(10L, 10L))
        assertFalse("one week behind is the normal weekly rhythm", ChoreRotation.isOverdue(10L, 9L))
        assertTrue(ChoreRotation.isOverdue(10L, 8L))
        assertTrue(ChoreRotation.isOverdue(10L, 1L))
    }

    @Test
    fun `done this week and weeks since done`() {
        assertTrue(ChoreRotation.isDoneThisWeek(10L, 10L))
        assertFalse(ChoreRotation.isDoneThisWeek(10L, null))
        assertFalse(ChoreRotation.isDoneThisWeek(10L, 9L))
        assertNull(ChoreRotation.weeksSinceDone(10L, null))
        assertEquals(0L, ChoreRotation.weeksSinceDone(10L, 10L))
        assertEquals(0L, ChoreRotation.weeksSinceDone(10L, 12L))
        assertEquals(3L, ChoreRotation.weeksSinceDone(10L, 7L))
    }

    @Test
    fun `week index is stable inside a Monday based week`() {
        val monday = LocalDate.of(2026, 11, 30)
        val tuesday = LocalDate.of(2026, 12, 1)
        val sunday = LocalDate.of(2026, 12, 6)
        assertEquals(ChoreRotation.weekIndex(monday), ChoreRotation.weekIndex(tuesday))
        assertEquals(ChoreRotation.weekIndex(monday), ChoreRotation.weekIndex(sunday))
        assertEquals(DayOfWeek.MONDAY, ChoreRotation.weekStart(ChoreRotation.weekIndex(tuesday)).dayOfWeek)
        assertTrue(ChoreRotation.weekStart(ChoreRotation.weekIndex(tuesday)) <= tuesday)
    }

    @Test
    fun `week index advances by one every Monday`() {
        val week = ChoreRotation.weekIndex(LocalDate.of(2026, 11, 30))
        assertEquals(week + 1L, ChoreRotation.weekIndex(LocalDate.of(2026, 12, 7)))
        assertEquals(week + 1L, ChoreRotation.weekIndex(LocalDate.of(2026, 12, 9)))
        assertEquals(week + 2L, ChoreRotation.weekIndex(LocalDate.of(2026, 12, 14)))
    }

    @Test
    fun `week index is contiguous across a year boundary`() {
        val december = ChoreRotation.weekIndex(LocalDate.of(2026, 12, 28))
        val newYear = ChoreRotation.weekIndex(LocalDate.of(2027, 1, 4))
        assertEquals("the counter must not restart at week one", december + 1L, newYear)
        assertEquals(december, ChoreRotation.weekIndex(LocalDate.of(2026, 12, 31)))
        assertEquals(december, ChoreRotation.weekIndex(LocalDate.of(2027, 1, 1)))
        assertEquals(december, ChoreRotation.weekIndex(LocalDate.of(2027, 1, 3)))
    }

    @Test
    fun `week index from an instant matches its local date`() {
        val zone = ZoneId.of("UTC")
        val instant = Instant.parse("2026-12-01T10:00:00Z")
        val date = instant.atZone(zone).toLocalDate()
        assertEquals(ChoreRotation.weekIndex(date), ChoreRotation.weekIndex(instant.toEpochMilli(), zone))
    }
}
