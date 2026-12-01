// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Cycle tracking domain (feature item 9).
 *
 * Everything in this file is pure: no Android types, no I/O, no clock reads. The UI and the
 * repository pass values in, so the arithmetic can be unit-tested on the JVM.
 *
 * Documented thresholds
 * ---------------------
 * - A cycle length is accepted only in [MIN_CYCLE_LENGTH]..[MAX_CYCLE_LENGTH] (20..45 days).
 *   Anything else is not a cycle: [CycleMath.validateCycleLength] returns `null` and the
 *   phase/next-period helpers answer UNKNOWN / `null` instead of inventing a prediction.
 * - Day-of-cycle is 1-based: the first day of the last period is day 1.
 * - The menstrual window is the *actual* logged period when one exists: with a
 *   [CycleMeta.periodEnd] set it runs 1 .. (end - start + 1) inclusive; otherwise it falls
 *   back to the configured period length. An end before the start (stale data) is ignored, and
 *   the window is clamped to one day less than the cycle so FOLLICULAR/OVULATION never vanish.
 * - Phase windows (positions inside one cycle):
 *     * MENSTRUAL: 1 .. period (actual end when logged, else periodLength)
 *     * OVULATION: (cycleLength - 14 - 1) .. (cycleLength - 14 + 1) — a three-day window
 *       centred on the classic "14 days before the next period" estimate
 *     * FOLLICULAR: after the period, before the ovulation window
 *     * LUTEAL: after the ovulation window, to the end of the cycle
 *   On a short cycle (e.g. 21 days) the pre-ovulation phase can be empty; that is the
 *   documented, defensible behaviour rather than a second overlapping window.
 * - A missing last start is always UNKNOWN / `null`; the app never guesses a cycle.
 */
enum class CyclePhase { MENSTRUAL, FOLLICULAR, OVULATION, LUTEAL, UNKNOWN }

/** Flow intensity logged for one day. Stored as the enum name (plain text, not user prose). */
enum class FlowIntensity {
    NONE,
    LIGHT,
    MEDIUM,
    HEAVY,
    ;

    companion object {
        fun fromName(raw: String?): FlowIntensity =
            runCatching { valueOf((raw ?: "").trim().uppercase()) }.getOrDefault(NONE)
    }
}

/** One logged cycle day. [symptoms] and [notes] are user-authored and are encrypted at rest. */
data class CycleDayEntry(
    val date: LocalDate,
    val flow: FlowIntensity = FlowIntensity.NONE,
    val symptoms: List<String> = emptyList(),
    val notes: String = "",
)

/** Singletons settings row for cycle tracking (`cycle_meta.id = 'current'`). */
data class CycleMeta(
    val lastStart: LocalDate? = null,
    val cycleLength: Int = CycleMath.DEFAULT_CYCLE_LENGTH,
    val periodLength: Int = CycleMath.DEFAULT_PERIOD_LENGTH,
    val sharingPaused: Boolean = false,
    /**
     * The last logged day of the most recent period (inclusive), or `null` when the user has
     * not recorded an end. Purely additive: absent means "use [periodLength] as the estimate".
     */
    val periodEnd: LocalDate? = null,
)

/** Canonical symptom labels offered as multi-select chips. Free-text notes stay separate. */
object CycleSymptoms {
    val ALL: List<String> = listOf(
        "Cramps",
        "Headache",
        "Bloating",
        "Fatigue",
        "Mood swings",
        "Back pain",
        "Nausea",
        "Tender breasts",
    )
}

object CycleMath {

    const val MIN_CYCLE_LENGTH = 20
    const val MAX_CYCLE_LENGTH = 45
    const val DEFAULT_CYCLE_LENGTH = 28
    const val DEFAULT_PERIOD_LENGTH = 5
    const val MIN_PERIOD_LENGTH = 1
    const val MAX_PERIOD_LENGTH = 15

    /** The classic estimate: ovulation 14 days before the next period starts. */
    const val OVULATION_DAYS_BEFORE_NEXT_PERIOD = 14

    /** Accepted cycle length, or `null` when the value is not a plausible cycle. */
    fun validateCycleLength(value: Int): Int? = value.takeIf { it in MIN_CYCLE_LENGTH..MAX_CYCLE_LENGTH }

    /** Accepted period length ([MIN_PERIOD_LENGTH]..[MAX_PERIOD_LENGTH] days), or `null`. */
    fun validatePeriodLength(value: Int): Int? = value.takeIf { it in MIN_PERIOD_LENGTH..MAX_PERIOD_LENGTH }

    /**
     * The acceptable end date for a period that began on [lastStart], or `null`.
     * The end is inclusive and may equal the start (a one-day period); an end *before* the
     * start is stale/contradictory data and is refused rather than silently reordered.
     */
    fun validatePeriodEnd(lastStart: LocalDate?, periodEnd: LocalDate?): LocalDate? {
        val start = lastStart ?: return null
        val end = periodEnd ?: return null
        return end.takeIf { !it.isBefore(start) }
    }

    /**
     * 1-based day inside the current cycle, or `null` when there is no start date or [today]
     * precedes it. Values beyond one cycle length are still returned (the caller may wrap them);
     * [phase] wraps them.
     */
    fun dayOfCycle(lastStart: LocalDate?, today: LocalDate): Int? {
        val start = lastStart ?: return null
        if (today.isBefore(start)) return null
        val days = ChronoUnit.DAYS.between(start, today)
        if (days < 0L || days > Int.MAX_VALUE - 1L) return null
        return days.toInt() + 1
    }

    /**
     * Number of days the menstrual window covers for a period that started on [lastStart].
     *
     * With a logged [periodEnd] this is the real inclusive length (`end - start + 1`); without
     * one it is [periodLength] (validated, defaulted and clamped to `cycle - 1` by
     * [effectivePeriodLength]). The result is always in `1 until cycle`, so the phase windows
     * after the period keep at least one day each.
     */
    fun periodWindowDays(
        lastStart: LocalDate?,
        cycleLength: Int,
        periodLength: Int,
        periodEnd: LocalDate? = null,
    ): Int {
        val cycle = validateCycleLength(cycleLength) ?: DEFAULT_CYCLE_LENGTH
        val fallback = effectivePeriodLength(cycle, periodLength)
        val start = lastStart ?: return fallback
        val end = validatePeriodEnd(start, periodEnd) ?: return fallback
        val days = ChronoUnit.DAYS.between(start, end) + 1
        // A logged end is user data, so clamp instead of throwing on a contradictory range.
        return days.coerceIn(1L, (cycle - 1).toLong()).toInt()
    }

    /**
     * Phase for [today]. UNKNOWN when there is no last start, an implausible cycle length, or
     * [today] is before the last start (a future start is never "today's phase").
     *
     * [periodEnd] is optional and backward compatible: when the user logged the real end of the
     * period, MENSTRUAL covers exactly those days; when it is absent the configured
     * [periodLength] estimate is used (see [periodWindowDays]).
     */
    fun phase(
        lastStart: LocalDate?,
        cycleLength: Int,
        periodLength: Int,
        today: LocalDate,
        periodEnd: LocalDate? = null,
    ): CyclePhase {
        val cycle = validateCycleLength(cycleLength) ?: return CyclePhase.UNKNOWN
        val day = dayOfCycle(lastStart, today) ?: return CyclePhase.UNKNOWN
        val period = periodWindowDays(lastStart, cycle, periodLength, periodEnd)
        // Wrap so a stale "last start" (months ago) still yields a phase instead of day 300.
        val position = ((day - 1) % cycle) + 1
        if (position <= period) return CyclePhase.MENSTRUAL
        val ovulationDay = (cycle - OVULATION_DAYS_BEFORE_NEXT_PERIOD).coerceIn(period + 1, cycle)
        return when {
            position in (ovulationDay - 1)..(ovulationDay + 1) -> CyclePhase.OVULATION
            position < ovulationDay - 1 -> CyclePhase.FOLLICULAR
            else -> CyclePhase.LUTEAL
        }
    }

    /**
     * First predicted period start on or after [today], or `null` when there is no usable
     * start date / cycle length. Handles year boundaries and leap days through [LocalDate].
     */
    fun nextPeriod(lastStart: LocalDate?, cycleLength: Int, today: LocalDate): LocalDate? {
        val cycle = validateCycleLength(cycleLength) ?: return null
        val start = lastStart ?: return null
        if (today.isBefore(start)) return start
        var next = start.plusDays(cycle.toLong())
        if (next.isBefore(today)) {
            val elapsed = ChronoUnit.DAYS.between(start, today)
            // Ceiling division: the first multiple of the cycle that is not before today.
            val periods = (elapsed + cycle - 1L) / cycle
            next = start.plusDays(periods * cycle)
        }
        return next
    }

    /** Days from [today] until the predicted next period (0 when it starts today). */
    fun daysUntilNextPeriod(lastStart: LocalDate?, cycleLength: Int, today: LocalDate): Long? =
        nextPeriod(lastStart, cycleLength, today)?.let { ChronoUnit.DAYS.between(today, it) }

    /** Short human label for a phase; used by the tracker card and the care view. */
    fun phaseLabel(phase: CyclePhase): String = when (phase) {
        CyclePhase.MENSTRUAL -> "Menstrual"
        CyclePhase.FOLLICULAR -> "Follicular"
        CyclePhase.OVULATION -> "Ovulation"
        CyclePhase.LUTEAL -> "Luteal"
        CyclePhase.UNKNOWN -> "Not enough data"
    }

    /** Partner-facing care tip for a phase. Warm, non-medical, no diagnosis. */
    fun careTip(phase: CyclePhase): String = when (phase) {
        CyclePhase.MENSTRUAL ->
            "Lower energy days. A hot drink, a warm compress and taking something off her plate help more than advice."
        CyclePhase.FOLLICULAR ->
            "Energy usually comes back. A good window for plans, walks and the kind of message that starts something."
        CyclePhase.OVULATION ->
            "Often the most social, energetic days. Offer company rather than assume it; mood still varies."
        CyclePhase.LUTEAL ->
            "PMS window for many people: patience, snacks and no unsolicited problem-solving. Ask what helps."
        CyclePhase.UNKNOWN ->
            "No cycle data shared yet. Nothing is assumed, and nothing is sent anywhere."
    }

    /** Explanation text for the sharing-pause toggle. */
    fun sharingPausedNote(paused: Boolean): String = if (paused) {
        "Cycle data stays on this device. Your partner's care view shows no phase."
    } else {
        "Your partner sees a phase label and a care tip — never dates, flow or notes."
    }

    private fun effectivePeriodLength(cycle: Int, periodLength: Int): Int {
        if (periodLength in 1 until cycle) return periodLength
        return DEFAULT_PERIOD_LENGTH.coerceIn(1, cycle - 1)
    }
}



