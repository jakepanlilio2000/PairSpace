// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Pure weekly rotation rules for the chore module.
 *
 * A "week index" is a contiguous counter for Monday-based weeks: every Monday increments it
 * by one, every day inside the same week keeps it. Because it is derived from the epoch day
 * rather than the week-of-year number, it never jumps at a year boundary, which keeps the
 * alternation stable from December into January.
 *
 * Every chore alternates its owner from week to week. The starting side is derived from the
 * chore id itself, so two different chores can legitimately have different owners in the same
 * week; a chore still flips owner on the next week. Without a partner every chore stays with
 * the local user.
 */
object ChoreRotation {

    /**
     * 1970-01-05, the first Monday after the epoch: epoch day 4. A Monday's epoch day is
     * always `7 * weekIndex + 4`, which is what [weekStart] adds back.
     */
    private const val MONDAY_EPOCH_OFFSET = 4L

    /** Monday-based, contiguous week index of [date]. */
    fun weekIndex(date: LocalDate): Long {
        val monday = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return Math.floorDiv(monday.toEpochDay(), 7L)
    }

    /** Monday-based week index of the wall-clock instant [epochMs] in [zone]. */
    fun weekIndex(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        weekIndex(Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate())

    /** First day (Monday) of the week with [weekIndex]. */
    fun weekStart(weekIndex: Long): LocalDate = LocalDate.ofEpochDay(weekIndex * 7L + MONDAY_EPOCH_OFFSET)

    /** True when a chore id starts its rotation on the local user even weeks. */
    fun startsWithSelf(choreId: String): Boolean = stableHash(choreId) % 2L == 0L

    /**
     * Current owner of [choreId] for [weekIndex]. [selfId] always wins when [partnerId] is
     * missing, blank or identical to [selfId]; a blank [selfId] falls back to the partner so a
     * row is never rendered without an owner.
     */
    fun assigneeFor(choreId: String, weekIndex: Long, selfId: String, partnerId: String?): String {
        val partner = partnerId?.trim()?.takeIf { it.isNotEmpty() && it != selfId }
        if (partner == null) return selfId.trim().ifEmpty { partnerId.orEmpty() }
        val self = selfId.trim()
        if (self.isEmpty()) return partner
        val shift = Math.floorMod(stableHash(choreId) + weekIndex, 2L)
        return if (shift == 0L) self else partner
    }

    /** The other side of the pair: the next week's owner for an alternating chore. */
    fun nextAssignee(currentAssigneeId: String, selfId: String, partnerId: String?): String {
        val partner = partnerId?.trim()?.takeIf { it.isNotEmpty() && it != selfId }
            ?: return selfId.trim().ifEmpty { selfId }
        val self = selfId.trim().ifEmpty { currentAssigneeId }
        return if (currentAssigneeId == self) partner else self
    }

    /**
     * True when the chore has not been completed in [weekIndex] or any later week. A `null`
     * [lastDoneWeek] means "never completed", which is always due.
     */
    fun isDue(weekIndex: Long, lastDoneWeek: Long?): Boolean =
        lastDoneWeek == null || lastDoneWeek < weekIndex

    /** True when the last completion is at least one whole week behind the current week. */
    fun isOverdue(weekIndex: Long, lastDoneWeek: Long?): Boolean =
        lastDoneWeek != null && weekIndex - lastDoneWeek > 1L

    /** True when the chore was completed during [weekIndex]. */
    fun isDoneThisWeek(weekIndex: Long, lastDoneWeek: Long?): Boolean =
        lastDoneWeek != null && lastDoneWeek == weekIndex

    /** Whole weeks since the last completion, or `null` when never completed. */
    fun weeksSinceDone(weekIndex: Long, lastDoneWeek: Long?): Long? {
        if (lastDoneWeek == null) return null
        return (weekIndex - lastDoneWeek).coerceAtLeast(0L)
    }

    /** Stable non-negative hash of a chore id; independent of platform hash seeding. */
    fun stableHash(choreId: String): Long {
        var hash = 0L
        for (character in choreId) {
            hash = (hash * 31L + character.code.toLong()) and 0x7FFFFFFFL
        }
        return hash
    }
}
