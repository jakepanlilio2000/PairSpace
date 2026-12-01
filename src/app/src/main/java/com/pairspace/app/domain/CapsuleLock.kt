// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * F8 — time capsules.
 *
 * Locked-until enforcement is **a promise, not DRM**: a person with root or a database browser
 * can read the row. The guarantee is that this app offers no bypass — sealed reads never select
 * the letter column, `canOpen` is the only gate, and `opened_at` is write-once.
 *
 * DST rules: `unlockDate` (a local ISO date) is the authority and `unlockAtMs` is a cache
 * recomputed by [normalize]; the gate is date-first and instant-second, so a destination
 * timezone can make an unlock late but never early.
 */
enum class CapsuleState { SEALED, DUE, OPENED }

enum class CapsuleMediaKind { NONE, PHOTO, VOICE, VIDEO }

data class Capsule(
    val id: String,
    val title: String,
    val letter: String = "",
    val unlockDate: LocalDate,
    val unlockAtMs: Long,
    val unlockZone: String = ZoneId.systemDefault().id,
    val mediaPath: String? = null,
    val mediaKind: CapsuleMediaKind = CapsuleMediaKind.NONE,
    val authorId: String = "",
    val createdAt: Long = 0L,
    val openedAtMs: Long? = null,
)

object CapsuleLock {

    const val MIN_LOCK_DAYS = 1L
    const val MAX_LOCK_DAYS = 3_650L
    const val TITLE_MAX = 80
    const val LETTER_MAX = 4_000

    /** Start of the unlock day in [zone]; a DST-skipped midnight resolves to the first valid instant. */
    fun unlockInstantMs(unlockDate: LocalDate, zone: ZoneId): Long =
        unlockDate.atStartOfDay(zone).toInstant().toEpochMilli()

    fun state(capsule: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId): CapsuleState = when {
        capsule.openedAtMs != null -> CapsuleState.OPENED
        canOpen(capsule, today, nowMs, zone) -> CapsuleState.DUE
        else -> CapsuleState.SEALED
    }

    /**
     * The only gate. Requires an unopened capsule **and** `today >= unlockDate` **and**
     * `nowMs >= unlock instant` **and** `nowMs >= createdAt` (a clock rollback unlocks nothing).
     * An already-opened capsule stays readable.
     */
    fun canOpen(capsule: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId): Boolean {
        if (capsule.openedAtMs != null) return true
        if (today.isBefore(capsule.unlockDate)) return false
        if (nowMs < unlockInstantMs(capsule.unlockDate, zone)) return false
        return nowMs >= capsule.createdAt
    }

    /** Calendar days until [Capsule.unlockDate], never negative (no ms/86 400 000 division). */
    fun daysRemaining(capsule: Capsule, today: LocalDate): Long =
        ChronoUnit.DAYS.between(today, capsule.unlockDate).coerceAtLeast(0L)

    /** The normalized future date, or `null` when it is not strictly after [createdOn] / in range. */
    fun validateUnlockDate(createdOn: LocalDate, unlockDate: LocalDate): LocalDate? {
        val days = ChronoUnit.DAYS.between(createdOn, unlockDate)
        if (days < MIN_LOCK_DAYS || days > MAX_LOCK_DAYS) return null
        return unlockDate
    }

    /** Recomputes the cached `unlockAtMs` from the authoritative `unlockDate`; never moves the date. */
    fun normalize(capsule: Capsule, zone: ZoneId): Capsule =
        capsule.copy(unlockAtMs = unlockInstantMs(capsule.unlockDate, zone))

    /** Title + date only: the sealed surface must never read the letter. */
    fun sealedPreview(capsule: Capsule): Pair<String, LocalDate> = capsule.title to capsule.unlockDate
}
