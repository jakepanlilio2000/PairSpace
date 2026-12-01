// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate

/**
 * F2 — the gift vault.
 *
 * The privacy contract lives here: a [GiftVisibility.PRIVATE] gift is encrypted at rest **and**
 * excluded from both the partner-facing surface and the pairing sync feed. `GiftVault.syncable`
 * is the only producer of gift data for the pairing layer, so a private gift never leaves the
 * device even after the LAN pairing transport lands.
 */
enum class GiftVisibility { SHARED, PRIVATE }

enum class GiftState { IDEA, BOUGHT, WRAPPED, GIVEN }

/**
 * A gift idea. [title], [note], [url], [priceLabel] and [occasion] are user-authored text and are
 * encrypted at rest; [visibility], [state] and [forDate] stay plain (enum/date filters).
 */
data class Gift(
    val id: String,
    val title: String,
    val note: String = "",
    val url: String = "",
    val priceLabel: String = "",
    val occasion: String = "",
    val forDate: LocalDate? = null,
    val visibility: GiftVisibility = GiftVisibility.SHARED,
    val state: GiftState = GiftState.IDEA,
    val authorId: String = "",
    val imagePath: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

object GiftVault {

    const val TITLE_MAX = 80
    const val NOTE_MAX = 500
    const val URL_MAX = 2_048
    const val PRICE_MAX = 24

    /** Trims and caps every free-text field; the id/visibility/state are never altered. */
    fun normalize(gift: Gift): Gift = gift.copy(
        title = gift.title.trim().take(TITLE_MAX),
        note = gift.note.trim().take(NOTE_MAX),
        url = gift.url.trim().take(URL_MAX),
        priceLabel = gift.priceLabel.trim().take(PRICE_MAX),
        occasion = gift.occasion.trim().take(TITLE_MAX),
    )

    /** `null` when the title is usable, otherwise the user-facing reason. */
    fun validateTitle(raw: String): String? = when {
        raw.isBlank() -> "Give the gift idea a name."
        raw.trim().length > TITLE_MAX -> "Keep the name under $TITLE_MAX characters."
        else -> null
    }

    /** A gift is visible to the partner only when it is explicitly [GiftVisibility.SHARED]. */
    fun visibleToPartner(gift: Gift): Boolean = gift.visibility == GiftVisibility.SHARED

    /** What the partner's surface may render: shared gifts only, storage order preserved. */
    fun partnerFacing(gifts: List<Gift>): List<Gift> = gifts.filter(::visibleToPartner)

    /** The sync exclusion rule: only a shared gift may be turned into a sync event. */
    fun isSyncable(gift: Gift): Boolean = gift.visibility == GiftVisibility.SHARED

    fun syncable(gifts: List<Gift>): List<Gift> = gifts.filter(::isSyncable)

    /** Dated gifts inside `[today, today + withinDays]`, soonest first; undated ones are ignored. */
    fun upcoming(gifts: List<Gift>, today: LocalDate, withinDays: Long = 45): List<Gift> =
        gifts.asSequence()
            .filter { gift ->
                val date = gift.forDate ?: return@filter false
                !date.isBefore(today) && !date.isAfter(today.plusDays(withinDays.coerceAtLeast(0)))
            }
            .sortedWith(compareBy({ it.forDate }, { it.createdAt }))
            .toList()

    fun stateLabel(state: GiftState): String = when (state) {
        GiftState.IDEA -> "Idea"
        GiftState.BOUGHT -> "Bought"
        GiftState.WRAPPED -> "Wrapped"
        GiftState.GIVEN -> "Given"
    }

    fun visibilityNote(visibility: GiftVisibility): String = when (visibility) {
        GiftVisibility.SHARED -> "Visible to both of you"
        GiftVisibility.PRIVATE -> "Only on this device"
    }
}
