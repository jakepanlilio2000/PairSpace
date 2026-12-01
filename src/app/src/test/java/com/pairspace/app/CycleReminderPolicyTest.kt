// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.CycleMath
import com.pairspace.app.domain.CycleMeta
import com.pairspace.app.domain.CycleReminderKind
import com.pairspace.app.domain.CycleReminderPolicy
import com.pairspace.app.domain.CycleSymptoms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Contract for the local cycle reminder policy (gap C1.7 follow-up, `domain/CycleReminders.kt`).
 *
 * The alarm itself is only a daily "wake up and evaluate" tick ([com.pairspace.app.features
 * .notify.CycleReminders]); every decision is this pure object, so the interesting properties are
 * all testable on the JVM:
 *
 * - off switch, paused sharing, no start date, bad cycle length and the daily dedup flag all
 *   suppress the reminder (silence is the default, never a guess);
 * - **exactly two firing days per cycle**: the day before the predicted start ([PERIOD_SOON]) and
 *   the predicted start day itself ([PERIOD_STARTED]); every other day is `null`;
 * - the policy is total for stale/future meta (a prediction in the past, a start months ago, a
 *   future start) — no throw, no negative count;
 * - [CycleReminderPolicy.nextCheckDate] answers "when should we look again" on or after today and
 *   inside one cycle, so a scheduling caller can never arm a date in the past;
 * - privacy: the fixed copy never contains symptoms, flow intensity, the user's notes or a date.
 *   [CycleReminderKind.CARE_TIP] is part of the enum but the current rules never return it.
 *
 * Pure JVM test — `java.time` only, no Robolectric, no Android imports.
 */
class CycleReminderPolicyTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 1)

    private fun meta(
        lastStart: LocalDate?,
        cycleLength: Int = 28,
        periodLength: Int = 5,
        sharingPaused: Boolean = false,
    ): CycleMeta = CycleMeta(
        lastStart = lastStart,
        cycleLength = cycleLength,
        periodLength = periodLength,
        sharingPaused = sharingPaused,
    )

    private fun reminder(
        m: CycleMeta,
        on: LocalDate = today,
        enabled: Boolean = true,
        alreadyNotifiedToday: Boolean = false,
    ) = CycleReminderPolicy.forToday(m, on, enabled, alreadyNotifiedToday)

    /** (day offset from the start date, kind) for every reminder fired inside a [days] sweep. */
    private fun sweep(
        start: LocalDate,
        cycleLength: Int,
        days: Int,
    ): List<Pair<Int, CycleReminderKind>> {
        val fired = mutableListOf<Pair<Int, CycleReminderKind>>()
        for (offset in 0 until days) {
            val decision = CycleReminderPolicy.forToday(
                CycleMeta(lastStart = start, cycleLength = cycleLength),
                start.plusDays(offset.toLong()),
                enabled = true,
                alreadyNotifiedToday = false,
            )
            if (decision != null) fired.add(offset to decision.kind)
        }
        return fired
    }

    // ------------------------------------------------------------------- suppression

    @Test
    fun `the off switch suppresses every reminder`() {
        val firing = meta(today.minusDays(27)) // tomorrow: PERIOD_SOON when enabled
        assertNull("disabled must never post", reminder(firing, enabled = false))
        assertNull("disabled suppresses the predicted start day too", reminder(meta(today.minusDays(28)), enabled = false))
    }

    @Test
    fun `paused sharing suppresses the whole reminder not just the care sentence`() {
        assertNull(
            "a paused install must not put a period date in the shade",
            reminder(meta(today.minusDays(27), sharingPaused = true)),
        )
        assertNull(reminder(meta(today.minusDays(28), sharingPaused = true)))
    }

    @Test
    fun `no last start means no prediction and no reminder`() {
        assertNull(reminder(meta(null)))
        assertNull(reminder(meta(null), on = today.plusDays(27)))
    }

    @Test
    fun `an already notified day is deduplicated`() {
        assertNull(
            "the receiver may tick more than once a day; it must not nag twice",
            reminder(meta(today.minusDays(27)), alreadyNotifiedToday = true),
        )
        assertNull(reminder(meta(today.minusDays(28)), alreadyNotifiedToday = true))
    }

    @Test
    fun `an implausible cycle length is never turned into a prediction`() {
        for (cycle in listOf(0, 1, 19, 46, -28, Int.MAX_VALUE)) {
            assertNull(
                "cycle=$cycle is not a cycle; the policy must stay silent",
                reminder(meta(today.minusDays(27), cycleLength = cycle)),
            )
        }
    }

    // ------------------------------------------------------------------- firing days

    @Test
    fun `the day before the predicted start is a period soon reminder`() {
        val decision = reminder(meta(today.minusDays(27)))
        assertNotNull("one day before the predicted start must fire", decision)
        assertEquals(CycleReminderKind.PERIOD_SOON, decision!!.kind)
        assertEquals(CycleReminderPolicy.TITLE_PERIOD_SOON, decision.title)
        assertEquals(CycleReminderPolicy.bodyPeriodSoon(), decision.body)
        assertTrue("the soon copy is a heads-up", decision.body.contains("tomorrow"))
    }

    @Test
    fun `the predicted start day is a period started reminder with the care tip`() {
        val decision = reminder(meta(today.minusDays(28)))
        assertNotNull("the predicted start day must fire", decision)
        assertEquals(CycleReminderKind.PERIOD_STARTED, decision!!.kind)
        assertEquals(CycleReminderPolicy.TITLE_PERIOD_STARTED, decision.title)
        assertEquals(
            "the started copy embeds the partner care tip",
            CycleReminderPolicy.bodyPeriodStarted(),
            decision.body,
        )
        assertTrue(
            "the started body must carry the menstrual care tip",
            decision.body.contains(CycleMath.careTip(com.pairspace.app.domain.CyclePhase.MENSTRUAL)),
        )
    }

    @Test
    fun `every other day of the cycle is silent`() {
        // `offset` days since the last start; the prediction fires on offset 27 and 28 only.
        for (offset in listOf(0L, 1L, 5L, 10L, 13L, 14L, 20L, 26L, 29L, 30L, 40L)) {
            assertNull(
                "day offset $offset is not a reminder day",
                reminder(meta(today.minusDays(offset))),
            )
        }
    }

    @Test
    fun `a 28 day cycle fires exactly twice per cycle over sixty days`() {
        val start = LocalDate.of(2026, 1, 5)
        assertEquals(
            "two firing days (day before + prediction day) in each 28-day cycle",
            listOf(
                27 to CycleReminderKind.PERIOD_SOON,
                28 to CycleReminderKind.PERIOD_STARTED,
                55 to CycleReminderKind.PERIOD_SOON,
                56 to CycleReminderKind.PERIOD_STARTED,
            ),
            sweep(start, 28, 60),
        )
    }

    @Test
    fun `a 21 day cycle keeps the two firing days per cycle`() {
        val start = LocalDate.of(2026, 1, 5)
        assertEquals(
            listOf(
                20 to CycleReminderKind.PERIOD_SOON,
                21 to CycleReminderKind.PERIOD_STARTED,
                41 to CycleReminderKind.PERIOD_SOON,
                42 to CycleReminderKind.PERIOD_STARTED,
            ),
            sweep(start, 21, 43),
        )
    }

    @Test
    fun `a 35 day cycle keeps the two firing days per cycle`() {
        val start = LocalDate.of(2026, 1, 5)
        assertEquals(
            listOf(
                34 to CycleReminderKind.PERIOD_SOON,
                35 to CycleReminderKind.PERIOD_STARTED,
                69 to CycleReminderKind.PERIOD_SOON,
                70 to CycleReminderKind.PERIOD_STARTED,
            ),
            sweep(start, 35, 71),
        )
    }

    @Test
    fun `a stale start does not crash and the reminder lands on the real firing day`() {
        // 90 days = three 28-day cycles plus 6 days: the prediction is 22 days away from today.
        val stale = meta(today.minusDays(90))
        assertNull("today is not a firing day", reminder(stale))
        assertNull("nor is the day after", reminder(stale, on = today.plusDays(1)))
        assertEquals(
            "the overdue prediction is recalculated, never fired in the past",
            CycleReminderKind.PERIOD_SOON,
            reminder(stale, on = today.plusDays(21))?.kind,
        )
        assertEquals(
            CycleReminderKind.PERIOD_STARTED,
            reminder(stale, on = today.plusDays(22))?.kind,
        )
    }

    @Test
    fun `a future start fires only on its two prediction days`() {
        // Documented gap (G-T3): the class docs claim "a stale/future meta ... simply produce
        // null", but `forToday` only checks enabled/paused/notified/start; `nextPeriod` returns
        // the future start, so a one-day-ahead start still fires a "tomorrow" reminder. Pinned as
        // observed — a future fix must flip this assertion, not silently change the copy.
        val future = meta(today.plusDays(3))
        assertNull("no reminder three days ahead of a future start", reminder(future))
        assertNull("nor two days ahead", reminder(future, on = today.plusDays(1)))
        assertEquals(
            "observed: a future start one day away still fires the 'tomorrow' reminder",
            CycleReminderKind.PERIOD_SOON,
            reminder(future, on = today.plusDays(2))?.kind,
        )
        assertNull(
            "the future day itself is not PERIOD_STARTED (nextPeriod advances to the next cycle)",
            reminder(future, on = today.plusDays(3)),
        )
        assertNull("after the future start day the cycle is normal", reminder(future, on = today.plusDays(4)))
    }

    @Test
    fun `the rules never return the reserved care tip kind`() {
        val kinds = sweep(LocalDate.of(2026, 1, 5), 28, 60).map { it.second }
        assertTrue("the sweep must fire at least once", kinds.isNotEmpty())
        assertTrue(
            "CARE_TIP is reserved for a future standalone reminder; current rules only use the two period kinds: $kinds",
            kinds.all { it == CycleReminderKind.PERIOD_SOON || it == CycleReminderKind.PERIOD_STARTED },
        )
    }

    // ---------------------------------------------------------------- next check date

    @Test
    fun `next check date is on or after today and inside one cycle`() {
        val lastStarts = listOf(today, today.minusDays(1), today.minusDays(20), today.minusDays(27), today.minusDays(28), today.minusDays(90))
        for (cycle in listOf(21, 28, 35)) {
            for (start in lastStarts) {
                val next = CycleReminderPolicy.nextCheckDate(meta(start, cycleLength = cycle), today)
                assertNotNull("a prediction exists for start=$start cycle=$cycle", next)
                assertTrue(
                    "next check $next must not be in the past (today=$today, start=$start, cycle=$cycle)",
                    !next!!.isBefore(today),
                )
                assertTrue(
                    "next check $next must be inside one cycle (today=$today, start=$start, cycle=$cycle)",
                    !next.isAfter(today.plusDays(cycle.toLong())),
                )
            }
        }
    }

    @Test
    fun `next check date is null when no reminder could ever fire`() {
        assertNull(CycleReminderPolicy.nextCheckDate(meta(null), today))
        assertNull(CycleReminderPolicy.nextCheckDate(meta(today.minusDays(10), sharingPaused = true), today))
        assertNull(CycleReminderPolicy.nextCheckDate(meta(today.minusDays(10), cycleLength = 3), today))
    }

    @Test
    fun `next check date is today when the prediction is today`() {
        assertEquals(today, CycleReminderPolicy.nextCheckDate(meta(today.minusDays(28)), today))
    }

    // --------------------------------------------------------------------- privacy

    @Test
    fun `reminder copy is non empty and never leaks symptoms flow or notes`() {
        val start = LocalDate.of(2026, 1, 5)
        val decisions = (0 until 60).mapNotNull { offset ->
            CycleReminderPolicy.forToday(
                CycleMeta(lastStart = start, cycleLength = 28),
                start.plusDays(offset.toLong()),
                enabled = true,
                alreadyNotifiedToday = false,
            )
        }
        assertEquals("the 60-day sweep fires four reminders", 4, decisions.size)
        for (decision in decisions) {
            assertTrue("title must be non-empty", decision.title.isNotBlank())
            assertTrue("body must be non-empty", decision.body.isNotBlank())
            val copy = (decision.title + " " + decision.body).lowercase()
            for (symptom in CycleSymptoms.ALL) {
                assertTrue(
                    "reminder copy must not contain the symptom label '$symptom' (privacy): $copy",
                    !copy.contains(symptom.lowercase()),
                )
            }
            for (privateWord in listOf("flow", "light", "medium", "heavy", "notes", "symptom", "cramp")) {
                assertTrue(
                    "reminder copy must not contain '$privateWord': $copy",
                    !copy.contains(privateWord),
                )
            }
            assertTrue(
                "reminder copy must not contain the sweep date: $copy",
                !copy.contains(start.plusDays(27).toString()) && !Regex("""\d{4}-\d{2}-\d{2}""").containsMatchIn(copy),
            )
        }
    }

    @Test
    fun `the copy constants are stable and distinct`() {
        assertTrue(CycleReminderPolicy.TITLE_PERIOD_SOON.isNotBlank())
        assertTrue(CycleReminderPolicy.TITLE_PERIOD_STARTED.isNotBlank())
        assertTrue(
            "the soon and started titles must differ",
            CycleReminderPolicy.TITLE_PERIOD_SOON != CycleReminderPolicy.TITLE_PERIOD_STARTED,
        )
        assertTrue(CycleReminderPolicy.bodyPeriodSoon() != CycleReminderPolicy.bodyPeriodStarted())
    }
}


