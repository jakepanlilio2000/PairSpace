// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ChatRules
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.Geo
import com.pairspace.app.domain.LocalPartnerBrain
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.Paging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.abs

class DomainRulesTest {

    // ------------------------------------------------------------------- days

    @Test
    fun `days together counts the anniversary as day one`() {
        val anniversary = LocalDate.of(2024, 2, 10)
        assertEquals(1L, Days.together(anniversary, anniversary))
        assertEquals(2L, Days.together(anniversary, anniversary.plusDays(1)))
        assertEquals(367L, Days.together(anniversary, anniversary.plusDays(366)))
    }

    @Test
    fun `days together is zero for a future anniversary`() {
        assertEquals(0L, Days.together(LocalDate.of(2030, 1, 1), LocalDate.of(2026, 1, 1)))
    }

    @Test
    fun `next anniversary rolls to next year after the date passes`() {
        val anniversary = LocalDate.of(2020, 5, 20)
        val today = LocalDate.of(2026, 5, 21)
        assertEquals(LocalDate.of(2027, 5, 20), Days.nextAnniversary(anniversary, today))
    }

    @Test
    fun `next anniversary handles leap day in a non-leap year`() {
        val anniversary = LocalDate.of(2024, 2, 29)
        val today = LocalDate.of(2026, 1, 1)
        assertEquals(LocalDate.of(2026, 2, 28), Days.nextAnniversary(anniversary, today))
    }

    @Test
    fun `milestones advance to the next threshold`() {
        assertEquals(100L, Days.nextMilestone(1))
        assertEquals(200L, Days.nextMilestone(100))
        assertEquals(500L, Days.nextMilestone(365))
        assertEquals(3650L, Days.nextMilestone(2555))
        assertEquals(7300L, Days.nextMilestone(3650))
    }

    // -------------------------------------------------------------------- geo

    @Test
    fun `distance between Paris and London is about 343 km`() {
        val distance = Geo.distanceMeters(48.8566, 2.3522, 51.5074, -0.1278)
        assertTrue("was $distance", abs(distance - 343_500.0) < 2_000.0)
    }

    @Test
    fun `distance to the same point is zero`() {
        assertEquals(0.0, Geo.distanceMeters(10.0, 20.0, 10.0, 20.0), 0.0001)
    }

    @Test
    fun `distance formatting switches units`() {
        assertEquals("350 m", Geo.formatDistance(350.4))
        assertEquals("1.5 km", Geo.formatDistance(1_500.0))
        assertEquals("12 km", Geo.formatDistance(12_400.0))
    }

    @Test
    fun `geofence comparison includes the boundary`() {
        assertTrue(Geo.isInside(200.0, 200))
        assertFalse(Geo.isInside(200.1, 200))
    }

    @Test
    fun `coordinates are clamped to valid ranges`() {
        assertEquals(85.0, Geo.clampLatitude(120.0), 0.0001)
        assertEquals(-180.0, Geo.clampLongitude(-300.0), 0.0001)
    }

    // -------------------------------------------------------------- chat rules

    private fun message(
        id: String,
        sender: String,
        at: Long,
        text: String = "hi",
        readAt: Long? = null,
        kind: MessageKind = MessageKind.TEXT,
    ) = Message(id = id, threadId = "t", senderId = sender, text = text, createdAt = at, readAt = readAt, kind = kind)

    @Test
    fun `unread counts only messages from the other person`() {
        val messages = listOf(
            message("1", "me", 1),
            message("2", "them", 2),
            message("3", "them", 3, readAt = 5),
        )
        assertEquals(1, ChatRules.unreadCount(messages, "me"))
    }

    @Test
    fun `display order is stable by timestamp then id`() {
        val messages = listOf(message("b", "me", 10), message("a", "me", 10), message("c", "me", 5))
        assertEquals(listOf("c", "a", "b"), ChatRules.sortForDisplay(messages).map { it.id })
    }

    @Test
    fun `preview describes non-text kinds`() {
        assertEquals("Photo", ChatRules.preview(message("1", "me", 1, kind = MessageKind.PHOTO)))
        assertEquals("Shared a place", ChatRules.preview(message("2", "me", 1, kind = MessageKind.LOCATION)))
        assertEquals("hello", ChatRules.preview(message("3", "me", 1, text = "hello")))
    }

    @Test
    fun `grouping by day keeps chronological order`() {
        val today = LocalDate.now()
        val base = today.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val messages = listOf(
            message("2", "me", base + 86_400_000L),
            message("1", "me", base),
        )
        val groups = ChatRules.groupByDay(messages)
        assertEquals(2, groups.size)
        assertEquals(today, groups[0].first)
        assertEquals("1", groups[0].second.first().id)
    }

    // ------------------------------------------------------------------ paging

    @Test
    fun `paging reports page bounds correctly`() {
        assertEquals(0, Paging.pageStart(0, 20))
        assertEquals(40, Paging.pageStart(2, 20))
        assertEquals(3, Paging.pageCount(45, 20))
        assertTrue(Paging.hasMore(45, 0, 20))
        assertFalse(Paging.hasMore(45, 2, 20))
    }

    // -------------------------------------------------------- partner simulation

    @Test
    fun `local partner brain answers deterministically`() {
        assertEquals("I miss you too. Come here.", LocalPartnerBrain.reply("I miss you", "Ari"))
        assertEquals("Love you. Always.", LocalPartnerBrain.reply("love you", "Ari"))
        assertEquals("I'm here.", LocalPartnerBrain.reply("   ", "Ari"))
        assertEquals("Good question. What made you think of it?", LocalPartnerBrain.reply("Are you home?", "Ari"))
    }
}



