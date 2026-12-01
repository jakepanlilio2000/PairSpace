// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * F5 — the shared virtual pet / room.
 *
 * The pet only changes through a pure function of `(pet, nowMs, check-in dates)`: the same row
 * rendered at the same instant is identical on two reads. `decayed` never feeds a pet when the
 * clock moved backwards (`nowMs <= lastTickAtMs`), and long absences are capped so a month away
 * does not kill it.
 */
enum class PetStage { EGG, BABY, CHILD, TEEN, ADULT }

enum class PetEventKind { FEED, PLAY, RITUAL, CLEAN, NAP, CHECK_IN }

/**
 * The singleton pet row; [name] is user-authored text (encrypted at rest).
 *
 * [hunger] is a **satiety** meter despite the column name: 100 means full, 0 means starving.
 * Feeding adds to it, time decays it ([PetState.decayed]) and [PetState.hungerLabel] therefore
 * reads low values as hungry. Keep that direction in one place — inverting it here is exactly the
 * bug the integration audit fixed (the meter used to label a week-long absence as "Full").
 */
data class Pet(
    val id: String,
    val name: String,
    val species: String,
    val hunger: Int = 60,
    val mood: Int = 70,
    val energy: Int = 70,
    val stage: PetStage = PetStage.EGG,
    val xp: Int = 0,
    val roomTheme: String = "cozy",
    val lastTickAtMs: Long = 0L,
    val updatedAt: Long = 0L,
)

/** One care action; [note] is user-authored text (encrypted at rest). */
data class PetEvent(
    val id: String,
    val atMs: Long,
    val kind: PetEventKind,
    val actorId: String,
    val note: String = "",
    val hungerDelta: Int = 0,
    val moodDelta: Int = 0,
    val energyDelta: Int = 0,
    val xpDelta: Int = 0,
)

object PetState {

    const val MIN_STAT = 0
    const val MAX_STAT = 100
    const val HUNGER_DECAY_PER_HOUR = 4
    const val MOOD_DECAY_PER_HOUR = 2
    const val ENERGY_DECAY_PER_HOUR = 1
    const val MAX_DECAY_HOURS = 24L * 7L

    /** Stage thresholds: EGG < 40, BABY < 120, CHILD < 260, TEEN < 480, ADULT >= 480. */
    val STAGE_THRESHOLDS: List<Int> = listOf(0, 40, 120, 260, 480)

    /** A "sulked day" costs six mood hours (see [tick]). */
    const val SULK_MOOD_COST = MOOD_DECAY_PER_HOUR * 6

    /** The pet the room starts with (an egg waiting to hatch). */
    fun initial(atMs: Long): Pet = Pet(
        id = "current",
        name = "Pip",
        species = "egg",
        lastTickAtMs = atMs,
        updatedAt = atMs,
    )

    /**
     * Applies time decay to [nowMs]. Idempotent for `nowMs <= lastTickAtMs` (clock rollback must
     * never feed the pet) and capped at [MAX_DECAY_HOURS] of drift.
     */
    fun decayed(pet: Pet, nowMs: Long): Pet {
        if (nowMs <= pet.lastTickAtMs) return pet
        val hours = ((nowMs - pet.lastTickAtMs) / 3_600_000L).coerceIn(0L, MAX_DECAY_HOURS).toInt()
        return pet.copy(
            hunger = clamp(pet.hunger - hours * HUNGER_DECAY_PER_HOUR),
            mood = clamp(pet.mood - hours * MOOD_DECAY_PER_HOUR),
            energy = clamp(pet.energy - hours * ENERGY_DECAY_PER_HOUR),
            lastTickAtMs = nowMs,
            updatedAt = nowMs,
        )
    }

    /** Applies one care event; deltas clamp to 0..100 and xp never goes negative. */
    fun apply(pet: Pet, event: PetEvent): Pet {
        val xp = (pet.xp + event.xpDelta).coerceAtLeast(0)
        return pet.copy(
            hunger = clamp(pet.hunger + event.hungerDelta),
            mood = clamp(pet.mood + event.moodDelta),
            energy = clamp(pet.energy + event.energyDelta),
            xp = xp,
            stage = stageFor(xp),
            updatedAt = maxOf(pet.updatedAt, event.atMs),
        )
    }

    /**
     * Decay plus the once-per-local-day date-set rule: on the first tick of a new day, a missing
     * check-in yesterday costs [SULK_MOOD_COST] while a present one restores a small amount. Pure
     * in `(pet, nowMs, checkInDays, zone)` and idempotent at the same instant or within the same
     * local day, so re-rendering the room cannot drain the pet.
     */
    fun tick(pet: Pet, nowMs: Long, checkInDays: Set<LocalDate>, zone: ZoneId): Pet {
        val decayed = decayed(pet, nowMs)
        val today = Instant.ofEpochMilli(nowMs.coerceAtLeast(0L)).atZone(zone).toLocalDate()
        // A clock rollback must never re-apply the sulk, and neither must a second read today.
        if (nowMs <= pet.lastTickAtMs) return decayed
        val previousDay = Instant.ofEpochMilli(pet.lastTickAtMs.coerceAtLeast(0L)).atZone(zone).toLocalDate()
        if (previousDay == today) return decayed
        val yesterday = today.minusDays(1)
        val mood = if (yesterday in checkInDays) {
            clamp(decayed.mood + 2)
        } else {
            clamp(decayed.mood - SULK_MOOD_COST)
        }
        return decayed.copy(mood = mood)
    }

    fun stageFor(xp: Int): PetStage = when {
        xp >= STAGE_THRESHOLDS[4] -> PetStage.ADULT
        xp >= STAGE_THRESHOLDS[3] -> PetStage.TEEN
        xp >= STAGE_THRESHOLDS[2] -> PetStage.CHILD
        xp >= STAGE_THRESHOLDS[1] -> PetStage.BABY
        else -> PetStage.EGG
    }

    /** XP needed for the next stage, or `null` for [PetStage.ADULT]. */
    fun nextStageXp(stage: PetStage): Int? =
        if (stage == PetStage.ADULT) null else STAGE_THRESHOLDS[stage.ordinal + 1]

    fun moodLabel(mood: Int): String = when {
        mood >= 70 -> "Happy"
        mood >= 40 -> "Okay"
        mood >= 20 -> "Quiet"
        else -> "Needs care"
    }

    /**
     * Label for the [Pet.hunger] satiety meter: low values are hungry, high values are full.
     * 80+ "Full", 50+ "Satisfied", 25+ "Hungry", below that "Very hungry".
     */
    fun hungerLabel(hunger: Int): String = when {
        hunger >= 80 -> "Full"
        hunger >= 50 -> "Satisfied"
        hunger >= 25 -> "Hungry"
        else -> "Very hungry"
    }

    /** True when any stat dropped below 25 (the room shows a care prompt). */
    fun needsCare(pet: Pet): Boolean =
        pet.hunger < 25 || pet.mood < 25 || pet.energy < 25

    /** Stage glyph for the room screen; no bitmap asset. */
    fun glyph(pet: Pet): String = when (pet.stage) {
        PetStage.EGG -> "🥚"
        PetStage.BABY -> "🐣"
        PetStage.CHILD -> "🐥"
        PetStage.TEEN -> "🐤"
        PetStage.ADULT -> "🐔"
    }

    private fun clamp(value: Int): Int = value.coerceIn(MIN_STAT, MAX_STAT)
}
