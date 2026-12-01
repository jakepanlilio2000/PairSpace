// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.widget

/**
 * Cross-provider PendingIntent request-code namespace
 * (`docs/design/H_WIDGET_WRAPPED.md` §2.6), pure JVM.
 *
 * The two existing providers split one `appWidgetId`'s 16-code block (couple 0–7, days 8–15). A
 * third provider cannot share that block without aliasing, so the canvas provider uses a high base
 * and its own id range. The existing providers are deliberately not refactored; the functions for
 * them exist here only to express and test the disjointness proof.
 */
internal object WidgetRequestCodes {

    const val SLOTS_PER_PROVIDER: Int = 16
    const val CANVAS_BASE: Int = 8 * 1024 * 1024
    const val MAX_CANVAS_WIDGET_ID: Int = 500_000

    /** Couple widget: `id * 16 + 0 + slot` (slots 0..7). */
    fun couple(widgetId: Int, slot: Int): Int = widgetId * SLOTS_PER_PROVIDER + slot

    /** Days-together widget: `id * 16 + 8 + slot` (slots 8..15). */
    fun days(widgetId: Int, slot: Int): Int = widgetId * SLOTS_PER_PROVIDER + 8 + slot

    /** Canvas widget: `CANVAS_BASE + id * 16 + slot`, or null for an absurd host id. */
    fun canvas(widgetId: Int, slot: Int): Int? {
        if (widgetId < 0 || widgetId > MAX_CANVAS_WIDGET_ID) return null
        if (slot < 0 || slot >= SLOTS_PER_PROVIDER) return null
        val code = CANVAS_BASE + widgetId * SLOTS_PER_PROVIDER + slot
        return if (code < 0) null else code
    }

    /** True when the three families are pairwise disjoint for this id (proof helper for tests). */
    fun disjoint(widgetId: Int): Boolean {
        val couple = couple(widgetId, 0)
        val days = days(widgetId, 0)
        val canvas = canvas(widgetId, 0) ?: return false
        return couple != days && couple != canvas && days != canvas
    }
}
