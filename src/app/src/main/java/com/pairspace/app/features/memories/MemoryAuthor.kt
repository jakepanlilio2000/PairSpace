// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

/**
 * Author attribution for the couple journal. The `Memory.authorId` was stored but never shown
 * (B_content `G3.1`); this pure helper keeps the display rule in one testable place.
 *
 * The app has a single local account plus an optional local demo partner, so the honest labels
 * are "You" and the partner's nickname — there is no real co-authorship path (documented
 * limitation: `G3.2`).
 */
object MemoryAuthor {

    const val YOU = "You"
    const val PARTNER = "Partner"

    /**
     * @param authorId the memory's stored author id
     * @param selfId the signed-in user's id (null when the session is gone)
     * @param partnerId the connected partner's id
     * @param partnerName the partner's nickname, when known
     */
    fun label(
        authorId: String,
        selfId: String?,
        partnerId: String?,
        partnerName: String?,
    ): String = when {
        selfId != null && authorId == selfId -> YOU
        partnerId != null && authorId == partnerId -> partnerName?.trim()?.takeIf { it.isNotEmpty() } ?: PARTNER
        // A row authored by an id that is neither the session user nor the partner (e.g. after a
        // partner switch) still gets a readable label instead of a bare uuid.
        else -> PARTNER
    }
}


