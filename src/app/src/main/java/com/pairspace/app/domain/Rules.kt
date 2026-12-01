// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import java.time.LocalDate
import java.time.MonthDay
import java.time.temporal.ChronoUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Day-count and anniversary arithmetic. Pure functions, unit-tested. */
object Days {
    /** Inclusive count: the anniversary day itself is "day 1". Future dates yield 0. */
    fun together(anniversary: LocalDate, today: LocalDate): Long {
        if (anniversary.isAfter(today)) return 0
        return ChronoUnit.DAYS.between(anniversary, today) + 1
    }

    /** Next occurrence of the anniversary (this year or next), Feb 29 handled. */
    fun nextAnniversary(anniversary: LocalDate, today: LocalDate): LocalDate {
        val monthDay = MonthDay.from(anniversary)
        fun clamped(year: Int): LocalDate {
            val month = monthDay.monthValue
            val day = if (month == 2 && monthDay.dayOfMonth == 29) {
                if (java.time.Year.isLeap(year.toLong())) 29 else 28
            } else {
                monthDay.dayOfMonth
            }
            return LocalDate.of(year, month, day)
        }
        val thisYear = clamped(today.year)
        return if (thisYear.isBefore(today)) clamped(today.year + 1) else thisYear
    }

    fun daysUntilNextAnniversary(anniversary: LocalDate, today: LocalDate): Long =
        ChronoUnit.DAYS.between(today, nextAnniversary(anniversary, today))

    fun nextMilestone(daysTogether: Long): Long {
        val milestones = longArrayOf(100, 200, 365, 500, 730, 1000, 1460, 1825, 2555, 3650)
        return milestones.firstOrNull { it > daysTogether } ?: ((daysTogether / 3650) + 1) * 3650
    }

    fun formatSince(anniversary: LocalDate): String =
        "${anniversary.dayOfMonth} ${anniversary.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${anniversary.year}"

    /** "1 day together" / "12 days together" — avoids the "1 days together" class of bug. */
    fun dayCountLabel(days: Long): String =
        if (days == 1L) "1 day together" else "$days days together"

    /** "1 day to 100" / "3 days to 200" — the milestone-countdown sibling of [dayCountLabel]. */
    fun milestoneLabel(daysUntil: Long, milestone: Long): String =
        if (daysUntil == 1L) "1 day to $milestone" else "$daysUntil days to $milestone"
}

/** Distance and place-alert geometry. */
object Geo {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun distanceMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double,
    ): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_M * c
    }

    fun formatDistance(meters: Double): String {
        return when {
            meters.isNaN() || meters < 0 -> "—"
            meters < 1_000 -> "${meters.roundToInt()} m"
            meters < 10_000 -> String.format("%.1f km", meters / 1_000)
            else -> "${(meters / 1_000).roundToInt()} km"
        }
    }

    fun isInside(distanceMeters: Double, radiusMeters: Int): Boolean =
        distanceMeters <= radiusMeters

    fun clampLatitude(value: Double): Double = value.coerceIn(-85.0, 85.0)

    fun clampLongitude(value: Double): Double = value.coerceIn(-180.0, 180.0)
}

/**
 * Arrival decision, kept pure so it can be unit-tested and shared by the UI and the
 * persistence layer. A fix whose accuracy radius already reaches the place counts as
 * "arrived"; the once-per-day gate is passed in by the caller.
 */
object GeofenceRules {
    fun shouldAlert(
        placeLat: Double,
        placeLon: Double,
        radiusMeters: Int,
        pointLat: Double,
        pointLon: Double,
        accuracyMeters: Float = 0f,
        alreadyAlertedToday: Boolean = false,
    ): Boolean {
        if (alreadyAlertedToday) return false
        if (radiusMeters <= 0) return false
        if (!Validation.latitudeInRange(placeLat) || !Validation.latitudeInRange(pointLat)) return false
        if (!Validation.longitudeInRange(placeLon) || !Validation.longitudeInRange(pointLon)) return false
        val distance = Geo.distanceMeters(placeLat, placeLon, pointLat, pointLon)
        if (distance.isNaN() || distance.isInfinite()) return false
        val accuracy = accuracyMeters.coerceAtLeast(0f).toDouble()
        return distance + accuracy <= radiusMeters
    }
}

/** Chat presentation rules: previews, ordering, grouping and unread counts. */
object ChatRules {
    fun preview(message: Message): String = when (message.kind) {
        MessageKind.TEXT -> message.text
        MessageKind.PHOTO -> "Photo"
        MessageKind.LOCATION -> "Shared a place"
        MessageKind.VOICE -> "Voice message"
        MessageKind.STICKER -> "Sticker"
        MessageKind.SYSTEM -> message.text
    }

    fun sortForDisplay(messages: List<Message>): List<Message> =
        messages.sortedWith(compareBy({ it.createdAt }, { it.id }))

    fun unreadCount(messages: List<Message>, selfId: String): Int =
        messages.count { it.senderId != selfId && it.readAt == null && it.state != MessageState.FAILED }

    fun groupByDay(messages: List<Message>): List<Pair<LocalDate, List<Message>>> =
        sortForDisplay(messages)
            .groupBy { TimeFmt.toDate(it.createdAt) }
            .toSortedMap()
            .map { (day, list) -> day to list }

    fun canRetry(message: Message): Boolean = message.state == MessageState.FAILED

    fun shouldMarkRead(message: Message, selfId: String): Boolean =
        message.senderId != selfId && message.readAt == null
}

/** Simple page math used by memories and location history. */
object Paging {
    const val DEFAULT_PAGE_SIZE = 20

    fun pageStart(page: Int, pageSize: Int): Int = (page.coerceAtLeast(0)) * pageSize.coerceAtLeast(1)

    fun pageCount(total: Int, pageSize: Int): Int {
        if (total <= 0) return 0
        return (total + pageSize - 1) / pageSize
    }

    fun hasMore(total: Int, page: Int, pageSize: Int): Boolean =
        pageStart(page, pageSize) + pageSize < total
}

/**
 * Deterministic, rule-based companion used by the local demo partner.
 * It is intentionally simple and clearly labelled as a local simulation.
 */
object LocalPartnerBrain {

    fun reply(input: String, partnerName: String): String {
        val text = input.trim()
        val lower = text.lowercase()
        return when {
            text.isEmpty() -> "I'm here."
            lower.contains("miss") -> "I miss you too. Come here."
            lower.contains("love") -> "Love you. Always."
            lower.contains("good night") || lower.contains("goodnight") -> "Sleep well. I'll be right here."
            lower.contains("morning") -> "Morning. Did you sleep okay?"
            lower.contains("hello") || lower.contains("hi") || lower.contains("hey") -> "Hey you."
            lower.contains("where") -> "Somewhere close. Check the map?"
            lower.contains("eat") || lower.contains("food") -> "Have you eaten? Tell me later."
            lower.contains("sad") || lower.contains("tired") -> "That sounds heavy. Want to talk it through?"
            text.endsWith("?") -> "Good question. What made you think of it?"
            else -> "Tell me more."
        }
    }

    fun openingLine(partnerName: String): String = "$partnerName is connected. Say hello."
}

/**
 * Inbox bodies can carry machine-readable markers (place/user ids) for exact arrival
 * de-duplication. Those markers must never be shown to a person.
 */
object InboxText {
    private val MARKER = Regex("""\s*PLACE:[^;]+;USER:\S+""")

    fun forDisplay(body: String): String = body.replace(MARKER, "").trim()
}


