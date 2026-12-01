// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * Pure decisions of the live canvas widget (`docs/design/H_WIDGET_WRAPPED.md` §2.4–§2.5).
 *
 * The hard invariant is expressed here so it cannot drift: while the app lock is on the widget is
 * [CanvasWidgetState.LOCKED] **whatever** the presence of a doodle is, so a caller can never leak
 * "there is a drawing" by rendering a different surface.
 */
object CanvasWidget {

    const val MIN_BITMAP_PX: Int = 128
    const val MAX_BITMAP_PX: Int = 512

    enum class CanvasWidgetState { LOCKED, EMPTY, READY }

    /** Locked always wins over presence — no count and no existence hint escapes. */
    fun state(locked: Boolean, hasDoodle: Boolean): CanvasWidgetState = when {
        locked -> CanvasWidgetState.LOCKED
        hasDoodle -> CanvasWidgetState.READY
        else -> CanvasWidgetState.EMPTY
    }

    /** True when the widget may decode a bitmap at all (the lock rule, as a pure predicate). */
    fun mayDecode(state: CanvasWidgetState): Boolean = state == CanvasWidgetState.READY

    /**
     * Bitmap edge in px for a host width in dp: `widthDp * density`, clamped to
     * [MIN_BITMAP_PX]..[MAX_BITMAP_PX], monotonic and never zero.
     */
    fun bitmapEdgePx(widthDp: Int, density: Float): Int {
        if (!density.isFinite() || density <= 0f) return MIN_BITMAP_PX
        val raw = (widthDp.coerceAtLeast(0) * density).toInt()
        return raw.coerceIn(MIN_BITMAP_PX, MAX_BITMAP_PX)
    }

    /** Caption for the unlocked surface; the locked surface never calls this. */
    fun caption(humanDay: String?): String =
        if (humanDay.isNullOrBlank()) "Tap to doodle back" else "Updated $humanDay"
}
