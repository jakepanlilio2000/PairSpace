// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Local cycle reminder policy (feature set gap C1.7, follow-up to the batch-D cycle build).
 *
 * Pure: no Android types, no I/O, no clock reads. The alarm receiver reads [CycleMeta] and
 * `LocalDate.now()` and hands them in, so every rule below is unit-testable on the JVM.
 *
 * Rules (documented contract)
 * ---------------------------
 * - `enabled == false` (the "Cycle reminders" switch), `alreadyNotifiedToday == true`, a paused
 *   sharing toggle or missing/invalid cycle data ⇒ `null`. Nothing is guessed and nothing is
 *   nagged twice in one day.
 * - The day **before** the predicted next period ⇒ [CycleReminderKind.PERIOD_SOON].
 * - The predicted start day itself ⇒ [CycleReminderKind.PERIOD_STARTED], body includes the
 *   phase-neutral care tip from [CycleMath.careTip] (the "partner care" copy).
 * - Any other day ⇒ `null`.
 *
 * Privacy: the pause toggle suppresses the reminder entirely (not just the care sentence), so a
 * paused install never posts period dates to the notification shade. Bodies are fixed copy —
 * they never contain flow intensity, symptoms or the user's notes.
 *
 * [CycleReminderKind.CARE_TIP] is part of the contract for a future standalone care reminder;
 * the current rules never return it.
 */
enum class CycleReminderKind { PERIOD_SOON, PERIOD_STARTED, CARE_TIP }

/** One reminder decision: kind plus the exact notification copy. */
data class CycleReminder(
    val kind: CycleReminderKind,
    val title: String,
    val body: String,
)

object CycleReminderPolicy {

    const val TITLE_PERIOD_SOON = "Period coming up"
    const val TITLE_PERIOD_STARTED = "Period predicted today"

    /**
     * The reminder to post on [today], or `null` when nothing should be posted.
     *
     * Never throws: an absent start date, an implausible cycle length (outside
     * [CycleMath.validateCycleLength]) or a stale/future meta all simply produce `null`.
     */
    fun forToday(
        meta: CycleMeta,
        today: LocalDate,
        enabled: Boolean,
        alreadyNotifiedToday: Boolean,
    ): CycleReminder? {
        if (!enabled) return null
        if (alreadyNotifiedToday) return null
        // Paused sharing suppresses the whole reminder: no period dates in the shade.
        if (meta.sharingPaused) return null
        val lastStart = meta.lastStart ?: return null
        // null for an invalid cycle length; the receiver must not invent a prediction.
        val next = CycleMath.nextPeriod(lastStart, meta.cycleLength, today) ?: return null
        // `nextPeriod` returns today or later, so this is non-negative by construction; the
        // guard keeps the function total even if that contract ever changes.
        val days = ChronoUnit.DAYS.between(today, next)
        if (days < 0L) return null
        return when (days) {
            1L -> CycleReminder(
                kind = CycleReminderKind.PERIOD_SOON,
                title = TITLE_PERIOD_SOON,
                body = bodyPeriodSoon(),
            )
            0L -> CycleReminder(
                kind = CycleReminderKind.PERIOD_STARTED,
                title = TITLE_PERIOD_STARTED,
                body = bodyPeriodStarted(),
            )
            else -> null
        }
    }

    /**
     * The earliest date on or after [today] when [forToday] could return a reminder, ignoring
     * the switch and the daily-dedup flag. `null` when no prediction exists (no start date,
     * implausible cycle length) or while sharing is paused.
     */
    fun nextCheckDate(meta: CycleMeta, today: LocalDate): LocalDate? {
        if (meta.sharingPaused) return null
        val lastStart = meta.lastStart ?: return null
        val upcoming = CycleMath.nextPeriod(lastStart, meta.cycleLength, today) ?: return null
        // The day before the predicted start; on the predicted start day itself the reminder
        // fires today rather than a cycle from now.
        val soon = upcoming.minusDays(1)
        return if (soon.isBefore(today)) today else soon
    }

    /** "Tomorrow" copy — a heads-up, deliberately without a medical or contraception claim. */
    fun bodyPeriodSoon(): String =
        "Your period is predicted to start tomorrow. A quiet heads-up, no action needed."

    /** Predicted start day: the warm partner-care tip is included (paused sharing suppresses). */
    fun bodyPeriodStarted(): String =
        "Your period is predicted to start today. " + CycleMath.careTip(CyclePhase.MENSTRUAL)
}



