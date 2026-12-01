// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ChatRules
import com.pairspace.app.domain.Days
import com.pairspace.app.domain.Geo
import com.pairspace.app.domain.GeofenceRules
import com.pairspace.app.domain.LocalPartnerBrain
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.domain.Paging
import com.pairspace.app.domain.Story
import com.pairspace.app.providers.WeatherLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * Edge cases the original 16-test [DomainRulesTest] left unasserted (audit D-16, D-17,
 * D-20, D-29, D-30 plus the selected [GeofenceRules] and the pluralisation helpers).
 */
class DomainEdgeTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun message(
        id: String,
        sender: String,
        at: Long,
        text: String = "hi",
        readAt: Long? = null,
        kind: MessageKind = MessageKind.TEXT,
        state: MessageState = MessageState.SENT,
    ) = Message(
        id = id,
        threadId = "t",
        senderId = sender,
        text = text,
        createdAt = at,
        readAt = readAt,
        kind = kind,
        state = state,
    )

    // ------------------------------------------------------------------ days

    @Test
    fun `days together spans a leap day`() {
        assertEquals(2L, Days.together(LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 1)))
        assertEquals(1L, Days.together(LocalDate.of(2024, 2, 29), LocalDate.of(2024, 2, 29)))
        // 2024-02-10 -> 2025-02-10 is one calendar year including 29 Feb = 367 days.
        assertEquals(367L, Days.together(LocalDate.of(2024, 2, 10), LocalDate.of(2025, 2, 10)))
    }

    @Test
    fun `next anniversary on a leap day in a leap year keeps 29 February`() {
        assertEquals(
            LocalDate.of(2028, 2, 29),
            Days.nextAnniversary(LocalDate.of(2024, 2, 29), LocalDate.of(2028, 1, 1)),
        )
    }

    @Test
    fun `next anniversary on the day itself is today`() {
        assertEquals(
            LocalDate.of(2026, 5, 20),
            Days.nextAnniversary(LocalDate.of(2020, 5, 20), LocalDate.of(2026, 5, 20)),
        )
    }

    @Test
    fun `next anniversary after 29 February in a leap year clamps to 28 February`() {
        assertEquals(
            LocalDate.of(2029, 2, 28),
            Days.nextAnniversary(LocalDate.of(2024, 2, 29), LocalDate.of(2028, 3, 1)),
        )
    }

    @Test
    fun `days until next anniversary counts from today`() {
        assertEquals(0L, Days.daysUntilNextAnniversary(LocalDate.of(2020, 5, 20), LocalDate.of(2026, 5, 20)))
        assertEquals(1L, Days.daysUntilNextAnniversary(LocalDate.of(2020, 5, 20), LocalDate.of(2026, 5, 19)))
        // The day after the anniversary rolls forward to next year: 2026-05-21 -> 2027-05-20.
        assertEquals(364L, Days.daysUntilNextAnniversary(LocalDate.of(2020, 5, 20), LocalDate.of(2026, 5, 21)))
    }

    @Test
    fun `format since prints a non padded day`() {
        assertEquals("10 Feb 2024", Days.formatSince(LocalDate.of(2024, 2, 10)))
        assertEquals("1 Jan 2026", Days.formatSince(LocalDate.of(2026, 1, 1)))
        assertEquals("31 May 2026", Days.formatSince(LocalDate.of(2026, 5, 31)))
    }

    @Test
    fun `day count label is singular for one day only`() {
        assertEquals("1 day together", Days.dayCountLabel(1L))
        assertEquals("2 days together", Days.dayCountLabel(2L))
        assertEquals("100 days together", Days.dayCountLabel(100L))
        assertEquals("0 days together", Days.dayCountLabel(0L))
        assertEquals("730 days together", Days.dayCountLabel(730L))
    }

    @Test
    fun `milestone label is singular for one day only`() {
        assertEquals("1 day to 100", Days.milestoneLabel(1L, 100L))
        assertEquals("3 days to 200", Days.milestoneLabel(3L, 200L))
        assertEquals("0 days to 365", Days.milestoneLabel(0L, 365L))
        assertEquals("12 days to 1000", Days.milestoneLabel(12L, 1000L))
    }

    @Test
    fun `next milestone covers every documented threshold`() {
        assertEquals(100L, Days.nextMilestone(-5))
        assertEquals(100L, Days.nextMilestone(0))
        assertEquals(100L, Days.nextMilestone(99))
        assertEquals(200L, Days.nextMilestone(100))
        assertEquals(730L, Days.nextMilestone(729))
        assertEquals(1000L, Days.nextMilestone(730))
        assertEquals(1460L, Days.nextMilestone(1000))
        assertEquals(2555L, Days.nextMilestone(1825))
        assertEquals(3650L, Days.nextMilestone(2555))
        assertEquals(7300L, Days.nextMilestone(3651))
        assertEquals(10950L, Days.nextMilestone(7301))
    }

    // ------------------------------------------------------------------- geo

    @Test
    fun `format distance rejects invalid input`() {
        assertEquals("—", Geo.formatDistance(Double.NaN))
        assertEquals("—", Geo.formatDistance(-1.0))
        assertEquals("—", Geo.formatDistance(-0.001))
        assertEquals("0 m", Geo.formatDistance(0.0))
    }

    @Test
    fun `format distance unit switch boundary is pinned`() {
        assertEquals("999 m", Geo.formatDistance(999.4))
        // 999.5 rounds to 1000 before the unit switch: pinned current rule (audit D-16).
        assertEquals("1000 m", Geo.formatDistance(999.5))
        assertEquals("1.0 km", Geo.formatDistance(1_000.0))
        assertEquals("1.5 km", Geo.formatDistance(1_500.0))
        assertEquals("9.9 km", Geo.formatDistance(9_949.0))
        assertEquals("10.0 km", Geo.formatDistance(9_999.4))
        assertEquals("10 km", Geo.formatDistance(10_000.0))
        assertEquals("15 km", Geo.formatDistance(15_000.0))
    }

    @Test
    fun `format distance infinity is pinned to the documented overflow`() {
        // Kept as a pin for audit D-16: +Infinity becomes Int.MAX_VALUE km. If the rule is
        // changed to "—", update this assertion and the audit note.
        assertEquals("2147483647 km", Geo.formatDistance(Double.POSITIVE_INFINITY))
    }

    @Test
    fun `clamp latitude passes ranges through and clamps the extremes`() {
        assertEquals(45.0, Geo.clampLatitude(45.0), 0.0)
        assertEquals(-85.0, Geo.clampLatitude(-90.0), 0.0)
        assertEquals(85.0, Geo.clampLatitude(90.0), 0.0)
        assertEquals(85.0, Geo.clampLatitude(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(-85.0, Geo.clampLatitude(Double.NEGATIVE_INFINITY), 0.0)
    }

    @Test
    fun `clamp latitude nan is a known defect and must not silently become a coordinate`() {
        // Audit D-17: coerceIn passes NaN through. Pin the current behaviour and assert the
        // value is at least detectable, so a real fix (returning 0.0) fails loudly here.
        val clamped = Geo.clampLatitude(Double.NaN)
        assertTrue("clampLatitude(NaN) unexpectedly produced $clamped", clamped.isNaN())
    }

    @Test
    fun `clamp longitude handles bounds and nan`() {
        assertEquals(180.0, Geo.clampLongitude(300.0), 0.0)
        assertEquals(180.0, Geo.clampLongitude(180.0), 0.0)
        assertEquals(-90.0, Geo.clampLongitude(-90.0), 0.0)
        assertTrue(Geo.clampLongitude(Double.NaN).isNaN())
    }

    @Test
    fun `geofence handles zero negative and nan distances`() {
        assertTrue(Geo.isInside(0.0, 0))
        assertFalse(Geo.isInside(0.1, 0))
        assertFalse(Geo.isInside(1.0, -1))
        assertFalse(Geo.isInside(Double.NaN, 200))
    }

    @Test
    fun `distance is symmetric and finite at the poles`() {
        val a = Geo.distanceMeters(48.8566, 2.3522, 51.5074, -0.1278)
        val b = Geo.distanceMeters(51.5074, -0.1278, 48.8566, 2.3522)
        assertTrue("asymmetry ${abs(a - b)}", abs(a - b) < 0.001)
        val poleToPole = Geo.distanceMeters(90.0, 0.0, -90.0, 0.0)
        assertTrue("pole to pole was $poleToPole", abs(poleToPole - 20_015_114.0) < 2_000.0)
    }

    // -------------------------------------------------------- geofence decision

    @Test
    fun `geofence alert inside the radius`() {
        assertTrue(GeofenceRules.shouldAlert(1.0, 1.0, 200, 1.0, 1.0))
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, 200, 1.01, 1.0))
    }

    @Test
    fun `geofence alert is suppressed once per day`() {
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, 200, 1.0, 1.0, alreadyAlertedToday = true))
        assertTrue(GeofenceRules.shouldAlert(1.0, 1.0, 200, 1.0, 1.0, alreadyAlertedToday = false))
    }

    @Test
    fun `geofence alert ignores invalid radius and coordinates`() {
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, 0, 1.0, 1.0))
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, -5, 1.0, 1.0))
        assertFalse(GeofenceRules.shouldAlert(120.0, 1.0, 200, 1.0, 1.0))
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, 200, Double.NaN, 1.0))
        assertFalse(GeofenceRules.shouldAlert(1.0, 1.0, 200, 1.0, Double.POSITIVE_INFINITY))
    }

    @Test
    fun `geofence alert includes the reported accuracy`() {
        // 0.0015 degrees of longitude at the equator is ~167 m.
        assertTrue(GeofenceRules.shouldAlert(0.0, 0.0, 200, 0.0, 0.0015))
        assertFalse(GeofenceRules.shouldAlert(0.0, 0.0, 200, 0.0, 0.0015, accuracyMeters = 50f))
    }

    // ------------------------------------------------------------------ chat

    @Test
    fun `can retry only failed messages`() {
        assertTrue(ChatRules.canRetry(message("1", "me", 1, state = MessageState.FAILED)))
        assertFalse(ChatRules.canRetry(message("2", "me", 1, state = MessageState.SENDING)))
        assertFalse(ChatRules.canRetry(message("3", "me", 1, state = MessageState.SENT)))
        assertFalse(ChatRules.canRetry(message("4", "me", 1, state = MessageState.READ)))
    }

    @Test
    fun `should mark read only inbound unread messages`() {
        assertTrue(ChatRules.shouldMarkRead(message("1", "them", 1, readAt = null), "me"))
        assertFalse(ChatRules.shouldMarkRead(message("2", "them", 1, readAt = 5), "me"))
        assertFalse(ChatRules.shouldMarkRead(message("3", "me", 1, readAt = null), "me"))
        assertFalse(ChatRules.shouldMarkRead(message("4", "me", 1, readAt = 5), "me"))
    }

    @Test
    fun `unread count excludes failed messages`() {
        val messages = listOf(
            message("1", "them", 1, state = MessageState.FAILED),
            message("2", "them", 2, state = MessageState.SENT),
            message("3", "them", 3, state = MessageState.READ, readAt = 9),
            message("4", "me", 4),
        )
        assertEquals(1, ChatRules.unreadCount(messages, "me"))
    }

    @Test
    fun `unread count is zero for empty and fully read lists`() {
        assertEquals(0, ChatRules.unreadCount(emptyList(), "me"))
        assertEquals(
            0,
            ChatRules.unreadCount(listOf(message("1", "them", 1, readAt = 2)), "me"),
        )
    }

    @Test
    fun `preview covers voice sticker and system kinds`() {
        assertEquals("Voice message", ChatRules.preview(message("1", "me", 1, kind = MessageKind.VOICE)))
        assertEquals("Sticker", ChatRules.preview(message("2", "me", 1, kind = MessageKind.STICKER)))
        assertEquals("You are connected", ChatRules.preview(message("3", "me", 1, text = "You are connected", kind = MessageKind.SYSTEM)))
    }

    @Test
    fun `group by day returns nothing for an empty list`() {
        assertTrue(ChatRules.groupByDay(emptyList()).isEmpty())
    }

    @Test
    fun `group by day returns one group for a single message`() {
        val at = LocalDate.of(2026, 11, 30).atTime(14, 32).atZone(zone).toInstant().toEpochMilli()
        val groups = ChatRules.groupByDay(listOf(message("1", "me", at)))
        assertEquals(1, groups.size)
        assertEquals(LocalDate.of(2026, 11, 30), groups[0].first)
        assertEquals(listOf("1"), groups[0].second.map { it.id })
    }

    @Test
    fun `group by day splits midnight without a DST sized gap`() {
        // Audit D-29: uses LocalDate.atTime (not +86_400_000L) so fall-back zones still pass.
        val dayOne = LocalDate.of(2026, 11, 30)
        val lateToday = dayOne.atTime(23, 59).atZone(zone).toInstant().toEpochMilli()
        val earlyTomorrow = dayOne.plusDays(1).atTime(0, 1).atZone(zone).toInstant().toEpochMilli()
        val groups = ChatRules.groupByDay(
            listOf(
                message("2", "me", earlyTomorrow),
                message("1", "me", lateToday),
            )
        )
        assertEquals(2, groups.size)
        assertEquals(dayOne, groups[0].first)
        assertEquals(dayOne.plusDays(1), groups[1].first)
        assertEquals("1", groups[0].second.single().id)
    }

    @Test
    fun `group by day sorts three out of order days`() {
        val base = LocalDate.of(2026, 11, 28)
        fun at(dayOffset: Long, hour: Int) =
            base.plusDays(dayOffset).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
        val groups = ChatRules.groupByDay(
            listOf(
                message("c", "me", at(2, 9)),
                message("a", "me", at(0, 9)),
                message("b", "me", at(1, 9)),
            )
        )
        assertEquals(listOf(base, base.plusDays(1), base.plusDays(2)), groups.map { it.first })
        assertEquals(listOf("a"), groups[0].second.map { it.id })
        assertEquals(listOf("c"), groups[2].second.map { it.id })
    }

    // ---------------------------------------------------------------- paging

    @Test
    fun `paging clamps negative page and zero page size`() {
        assertEquals(0, Paging.pageStart(-3, 20))
        assertEquals(2, Paging.pageStart(2, 0))
        assertEquals(0, Paging.pageStart(0, -5))
        assertEquals(1, Paging.pageStart(1, 1))
    }

    @Test
    fun `page count boundaries`() {
        assertEquals(0, Paging.pageCount(0, 20))
        assertEquals(0, Paging.pageCount(-5, 20))
        assertEquals(1, Paging.pageCount(1, 20))
        assertEquals(2, Paging.pageCount(40, 20))
        assertEquals(3, Paging.pageCount(41, 20))
    }

    @Test
    fun `has more exact boundary`() {
        assertFalse(Paging.hasMore(40, 1, 20))
        assertTrue(Paging.hasMore(41, 1, 20))
        assertFalse(Paging.hasMore(0, 0, 20))
        assertTrue(Paging.hasMore(21, 0, 20))
    }

    // ------------------------------------------------------- partner simulation

    @Test
    fun `partner brain greetings`() {
        assertEquals("Hey you.", LocalPartnerBrain.reply("Hello", "Ari"))
        assertEquals("Hey you.", LocalPartnerBrain.reply("hi", "Ari"))
        assertEquals("Hey you.", LocalPartnerBrain.reply("hey there", "Ari"))
    }

    @Test
    fun `partner brain good night variants`() {
        assertEquals("Sleep well. I'll be right here.", LocalPartnerBrain.reply("Good night", "Ari"))
        assertEquals("Sleep well. I'll be right here.", LocalPartnerBrain.reply("goodnight", "Ari"))
        assertEquals("Sleep well. I'll be right here.", LocalPartnerBrain.reply("GOOD NIGHT", "Ari"))
    }

    @Test
    fun `partner brain handles morning where food and tired`() {
        assertEquals("Morning. Did you sleep okay?", LocalPartnerBrain.reply("Morning", "Ari"))
        assertEquals("Somewhere close. Check the map?", LocalPartnerBrain.reply("Where are you?", "Ari"))
        assertEquals("Have you eaten? Tell me later.", LocalPartnerBrain.reply("Have you eaten?", "Ari"))
        assertEquals(
            "That sounds heavy. Want to talk it through?",
            LocalPartnerBrain.reply("I'm tired", "Ari"),
        )
    }

    @Test
    fun `partner brain fallback and keyword priority`() {
        assertEquals("Tell me more.", LocalPartnerBrain.reply("Tell me a story", "Ari"))
        // "miss" wins over "love" by rule order.
        assertEquals("I miss you too. Come here.", LocalPartnerBrain.reply("I miss you and love you", "Ari"))
    }

    @Test
    fun `partner opening line names the partner`() {
        assertEquals("Ari is connected. Say hello.", LocalPartnerBrain.openingLine("Ari"))
    }

    // ----------------------------------------------------- weather + stories

    @Test
    fun `weather labels map known qweather codes`() {
        assertEquals("Clear", WeatherLabels.forCode(100))
        assertEquals("Partly cloudy", WeatherLabels.forCode(101))
        assertEquals("Partly cloudy", WeatherLabels.forCode(103))
        assertEquals("Overcast", WeatherLabels.forCode(104))
        assertEquals("Clear night", WeatherLabels.forCode(150))
        assertEquals("Showers", WeatherLabels.forCode(300))
        assertEquals("Rain", WeatherLabels.forCode(305))
        assertEquals("Rain", WeatherLabels.forCode(399))
        assertEquals("Snow", WeatherLabels.forCode(410))
        assertEquals("Sleet", WeatherLabels.forCode(457))
        assertEquals("Fog and haze", WeatherLabels.forCode(500))
        assertEquals("Cloudy", WeatherLabels.forCode(800))
        assertEquals("Hot", WeatherLabels.forCode(900))
        assertEquals("Cold", WeatherLabels.forCode(901))
        assertEquals("Unknown", WeatherLabels.forCode(999))
    }

    @Test
    fun `weather labels fall back for unknown codes`() {
        assertEquals("Weather", WeatherLabels.forCode(1234))
        assertEquals("Weather", WeatherLabels.forCode(0))
        assertEquals("Weather", WeatherLabels.forCode(-1))
    }

    @Test
    fun `story is active strictly before expiry`() {
        val story = Story(id = "s", text = "t", authorId = "u", expiresAt = 1_000L)
        assertTrue(story.isActive(999L))
        assertFalse("expiresAt == now must be inactive", story.isActive(1_000L))
        assertFalse(story.isActive(1_001L))
    }

    @Test
    fun `story with zero expiry is already inactive`() {
        val story = Story(id = "s", text = "t", authorId = "u")
        assertFalse(story.isActive(0L))
    }
}



