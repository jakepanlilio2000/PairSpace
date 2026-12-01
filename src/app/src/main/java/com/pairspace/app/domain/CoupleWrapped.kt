// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Couple Wrapped: the pure period/statistics engine and card model
 * (`docs/design/H_WIDGET_WRAPPED.md` §4.2–§4.6).
 *
 * Everything user-visible is decided here so it can be unit-tested:
 * - periods come from [LocalDate]/[YearMonth] arithmetic, so leap years and year-to-date are exact;
 * - empty and single-month data always yield a complete, renderable result (never a null card);
 * - top moods/activities are deterministic (count desc, then label asc) and capped at three;
 * - money is grouped per ISO currency and formatted through `ExpenseSplit.formatMinor`, which
 *   derives the fraction digits from the currency (JPY has 0, BHD has 3 — never a hardcoded /100);
 * - chores map to the Monday-based week index they persist.
 */
enum class WrappedPeriodKind { MONTH, YEAR }

/** One closed local-date range; both ends are inside the period. */
data class WrappedPeriod(val kind: WrappedPeriodKind, val start: LocalDate, val endInclusive: LocalDate) {
    init {
        require(!endInclusive.isBefore(start)) { "a period cannot end before it starts" }
    }

    val days: Int get() = (endInclusive.toEpochDay() - start.toEpochDay()).toInt() + 1

    val key: String get() = when (kind) {
        WrappedPeriodKind.MONTH -> String.format(Locale.ROOT, "%04d-%02d", start.year, start.monthValue)
        WrappedPeriodKind.YEAR -> String.format(Locale.ROOT, "%04d", start.year)
    }
}

/** One source row the engine needs, already date-bucketed by the caller's zone. */
data class WrappedPoint(val latitude: Double, val longitude: Double, val atMs: Long)

data class WrappedExpense(val currency: String, val amountMinor: Long, val date: LocalDate)

data class WrappedSources(
    val anniversary: LocalDate? = null,
    val checkInDays: Set<LocalDate> = emptySet(),
    val places: List<String> = emptyList(),
    val points: List<WrappedPoint> = emptyList(),
    val memoryDays: List<LocalDate> = emptyList(),
    val storyDays: List<LocalDate> = emptyList(),
    val moods: List<String> = emptyList(),
    val activities: List<String> = emptyList(),
    val expenses: List<WrappedExpense> = emptyList(),
    val choreWeeksDone: List<Long> = emptyList(),
    val songDays: List<LocalDate> = emptyList(),
    val capsuleOpenedDays: List<LocalDate> = emptyList(),
    val albumPhotoDays: List<LocalDate> = emptyList(),
)

data class WrappedTag(val label: String, val count: Int)

data class WrappedMoney(val currency: String, val totalMinor: Long, val entries: Int)

data class WrappedStats(
    val period: WrappedPeriod,
    val daysTogether: Long?,
    val daysInPeriod: Int,
    val checkInDays: Int,
    val longestCheckInStreak: Int,
    val finalCheckInStreak: Int,
    val placesCount: Int,
    val maxDistanceMeters: Double,
    val memoriesCount: Int,
    val storiesCount: Int,
    val topMoods: List<WrappedTag>,
    val topActivities: List<WrappedTag>,
    val money: List<WrappedMoney>,
    val choresCompleted: Int,
    val songsCount: Int,
    val capsulesOpened: Int,
    val albumPhotos: Int,
    val sparse: Boolean,
) {
    /** Every counter is zero and there is no anniversary. */
    val isEmpty: Boolean
        get() = daysTogether == null && checkInDays == 0 && placesCount == 0 &&
            memoriesCount == 0 && storiesCount == 0 && topMoods.isEmpty() &&
            topActivities.isEmpty() && money.isEmpty() && choresCompleted == 0 &&
            songsCount == 0 && capsulesOpened == 0 && albumPhotos == 0 && maxDistanceMeters <= 0.0

    val isSparse: Boolean get() = sparse
}

object CoupleWrapped {

    const val TOP_TAGS: Int = 3
    const val MIN_DAYS_WITH_DATA: Int = 7
    const val MIN_MONTH_FOR_YEAR_CARD: Int = 1
    const val MAX_POINTS: Int = 5_000
    const val MAX_TAG_LABEL: Int = 16
    const val TIE_BREAK_ORDER: String = "label"

    // --------------------------------------------------------------------- periods

    fun monthOf(date: LocalDate): WrappedPeriod {
        val month = YearMonth.of(date.year, date.monthValue)
        return WrappedPeriod(WrappedPeriodKind.MONTH, month.atDay(1), month.atEndOfMonth())
    }

    fun monthOf(year: Int, month: Int): WrappedPeriod {
        val ym = YearMonth.of(year, month)
        return WrappedPeriod(WrappedPeriodKind.MONTH, ym.atDay(1), ym.atEndOfMonth())
    }

    fun yearOf(date: LocalDate): WrappedPeriod =
        WrappedPeriod(WrappedPeriodKind.YEAR, LocalDate.of(date.year, 1, 1), LocalDate.of(date.year, 12, 31))

    fun yearToDate(today: LocalDate): WrappedPeriod =
        WrappedPeriod(WrappedPeriodKind.YEAR, LocalDate.of(today.year, 1, 1), today)

    fun previousMonth(today: LocalDate): WrappedPeriod = monthOf(today.minusMonths(1))

    fun previousYear(today: LocalDate): WrappedPeriod = yearOf(today.minusYears(1))

    fun contains(period: WrappedPeriod, date: LocalDate): Boolean =
        !date.isBefore(period.start) && !date.isAfter(period.endInclusive)

    /** The period with its end capped at [today]; null when the whole period is in the future. */
    fun clampToToday(period: WrappedPeriod, today: LocalDate): WrappedPeriod? {
        if (period.start.isAfter(today)) return null
        if (!period.endInclusive.isAfter(today)) return period
        return period.copy(endInclusive = today)
    }

    /** Adapter kept for call sites that only know the month: computes the clamped month period. */
    fun forMonth(year: Int, month: Int, sources: WrappedSources, today: LocalDate): WrappedStats =
        compute(clampToToday(monthOf(year, month), today) ?: monthOf(year, month), sources)

    /** Adapter kept for call sites that only know the year: computes the year-to-date period. */
    fun forYear(year: Int, sources: WrappedSources, today: LocalDate): WrappedStats {
        val period = clampToToday(yearOf(LocalDate.of(year, 1, 1)), today) ?: yearOf(LocalDate.of(year, 1, 1))
        return compute(period, sources)
    }

    // ----------------------------------------------------------------- aggregation

    fun compute(period: WrappedPeriod, sources: WrappedSources): WrappedStats {
        val inPeriod = { date: LocalDate -> contains(period, date) }
        val checkInDays = sources.checkInDays.count { inPeriod(it) }
        val (longest, finalStreak) = streaks(sources.checkInDays, period)
        val daysTogether = sources.anniversary?.let { anniversary ->
            if (anniversary.isAfter(period.endInclusive)) null
            else (period.endInclusive.toEpochDay() - anniversary.toEpochDay() + 1).coerceAtLeast(1)
        }
        val moods = sources.moods.map { moodLabel(it) }
        val activities = sources.activities.map { activityLabel(it) }
        val recordedDays = buildSet {
            addAll(sources.checkInDays.filter { inPeriod(it) })
            addAll(sources.memoryDays.filter { inPeriod(it) })
            addAll(sources.storyDays.filter { inPeriod(it) })
            addAll(sources.songDays.filter { inPeriod(it) })
            addAll(sources.capsuleOpenedDays.filter { inPeriod(it) })
            addAll(sources.albumPhotoDays.filter { inPeriod(it) })
        }
        val firstWeek = ChoreRotation.weekIndex(period.start)
        val lastWeek = ChoreRotation.weekIndex(period.endInclusive)
        return WrappedStats(
            period = period,
            daysTogether = daysTogether,
            daysInPeriod = period.days,
            checkInDays = checkInDays,
            longestCheckInStreak = longest,
            finalCheckInStreak = finalStreak,
            placesCount = sources.places.map { it.trim() }.filter { it.isNotEmpty() }.distinct().size,
            maxDistanceMeters = maxDistanceMeters(sources.points, period),
            memoriesCount = sources.memoryDays.count { inPeriod(it) },
            storiesCount = sources.storyDays.count { inPeriod(it) },
            topMoods = topTags(moods),
            topActivities = topTags(activities),
            money = moneyTotals(sources.expenses, period),
            choresCompleted = sources.choreWeeksDone.count { it in firstWeek..lastWeek },
            songsCount = sources.songDays.count { inPeriod(it) },
            capsulesOpened = sources.capsuleOpenedDays.count { inPeriod(it) },
            albumPhotos = sources.albumPhotoDays.count { inPeriod(it) },
            sparse = recordedDays.size < MIN_DAYS_WITH_DATA,
        )
    }

    /** Longest run and trailing run of check-in days inside [period]. */
    fun streaks(days: Set<LocalDate>, period: WrappedPeriod): Pair<Int, Int> {
        var longest = 0
        var current = 0
        var cursor = period.start
        while (!cursor.isAfter(period.endInclusive)) {
            if (cursor in days) {
                current++
                if (current > longest) longest = current
            } else {
                current = 0
            }
            cursor = cursor.plusDays(1)
        }
        var trailing = 0
        var back = period.endInclusive
        while (!back.isBefore(period.start) && back in days) {
            trailing++
            back = back.minusDays(1)
        }
        return longest to trailing
    }

    /** Deterministic top tags: count descending, then label ascending (Locale.ROOT). */
    fun topTags(values: List<String>, limit: Int = TOP_TAGS): List<WrappedTag> =
        values.map { it.trim() }
            .filter { it.isNotEmpty() }
            .groupingBy { it.take(MAX_TAG_LABEL) }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.lowercase(Locale.ROOT) })
            .take(limit.coerceAtLeast(0))
            .map { WrappedTag(it.key, it.value) }

    /** Greatest distance from the period's first fix (0.0 below two fixes; finite by construction). */
    fun maxDistanceMeters(points: List<WrappedPoint>, period: WrappedPeriod): Double {
        val fixes = points
            .asSequence()
            .filter { it.atMs >= 0 }
            .filter { it.latitude.isFinite() && it.longitude.isFinite() }
            .filter { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
            .filter { CoupleWrapped.contains(period, it.dateOf()) }
            .sortedBy { it.atMs }
            .take(MAX_POINTS)
            .toList()
        if (fixes.size < 2) return 0.0
        val first = fixes.first()
        var farthest = 0.0
        for (point in fixes.drop(1)) {
            val distance = Geo.distanceMeters(first.latitude, first.longitude, point.latitude, point.longitude)
            if (distance.isFinite() && distance > farthest) farthest = distance
        }
        return farthest
    }

    private fun WrappedPoint.dateOf(): LocalDate =
        java.time.Instant.ofEpochMilli(atMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()

    /** Per-currency totals, sorted by currency code; sums saturate instead of wrapping. */
    fun moneyTotals(expenses: List<WrappedExpense>, period: WrappedPeriod): List<WrappedMoney> {
        val grouped = LinkedHashMap<String, Pair<Long, Int>>()
        for (expense in expenses) {
            if (!contains(period, expense.date)) continue
            val currency = normalizeCurrency(expense.currency)
            val current = grouped[currency] ?: (0L to 0)
            grouped[currency] = saturatingAdd(current.first, expense.amountMinor.coerceAtLeast(0L)) to (current.second + 1)
        }
        return grouped.entries.sortedBy { it.key }.map { WrappedMoney(it.key, it.value.first, it.value.second) }
    }

    fun normalizeCurrency(raw: String): String {
        val upper = raw.trim().uppercase(Locale.ROOT)
        return if (upper.matches(Regex("[A-Z]{3}"))) upper else "USD"
    }

    fun moodLabel(raw: String): String {
        val clean = raw.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return "Shared"
        return when (clean) {
            "love", "happy", "good", "great", "calm" -> clean.replaceFirstChar { it.uppercase(Locale.ROOT) }
            "tired", "sad", "stressed", "busy", "sick" -> clean.replaceFirstChar { it.uppercase(Locale.ROOT) }
            else -> "Shared"
        }
    }

    fun activityLabel(raw: String): String {
        val kind = runCatching { ActivityKind.valueOf(raw.trim().uppercase(Locale.ROOT)) }.getOrNull()
            ?: return "Unknown"
        return ActivityLabel.label(kind)
    }

    fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        if (((a xor sum) and (b xor sum)) < 0) return if (a > 0) Long.MAX_VALUE else Long.MIN_VALUE
        return sum
    }

    /** Locale-correct month/year label for the screen and poster. */
    fun periodLabel(period: WrappedPeriod, locale: Locale): String {
        val formatter = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
        val isYearToDate = period.kind == WrappedPeriodKind.YEAR && period.endInclusive.monthValue != 12
        return if (period.kind == WrappedPeriodKind.MONTH) {
            period.start.format(formatter)
        } else if (isYearToDate) {
            "${period.start.year} so far"
        } else {
            period.start.year.toString()
        }
    }

    /** "0 m", "850 m", "12.4 km" — never negative, NaN or 1970. */
    fun formatDistance(meters: Double): String {
        if (!meters.isFinite() || meters <= 0.0) return "0 m"
        return if (meters < 1_000.0) "${meters.toLong()} m" else String.format(Locale.ROOT, "%.1f km", meters / 1_000.0)
    }
}

// --------------------------------------------------------------------------- cards

enum class WrappedCardKind { COVER, STATS, PLACES, MOMENTS, MONEY }

/** Already-localised strings, so card construction stays pure and JVM-testable. */
data class WrappedStrings(
    val title: String,
    val periodLabel: String,
    val daysTogetherLabel: String,
    val statLabels: Map<String, String>,
    val placesTitle: String,
    val momentsTitle: String,
    val moneyTitle: String,
    val sparseNote: String,
    val footer: String,
)

data class WrappedCard(
    val kind: WrappedCardKind,
    val title: String,
    val stats: List<Pair<String, String>>,
    val tags: List<String>,
    val lines: List<String>,
)

object CoupleWrappedCards {

    /** Fixed order COVER, STATS, PLACES, MOMENTS, MONEY; a zero card is omitted except COVER. */
    fun cards(stats: WrappedStats, strings: WrappedStrings): List<WrappedCard> {
        val cover = WrappedCard(
            kind = WrappedCardKind.COVER,
            title = strings.title,
            stats = listOf(strings.periodLabel to strings.daysTogetherLabel),
            tags = emptyList(),
            lines = if (stats.isEmpty) listOf(strings.sparseNote) else emptyList(),
        )
        val cards = mutableListOf(cover)
        val statsCard = WrappedCard(
            kind = WrappedCardKind.STATS,
            title = strings.statLabels["title"] ?: "Together",
            stats = listOfNotNull(
                label(strings, "checkins", stats.checkInDays, "check-ins"),
                label(strings, "places", stats.placesCount, "places"),
                label(strings, "memories", stats.memoriesCount, "memories"),
                label(strings, "stories", stats.storiesCount, "stories"),
            ),
            tags = stats.topMoods.map { "${it.label} · ${it.count}" }.take(3),
            lines = if (stats.isSparse) listOf(strings.sparseNote) else emptyList(),
        )
        // A panel whose values are all zero is omitted; the cover always stays.
        if (statsCard.stats.isNotEmpty() || statsCard.tags.isNotEmpty()) cards.add(statsCard)
        if (stats.placesCount > 0 || stats.maxDistanceMeters > 0.0) {
            cards.add(
                WrappedCard(
                    kind = WrappedCardKind.PLACES,
                    title = strings.placesTitle,
                    stats = listOfNotNull(
                        label(strings, "places", stats.placesCount, "places"),
                        "distance" to CoupleWrapped.formatDistance(stats.maxDistanceMeters),
                    ),
                    tags = stats.topActivities.map { "${it.label} · ${it.count}" }.take(3),
                    lines = emptyList(),
                ),
            )
        }
        if (stats.memoriesCount + stats.storiesCount + stats.albumPhotos + stats.capsulesOpened > 0) {
            cards.add(
                WrappedCard(
                    kind = WrappedCardKind.MOMENTS,
                    title = strings.momentsTitle,
                    stats = listOfNotNull(
                        label(strings, "memories", stats.memoriesCount, "memories"),
                        label(strings, "stories", stats.storiesCount, "stories"),
                        label(strings, "photos", stats.albumPhotos, "photos"),
                        label(strings, "capsules", stats.capsulesOpened, "capsules"),
                        label(strings, "songs", stats.songsCount, "songs"),
                    ),
                    tags = emptyList(),
                    lines = emptyList(),
                ),
            )
        }
        if (stats.money.isNotEmpty() || stats.choresCompleted > 0) {
            cards.add(
                WrappedCard(
                    kind = WrappedCardKind.MONEY,
                    title = strings.moneyTitle,
                    stats = stats.money.map { it.currency to ExpenseSplit.formatMinor(it.totalMinor, it.currency) },
                    tags = emptyList(),
                    lines = if (stats.choresCompleted > 0) {
                        listOf("${stats.choresCompleted} ${if (stats.choresCompleted == 1) "chore" else "chores"} done")
                    } else {
                        emptyList()
                    },
                ),
            )
        }
        return cards
    }

    private fun label(strings: WrappedStrings, key: String, value: Int, fallback: String): Pair<String, String>? {
        if (value <= 0) return null
        return (strings.statLabels[key] ?: fallback) to value.toString()
    }
}
