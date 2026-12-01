// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.CoupleWrapped
import com.pairspace.app.domain.CoupleWrappedCards
import com.pairspace.app.domain.WrappedCardKind
import com.pairspace.app.domain.WrappedExpense
import com.pairspace.app.domain.WrappedPoint
import com.pairspace.app.domain.WrappedSources
import com.pairspace.app.domain.WrappedStrings
import com.pairspace.app.domain.WrappedPeriodKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

/** Couple Wrapped period/statistics/card contract (`docs/design/H_WIDGET_WRAPPED.md` §4). */
class CoupleWrappedTest {

    private val today = LocalDate.of(2026, 3, 15)

    @Test
    fun `periods follow the calendar including leap years`() {
        assertEquals(29, CoupleWrapped.monthOf(LocalDate.of(2024, 2, 10)).days)
        assertEquals(28, CoupleWrapped.monthOf(LocalDate.of(2026, 2, 10)).days)
        assertEquals(30, CoupleWrapped.monthOf(LocalDate.of(2026, 4, 1)).days)
        assertEquals(31, CoupleWrapped.monthOf(2026, 5).days)
        assertEquals(366, CoupleWrapped.yearOf(LocalDate.of(2024, 6, 1)).days)
        assertEquals(365, CoupleWrapped.yearOf(LocalDate.of(2026, 6, 1)).days)
        assertEquals(WrappedPeriodKind.MONTH, CoupleWrapped.monthOf(today).kind)
        assertEquals("2026-03", CoupleWrapped.monthOf(today).key)
        assertEquals("2024", CoupleWrapped.yearOf(LocalDate.of(2024, 1, 1)).key)
    }

    @Test
    fun `year to date and previous periods roll over correctly`() {
        val ytd = CoupleWrapped.yearToDate(today)
        assertEquals(LocalDate.of(2026, 1, 1), ytd.start)
        assertEquals(today, ytd.endInclusive)
        assertEquals(74, ytd.days)
        val firstDay = CoupleWrapped.yearToDate(LocalDate.of(2026, 1, 1))
        assertEquals(1, firstDay.days)
        assertEquals("2025-12", CoupleWrapped.previousMonth(LocalDate.of(2026, 1, 15)).key)
        assertEquals("2025", CoupleWrapped.previousYear(LocalDate.of(2026, 3, 1)).key)
        assertTrue(CoupleWrapped.contains(ytd, today))
        assertTrue(!CoupleWrapped.contains(ytd, today.plusDays(1)))
    }

    @Test
    fun `clamping caps the period at today and refuses a future period`() {
        val march = CoupleWrapped.monthOf(today)
        assertEquals(today, CoupleWrapped.clampToToday(march, today)?.endInclusive)
        assertNull(CoupleWrapped.clampToToday(CoupleWrapped.monthOf(2026, 5), today))
        val past = CoupleWrapped.monthOf(2026, 2)
        assertEquals(past, CoupleWrapped.clampToToday(past, today))
        val year = CoupleWrapped.clampToToday(CoupleWrapped.yearOf(today), today)!!
        assertEquals(today, year.endInclusive)
    }

    @Test
    fun `an empty source produces a complete sensible summary`() {
        val period = CoupleWrapped.clampToToday(CoupleWrapped.monthOf(today), today)!!
        val stats = CoupleWrapped.compute(period, WrappedSources())
        assertTrue(stats.isEmpty)
        assertEquals(15, stats.daysInPeriod)
        assertNull("no anniversary is null, never zero", stats.daysTogether)
        assertEquals(0, stats.checkInDays)
        assertEquals(0, stats.longestCheckInStreak)
        assertEquals(0.0, stats.maxDistanceMeters, 0.0001)
        assertTrue(stats.topMoods.isEmpty())
        assertTrue(stats.money.isEmpty())
        assertTrue(stats.isSparse)
        val strings = strings()
        val cards = CoupleWrappedCards.cards(stats, strings)
        assertEquals(1, cards.size)
        assertEquals(WrappedCardKind.COVER, cards.single().kind)
    }

    @Test
    fun `full aggregation reads every source and is deterministic`() {
        val sources = WrappedSources(
            anniversary = LocalDate.of(2024, 3, 1),
            checkInDays = setOf(today, today.minusDays(1), today.minusDays(2), today.minusDays(10)),
            places = listOf("Home", "Home", "Park", " "),
            points = listOf(
                WrappedPoint(1.0, 1.0, ms(today)),
                WrappedPoint(1.0, 1.02, ms(today)),
                WrappedPoint(1.0, 1.01, ms(today)),
            ),
            memoryDays = listOf(today, today.minusDays(5)),
            storyDays = listOf(today),
            moods = listOf("love", "love", "tired", "unknown"),
            activities = listOf("WALKING", "WALKING", "STILL"),
            expenses = listOf(
                WrappedExpense("jpy", 1000, today),
                WrappedExpense("JPY", 500, today),
                WrappedExpense("BHD", 1500, today.minusDays(2)),
            ),
            choreWeeksDone = listOf(com.pairspace.app.domain.ChoreRotation.weekIndex(today)),
            songDays = listOf(today, today.minusDays(1)),
            capsuleOpenedDays = listOf(today),
            albumPhotoDays = listOf(today, today.minusDays(3)),
        )
        val period = CoupleWrapped.clampToToday(CoupleWrapped.monthOf(today), today)!!
        val stats = CoupleWrapped.compute(period, sources)
        assertNotNull(stats.daysTogether)
        assertEquals(15, stats.daysInPeriod)
        assertEquals(4, stats.checkInDays)
        assertEquals(3, stats.longestCheckInStreak)
        assertEquals(3, stats.finalCheckInStreak)
        assertEquals(2, stats.placesCount)
        assertTrue(stats.maxDistanceMeters > 0.0)
        assertEquals(2, stats.memoriesCount)
        assertEquals(1, stats.storiesCount)
        assertEquals("Love", stats.topMoods.first().label)
        assertEquals(2, stats.topMoods.first().count)
        assertEquals(2, stats.topActivities.first().count)
        assertEquals(listOf("BHD", "JPY"), stats.money.map { it.currency })
        val jpy = stats.money.first { it.currency == "JPY" }
        assertEquals(1_500L, jpy.totalMinor)
        assertEquals(2, jpy.entries)
        assertTrue(!com.pairspace.app.domain.ExpenseSplit.formatMinor(jpy.totalMinor, "JPY").contains("."))
        assertTrue(stats.choresCompleted >= 1)
        assertEquals(2, stats.songsCount)
        assertEquals(1, stats.capsulesOpened)
        assertEquals(2, stats.albumPhotos)
        // Determinism: same input, same output.
        assertEquals(stats, CoupleWrapped.compute(period, sources))
    }

    @Test
    fun `money keeps currency fraction digits instead of dividing by 100`() {
        // JPY has zero decimal digits: ¥1,000 is 1000 minor units, printed without a fraction.
        val yen = com.pairspace.app.domain.ExpenseSplit.formatMinor(1_000, "JPY")
        assertTrue("zero-decimal currency must not invent cents: $yen", !yen.contains("."))
        // BHD has three: 1,500 minor units is 1.500 BHD.
        assertTrue(com.pairspace.app.domain.ExpenseSplit.formatMinor(1_500, "BHD").contains(".500"))
        assertTrue(com.pairspace.app.domain.ExpenseSplit.formatMinor(1_234, "USD").contains(".34"))
        assertEquals(0, com.pairspace.app.domain.CurrencyCatalog.minorDigits("JPY"))
        assertEquals(3, com.pairspace.app.domain.CurrencyCatalog.minorDigits("BHD"))
        // A hardcoded /100 would print "10.00 JPY"; assert the real value is not that.
        assertTrue(!com.pairspace.app.domain.ExpenseSplit.formatMinor(1_000, "JPY").contains("10.00"))
    }

    @Test
    fun `top tags are deterministic on ties and capped`() {
        assertEquals(
            listOf("alpha", "beta"),
            CoupleWrapped.topTags(listOf("beta", "alpha", "beta", "alpha"), 2).map { it.label },
        )
        val tags = CoupleWrapped.topTags(listOf("z", "y", "x", "w"))
        assertEquals(3, tags.size)
        assertEquals(listOf("w", "x", "y"), tags.map { it.label })
        assertTrue(CoupleWrapped.topTags(emptyList()).isEmpty())
    }

    @Test
    fun `streaks are period scoped and stop at gaps`() {
        val period = CoupleWrapped.clampToToday(CoupleWrapped.monthOf(today), today)!!
        val days = setOf(today, today.minusDays(1), today.minusDays(2), today.minusDays(5))
        assertEquals(3 to 3, CoupleWrapped.streaks(days, period))
        assertEquals(0 to 0, CoupleWrapped.streaks(emptySet(), period))
        assertEquals(1 to 0, CoupleWrapped.streaks(setOf(today.minusDays(5)), period))
    }

    @Test
    fun `distance is zero below two fixes and skips invalid input`() {
        val period = CoupleWrapped.monthOf(today)
        assertEquals(0.0, CoupleWrapped.maxDistanceMeters(emptyList(), period), 0.0001)
        assertEquals(0.0, CoupleWrapped.maxDistanceMeters(listOf(WrappedPoint(1.0, 1.0, ms(today))), period), 0.0001)
        val withBad = listOf(
            WrappedPoint(Double.NaN, 1.0, ms(today)),
            WrappedPoint(1.0, 1.0, ms(today)),
            WrappedPoint(1.0, 1.0, ms(today)),
            WrappedPoint(1.0, 1.1, ms(today)),
        )
        assertTrue(CoupleWrapped.maxDistanceMeters(withBad, period) > 0.0)
        assertTrue(CoupleWrapped.maxDistanceMeters(withBad, period).isFinite())
        // A fix outside the period does not count.
        val outside = listOf(
            WrappedPoint(1.0, 1.0, ms(today)),
            WrappedPoint(1.0, 9.0, ms(today.plusMonths(2))),
        )
        assertEquals(0.0, CoupleWrapped.maxDistanceMeters(outside, period), 0.0001)
    }

    @Test
    fun `saturating add never wraps`() {
        assertEquals(3L, CoupleWrapped.saturatingAdd(1, 2))
        assertEquals(Long.MAX_VALUE, CoupleWrapped.saturatingAdd(Long.MAX_VALUE, 1))
        assertEquals(Long.MIN_VALUE, CoupleWrapped.saturatingAdd(Long.MIN_VALUE, -1))
    }

    @Test
    fun `cards keep a fixed order and omit empty panels except the cover`() {
        val sources = WrappedSources(
            anniversary = LocalDate.of(2026, 1, 1),
            checkInDays = setOf(today),
            places = listOf("Park"),
            memoryDays = listOf(today),
            storyDays = listOf(today),
            albumPhotoDays = listOf(today),
            expenses = listOf(WrappedExpense("USD", 500, today)),
            choreWeeksDone = listOf(1L),
        )
        val stats = CoupleWrapped.compute(CoupleWrapped.monthOf(today), sources)
        val cards = CoupleWrappedCards.cards(stats, strings())
        assertEquals(listOf(WrappedCardKind.COVER, WrappedCardKind.STATS, WrappedCardKind.PLACES, WrappedCardKind.MOMENTS, WrappedCardKind.MONEY), cards.map { it.kind })
        assertTrue(cards.all { it.title.isNotBlank() })
        assertTrue(cards.first { it.kind == WrappedCardKind.MONEY }.stats.any { it.first == "USD" })
        assertTrue(cards.first { it.kind == WrappedCardKind.COVER }.stats.isNotEmpty())
        assertEquals(Locale.ROOT, Locale.ROOT)
        assertEquals("2026-03", stats.period.key)
    }

    @Test
    fun `wrapped adapters produce the same stats as the period API`() {
        val sources = WrappedSources(checkInDays = setOf(today), places = listOf("Park"))
        val adapter = CoupleWrapped.forMonth(2026, 3, sources, today)
        val direct = CoupleWrapped.compute(CoupleWrapped.clampToToday(CoupleWrapped.monthOf(today), today)!!, sources)
        assertEquals(direct, adapter)
        val yearAdapter = CoupleWrapped.forYear(2026, sources, today)
        assertEquals(74, yearAdapter.daysInPeriod)
        assertEquals(LocalDate.of(2026, 1, 1), yearAdapter.period.start)
    }

    private fun strings(): WrappedStrings = WrappedStrings(
        title = "Your March",
        periodLabel = "March 2026",
        daysTogetherLabel = "12 days together",
        statLabels = mapOf(
            "title" to "Together",
            "checkins" to "check-ins",
            "places" to "places",
            "memories" to "memories",
            "stories" to "stories",
            "photos" to "photos",
            "capsules" to "capsules",
            "songs" to "songs",
        ),
        placesTitle = "Places",
        momentsTitle = "Moments",
        moneyTitle = "Shared costs",
        sparseNote = "A short history so far.",
        footer = "PairSpace",
    )

    private fun ms(date: LocalDate): Long =
        date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
}
