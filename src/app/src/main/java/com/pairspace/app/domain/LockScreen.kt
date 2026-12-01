// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * S2 — the lock-screen redaction engine.
 *
 * API 29–34 has no keyguard-widget host (removed in API 21), so the real surface is the *public*
 * version of an ongoing notification plus any future glance surface. The rule is absolute: the
 * lock surface may render a fixed label from code, a count and a date — never a value that came
 * out of `FieldCipher.decrypt` (no message text, capsule letter, gift title, postcard caption or
 * pinned prose). `DEFAULT_MASK` hides every kind until the user opts one in; two bits per kind
 * hold [LockVisibility] in `lock_screen_meta.mask`.
 */
enum class LockCardKind { PINNED, SONG, WATCH_PARTY, PET, CAPSULE, ALBUM, JOURNEY }

enum class LockVisibility { HIDDEN, TITLES_ONLY, FULL }

data class LockCard(
    val kind: LockCardKind,
    val label: String,
    val body: String,
    val hasSensitiveText: Boolean = true,
)

/** The persisted preference: two bits per kind, so three visibility states fit one Int. */
data class LockPrefs(val mask: Int = LockScreen.DEFAULT_MASK, val updatedAtMs: Long = 0L)

object LockScreen {

    const val KIND_COUNT = 7
    const val DEFAULT_MASK: Int = 0
    const val BODY_MAX = 90

    private const val BITS_PER_KIND = 2
    private const val VISIBILITY_MASK = 0x3

    /** The fixed label for a kind. Never derives anything from user data. */
    fun label(kind: LockCardKind): String = when (kind) {
        LockCardKind.PINNED -> "Pinned"
        LockCardKind.SONG -> "Song of the day"
        LockCardKind.WATCH_PARTY -> "Watch party"
        LockCardKind.PET -> "Our pet"
        LockCardKind.CAPSULE -> "Time capsule"
        LockCardKind.ALBUM -> "Shared album"
        LockCardKind.JOURNEY -> "Repair journey"
    }

    /** Fixed placeholder copy shown on the locked surface. */
    fun placeholder(kind: LockCardKind): String = when (kind) {
        LockCardKind.PINNED -> "A pinned note is saved"
        LockCardKind.SONG -> "A song is saved for today"
        LockCardKind.WATCH_PARTY -> "A watch night is saved"
        LockCardKind.PET -> "Your pet is waiting"
        LockCardKind.CAPSULE -> "A capsule is sealed"
        LockCardKind.ALBUM -> "Photos are saved"
        LockCardKind.JOURNEY -> "A journey is in progress"
    }

    fun visibilityOf(kind: LockCardKind, prefs: LockPrefs): LockVisibility {
        val shift = kind.ordinal * BITS_PER_KIND
        val raw = (prefs.mask ushr shift) and VISIBILITY_MASK
        return when (raw) {
            1 -> LockVisibility.TITLES_ONLY
            2 -> LockVisibility.FULL
            else -> LockVisibility.HIDDEN
        }
    }

    fun withVisibility(prefs: LockPrefs, kind: LockCardKind, visibility: LockVisibility): LockPrefs {
        val shift = kind.ordinal * BITS_PER_KIND
        val bits = when (visibility) {
            LockVisibility.HIDDEN -> 0
            LockVisibility.TITLES_ONLY -> 1
            LockVisibility.FULL -> 2
        }
        val cleared = prefs.mask and (VISIBILITY_MASK shl shift).inv()
        return prefs.copy(mask = cleared or (bits shl shift))
    }

    /**
     * Redacts every card for the lock surface: HIDDEN gets only the fixed placeholder,
     * TITLES_ONLY gets an empty body, FULL gets the sanitized body. A card that still carries
     * data is never marked safe.
     */
    fun project(cards: List<LockCard>, prefs: LockPrefs): List<LockCard> = cards.map { card ->
        when (visibilityOf(card.kind, prefs)) {
            LockVisibility.HIDDEN -> LockCard(
                kind = card.kind,
                label = card.label,
                body = placeholder(card.kind),
                hasSensitiveText = false,
            )
            LockVisibility.TITLES_ONLY -> LockCard(
                kind = card.kind,
                label = card.label,
                body = "",
                hasSensitiveText = false,
            )
            LockVisibility.FULL -> LockCard(
                kind = card.kind,
                label = card.label,
                body = sanitize(card.body),
                hasSensitiveText = card.hasSensitiveText && card.body.isNotBlank(),
            )
        }
    }

    /** Single line, collapsed whitespace, at most [BODY_MAX] characters. */
    fun sanitize(text: String): String =
        text.replace(Regex("""\s+"""), " ").trim().take(BODY_MAX).trim()

    /** False when a "public" card still carries user data in its body. */
    fun isSafe(card: LockCard): Boolean =
        !card.hasSensitiveText || card.body.isBlank() || card.body == placeholder(card.kind)
}
