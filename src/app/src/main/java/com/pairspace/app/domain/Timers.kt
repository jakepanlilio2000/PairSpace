// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.ZoneId

/**
 * Timer formatting domain (feature item 8).
 *
 * Pure functions only: the UI supplies two epoch-millisecond values and receives formatted
 * text. Every function is total — negative deltas, a zero target and gaps longer than a year
 * all produce a defined, human-readable answer instead of a crash or a "-1 days" label.
 *
 * Units are deliberately days/hours/minutes/seconds. A 400-day countdown therefore reads
 * "400 days"; there is no month/year unit, so >1 year durations cannot drift with calendar
 * length (a documented, tested choice).
 */
data class TimerParts(
    val days: Long,
    val hours: Int,
    val minutes: Int,
    val seconds: Int,
) {
    /** Whole seconds represented by these parts (never negative). */
    val totalSeconds: Long
        get() = days.coerceAtLeast(0L) * SECONDS_PER_DAY +
            hours.coerceIn(0, 23) * 3_600L +
            minutes.coerceIn(0, 59) * 60L +
            seconds.coerceIn(0, 59)

    val isZero: Boolean
        get() = days <= 0L && hours == 0 && minutes == 0 && seconds == 0

    companion object {
        const val SECONDS_PER_DAY = 86_400L
        val ZERO = TimerParts(0L, 0, 0, 0)
    }
}

/** A saved countdown. [label] is user-authored text and is encrypted in SQLite. */
data class Countdown(
    val id: String,
    val label: String,
    val targetDate: LocalDate,
    val createdAt: Long = 0L,
) {
    /** The target as epoch milliseconds at the start of that local day. */
    fun targetAtStartOfDayMs(zone: ZoneId = ZoneId.systemDefault()): Long =
        targetDate.atStartOfDay(zone).toInstant().toEpochMilli()
}

object TimerFormat {

    private const val MILLIS_PER_SECOND = 1_000L
    private const val MILLIS_PER_MINUTE = 60L * MILLIS_PER_SECOND
    private const val MILLIS_PER_HOUR = 60L * MILLIS_PER_MINUTE
    private const val MILLIS_PER_DAY = 24L * MILLIS_PER_HOUR

    /** Elapsed time since [fromMs]. A missing/negative start or [nowMs] yields zero, not epoch. */
    fun countUp(fromMs: Long, nowMs: Long): TimerParts {
        if (fromMs < 0L || nowMs <= 0L) return TimerParts.ZERO
        return split((nowMs - fromMs).coerceAtLeast(0L))
    }

    /** Time remaining until [targetMs]. Already-due or invalid targets yield zero. */
    fun countdown(targetMs: Long, nowMs: Long): TimerParts {
        if (targetMs <= 0L || nowMs <= 0L) return TimerParts.ZERO
        return split((targetMs - nowMs).coerceAtLeast(0L))
    }

    /** "2 days 3 hours", "1 hour", "0 seconds" — at most two units, correct plurals. */
    fun humanCountdown(targetMs: Long, nowMs: Long): String = humanDuration(countdown(targetMs, nowMs))

    /** Same rounding rules as [humanCountdown], for an already-split value. */
    fun humanDuration(parts: TimerParts): String {
        val days = parts.days.coerceAtLeast(0L)
        val hours = parts.hours.coerceIn(0, 23)
        val minutes = parts.minutes.coerceIn(0, 59)
        val seconds = parts.seconds.coerceIn(0, 59)
        return when {
            days > 0L && hours > 0 -> "${unit(days, "day")} ${unit(hours.toLong(), "hour")}"
            days > 0L -> unit(days, "day")
            hours > 0 && minutes > 0 -> "${unit(hours.toLong(), "hour")} ${unit(minutes.toLong(), "minute")}"
            hours > 0 -> unit(hours.toLong(), "hour")
            minutes > 0 && seconds > 0 -> "${unit(minutes.toLong(), "minute")} ${unit(seconds.toLong(), "second")}"
            minutes > 0 -> unit(minutes.toLong(), "minute")
            else -> unit(seconds.toLong(), "second")
        }
    }

    /** "1 day" / "0 days" / "12 days"; negative input is clamped to zero. */
    fun dayCountLabel(days: Long): String = unit(days.coerceAtLeast(0L), "day")

    /** "1 second" / "12 seconds" — exposed for screens that show a raw ticker. */
    fun secondsLabel(seconds: Long): String = unit(seconds.coerceAtLeast(0L), "second")

    private fun split(elapsedMs: Long): TimerParts {
        var rest = elapsedMs.coerceAtLeast(0L)
        val days = rest / MILLIS_PER_DAY
        rest %= MILLIS_PER_DAY
        val hours = (rest / MILLIS_PER_HOUR).toInt()
        rest %= MILLIS_PER_HOUR
        val minutes = (rest / MILLIS_PER_MINUTE).toInt()
        rest %= MILLIS_PER_MINUTE
        val seconds = (rest / MILLIS_PER_SECOND).toInt()
        return TimerParts(days, hours, minutes, seconds)
    }

    private fun unit(value: Long, singular: String): String =
        if (value == 1L) "1 $singular" else "$value ${singular}s"
}



