// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * The fixed card banks behind game night.
 *
 * Four modes share one shape ([Card]): a prompt, plus an optional dare for Truth or Dare. Every
 * card is local, PG-13 and plainly written; "spicy" here means flirtatious, never explicit.
 * The draw is deterministic for a seed, the recent-exclusion rule stops immediate repeats, and
 * the streak rule treats one shared evening per day as the unit.
 */
object GameDeck {

    /** The play modes offered by the screen. */
    enum class Mode(val title: String, val hint: String) {
        TRUTH_DARE("Truth or Dare", "One honest answer or one playful dare"),
        WOULD_YOU_RATHER("Would You Rather", "Pick a side, then explain it"),
        DEEP_TALK("Deep Talk", "A slower question to sit with"),
        SPICY("Spicy", "Flirtatious, always considerate"),
    }

    /** The two intensity settings; spicy is flirty, never explicit. */
    enum class Intensity(val title: String) {
        MILD("Mild"),
        SPICY("Spicy"),
    }

    /** One card. [dare] is only set for Truth or Dare cards. */
    data class Card(
        val id: Int,
        val mode: Mode,
        val intensity: Intensity,
        val prompt: String,
        val dare: String? = null,
    )

    /** The raw bank text; ids are assigned from this order, so it is append-only. */
    private data class Seed(val prompt: String, val dare: String? = null)

    private val seeds: Map<Mode, Map<Intensity, List<Seed>>> = linkedMapOf(
        Mode.TRUTH_DARE to linkedMapOf(
            Intensity.MILD to listOf(
                Seed("What is a small habit of mine that you find endearing?", "Give me one compliment about something I did this week."),
                Seed("What was your first impression of me?", "Tell a friend one good thing about us."),
                Seed("Which household chore do you secretly not mind?", "Do a ten-second happy dance, right now."),
                Seed("What is the last thing that made you laugh out loud?", "Say the alphabet out loud, starting from M."),
                Seed("Which of my habits would you happily adopt?", "Describe our best day together in three words."),
            ),
            Intensity.SPICY to listOf(
                Seed("When did you first want to kiss me?", "Give me a kiss on the cheek and say why."),
                Seed("What is something I wear that you like?", "Hold eye contact with me for ten seconds without laughing."),
                Seed("What is a date idea you have not suggested yet?", "Whisper your favourite thing about me."),
                Seed("When do you feel most drawn to me?", "Slow dance with me to one song, no music needed."),
            ),
        ),
        Mode.WOULD_YOU_RATHER to linkedMapOf(
            Intensity.MILD to listOf(
                Seed("A quiet night at home or a spontaneous evening out?"),
                Seed("Breakfast for dinner or dinner for breakfast?"),
                Seed("A long walk together or a long drive together?"),
                Seed("Plan every detail or leave the whole day open?"),
            ),
            Intensity.SPICY to listOf(
                Seed("A surprise kiss hello or a slow dance in the kitchen?"),
                Seed("A weekend away just the two of us or a whole lazy day at home?"),
                Seed("A flirty text in the middle of the day or a note left on the pillow?"),
                Seed("Candlelight dinner or a rooftop at sunset?"),
            ),
        ),
        Mode.DEEP_TALK to linkedMapOf(
            Intensity.MILD to listOf(
                Seed("What is a fear you would like to share with me?"),
                Seed("What does feeling safe with someone mean to you?"),
                Seed("Which part of our relationship are you proudest of?"),
                Seed("What is something you need more of lately?"),
            ),
            Intensity.SPICY to listOf(
                Seed("What is something you have wanted to ask me but held back?"),
                Seed("When do you feel closest to me?"),
                Seed("What is one thing you would like us to try together?"),
                Seed("What makes you feel wanted by me?"),
            ),
        ),
        Mode.SPICY to linkedMapOf(
            Intensity.MILD to listOf(
                Seed("Describe your ideal slow morning together."),
                Seed("What is your favourite way to be greeted?"),
                Seed("What is a song that makes you think of us?"),
                Seed("Where would you take me for a surprise date?"),
            ),
            Intensity.SPICY to listOf(
                Seed("What is something you find irresistible about me?"),
                Seed("Describe the perfect goodnight."),
                Seed("What is a compliment you have wanted to give me?"),
                Seed("When was the last time you wanted to kiss me?"),
            ),
        ),
    )

    /** Every card across every bank, ids in bank order starting at zero. */
    val cards: List<Card> = buildList {
        var id = 0
        Mode.entries.forEach { mode ->
            Intensity.entries.forEach { intensity ->
                seeds.getValue(mode).getValue(intensity).forEach { seed ->
                    add(
                        Card(
                            id = id,
                            mode = mode,
                            intensity = intensity,
                            prompt = seed.prompt,
                            dare = seed.dare,
                        )
                    )
                    id += 1
                }
            }
        }
    }

    /** The cards of one mode at one intensity, in bank order. */
    fun bank(mode: Mode, intensity: Intensity): List<Card> =
        cards.filter { it.mode == mode && it.intensity == intensity }

    /**
     * Picks a card deterministically from the [mode] x [intensity] bank.
     *
     * [seed] is normally the day number, so the same evening shows the same first card on every
     * launch. Cards whose ids are in [excludingRecent] are skipped; when that leaves nothing
     * (the pool is genuinely exhausted) the full bank is used again rather than failing. The
     * bank is never empty, but an empty pool would still fall back to [cards] instead of throwing.
     */
    fun draw(
        mode: Mode,
        intensity: Intensity,
        seed: Int,
        excludingRecent: Set<Int> = emptySet(),
    ): Card {
        val pool = bank(mode, intensity)
        if (pool.isEmpty()) return cards.first()
        val unseen = pool.filter { it.id !in excludingRecent }
        val choicePool = if (unseen.isEmpty()) pool else unseen
        return choicePool[Math.floorMod(seed, choicePool.size)]
    }

    /**
     * Maps a stored mode label back to a [Mode]; blank or unknown values fall back to
     * [Mode.TRUTH_DARE] so a corrupt preference cannot crash game night.
     */
    fun modeFor(raw: String?): Mode {
        val key = raw?.trim().orEmpty()
        if (key.isEmpty()) return Mode.TRUTH_DARE
        return Mode.entries.firstOrNull {
            it.name.equals(key, ignoreCase = true) || it.title.equals(key, ignoreCase = true)
        } ?: Mode.TRUTH_DARE
    }

    /**
     * Maps the selector position to an [Intensity]: 0 (or anything below) is mild, every
     * positive position is spicy. Out-of-range input is clamped instead of throwing.
     */
    fun intensityFor(level: Int): Intensity = if (level <= 0) Intensity.MILD else Intensity.SPICY

    /**
     * The streak after playing on [today].
     *
     * - no previous play: 1 (today starts the streak);
     * - played earlier today: unchanged (a second game is not a second day), at least 1;
     * - played yesterday: one more;
     * - any other gap (including a stored day ahead of the clock after a time-zone change): 1.
     */
    fun streakAfter(lastPlayedDay: LocalDate?, today: LocalDate, streak: Int): Int {
        val current = streak.coerceAtLeast(0)
        if (lastPlayedDay == null) return 1
        return when (ChronoUnit.DAYS.between(lastPlayedDay, today)) {
            0L -> current.coerceAtLeast(1)
            1L -> current + 1
            else -> 1
        }
    }
}
