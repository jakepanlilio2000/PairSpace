// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * Pure redaction rule for the two home/lock-screen widgets (C §3.4).
 *
 * A "neutral label" is a static string resource supplied by the caller — never a substring,
 * prefix or transformation of [forZone]'s `userText`. The provider passes
 * `context.getString(...)` values in, so this file stays free of `android.*` and is unit-tested
 * on the JVM.
 */
object WidgetRedaction {

    /**
     * Text for a zone that may carry user content.
     *
     * Order of precedence:
     * 1. the surface may not show user text (locked or compact) → `privateLabel` for content
     *    zones, or `lockedLabel` when the caller wants the neutral title (status/since rows);
     * 2. unlocked full surface with real content → [userText];
     * 3. otherwise the static `fallback`.
     */
    fun forZone(
        locked: Boolean,
        compact: Boolean,
        userText: String?,
        fallback: String,
        privateLabel: String,
        lockedLabel: String,
    ): String = when {
        locked -> lockedLabel
        compact -> privateLabel
        !userText.isNullOrBlank() -> userText
        else -> fallback
    }

    /**
     * A content zone (pinned text, partner update, day count in a content slot) shows user data
     * only on the FULL variant with the lock off. Locked and compact surfaces are neutral.
     */
    fun showsUserText(locked: Boolean, compact: Boolean): Boolean = !locked && !compact
    /** The avatar bitmap is only generated for the FULL variant with the lock off. */
    fun showsAvatar(locked: Boolean, compact: Boolean): Boolean = !locked && !compact

    /**
     * A canvas bitmap is *pixels of user content*: it is never decoded or attached while the app
     * lock is on, regardless of widget size (H §2.5). This is deliberately stricter than
     * [showsUserText] because the placeholder layout has no `ImageView` at all.
     */
    fun showsCanvasBitmap(locked: Boolean): Boolean = !locked

    /** Compact variants never render user-authored text, locked or not. */
    fun compactIsTextOnly(): Boolean = true
}
