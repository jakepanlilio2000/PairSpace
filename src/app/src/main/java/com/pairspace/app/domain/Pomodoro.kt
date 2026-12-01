// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * F4 — co-working room / pomodoro blocks.
 *
 * Pure timing maths: every function takes the epoch millis it needs, so the screen can render an
 * identical value on two reads at the same instant and a test never reads the wall clock.
 */
enum class FocusPhase { WORK, SHORT_BREAK, LONG_BREAK }

data class FocusConfig(
    val workMs: Long = 25L * 60_000L,
    val shortBreakMs: Long = 5L * 60_000L,
    val longBreakMs: Long = 15L * 60_000L,
    val roundsBeforeLong: Int = 4,
    val goalRoundsPerDay: Int = 4,
)

/**
 * One focus block. [note] is user-authored text (encrypted at rest); phase/timings are plain.
 */
data class FocusSession(
    val id: String,
    val phase: FocusPhase,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val plannedMs: Long,
    val actualMs: Long = 0L,
    val roundIndex: Int = 0,
    val completed: Boolean = false,
    val note: String = "",
    val createdAt: Long = 0L,
)

data class FocusDay(
    val date: LocalDate,
    val workRounds: Int,
    val focusMs: Long,
    val goalRounds: Int,
) {
    val done: Boolean get() = goalRounds > 0 && workRounds >= goalRounds
}

object Pomodoro {

    const val MIN_PHASE_MS = 60_000L
    const val MAX_PHASE_MS = 90L * 60_000L
    const val MAX_ROUNDS_BEFORE_LONG = 8
    const val NOTE_MAX = 500

    /** Clamps every phase into `MIN_PHASE_MS..MAX_PHASE_MS`; a corrupt row cannot make a 0 ms timer. */
    fun normalizeConfig(config: FocusConfig): FocusConfig = config.copy(
        workMs = config.workMs.coerceIn(MIN_PHASE_MS, MAX_PHASE_MS),
        shortBreakMs = config.shortBreakMs.coerceIn(MIN_PHASE_MS, MAX_PHASE_MS),
        longBreakMs = config.longBreakMs.coerceIn(MIN_PHASE_MS, MAX_PHASE_MS),
        roundsBeforeLong = config.roundsBeforeLong.coerceIn(1, MAX_ROUNDS_BEFORE_LONG),
        goalRoundsPerDay = config.goalRoundsPerDay.coerceIn(0, 48),
    )

    fun plannedMs(phase: FocusPhase, config: FocusConfig): Long {
        val normalized = normalizeConfig(config)
        return when (phase) {
            FocusPhase.WORK -> normalized.workMs
            FocusPhase.SHORT_BREAK -> normalized.shortBreakMs
            FocusPhase.LONG_BREAK -> normalized.longBreakMs
        }
    }

    /** After a completed work round a break follows; a long break every `roundsBeforeLong` rounds. */
    fun phaseAfter(phase: FocusPhase, completedWorkRounds: Int, config: FocusConfig): FocusPhase {
        if (phase != FocusPhase.WORK) return FocusPhase.WORK
        val rounds = normalizeConfig(config).roundsBeforeLong
        val done = completedWorkRounds.coerceAtLeast(1)
        return if (done % rounds == 0) FocusPhase.LONG_BREAK else FocusPhase.SHORT_BREAK
    }

    /** 0 when `nowMs` is before the start (clock rollback never yields a negative timer). */
    fun elapsedMs(startedAtMs: Long, nowMs: Long): Long =
        (nowMs - startedAtMs).coerceAtLeast(0L)

    fun remainingMs(startedAtMs: Long, nowMs: Long, plannedMs: Long): Long =
        (plannedMs.coerceAtLeast(0L) - elapsedMs(startedAtMs, nowMs)).coerceAtLeast(0L)

    fun isComplete(startedAtMs: Long, nowMs: Long, plannedMs: Long): Boolean =
        plannedMs > 0L && elapsedMs(startedAtMs, nowMs) >= plannedMs

    fun dayOf(epochMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMs.coerceAtLeast(0L)).atZone(zone).toLocalDate()

    /** Counts only completed WORK sessions that started on [day]. */
    fun summarise(
        sessions: List<FocusSession>,
        day: LocalDate,
        config: FocusConfig,
        zone: ZoneId,
    ): FocusDay {
        val todays = sessions.filter {
            it.phase == FocusPhase.WORK && it.completed && dayOf(it.startedAtMs, zone) == day
        }
        return FocusDay(
            date = day,
            workRounds = todays.size,
            focusMs = todays.sumOf { it.actualMs.coerceAtLeast(0L) },
            goalRounds = normalizeConfig(config).goalRoundsPerDay,
        )
    }

    /**
     * Consecutive qualifying days ending today. A day not done **yet** is forgiven: when [today]
     * is absent the walk starts at yesterday, so a streak is not lost before the day is over.
     */
    fun streak(days: Set<LocalDate>, today: LocalDate, goalRounds: Int = 1): Int {
        if (goalRounds <= 0) return 0
        var day = if (today in days) today else today.minusDays(1)
        var count = 0
        while (day in days) {
            count++
            day = day.minusDays(1)
        }
        return count
    }

    /** Next phase and round index after [completed]; a break always returns to WORK. */
    fun nextPhase(completed: FocusSession, config: FocusConfig): Pair<FocusPhase, Int> {
        if (completed.phase != FocusPhase.WORK) return FocusPhase.WORK to completed.roundIndex
        val nextRound = completed.roundIndex + 1
        return phaseAfter(FocusPhase.WORK, nextRound, config) to nextRound
    }
}
