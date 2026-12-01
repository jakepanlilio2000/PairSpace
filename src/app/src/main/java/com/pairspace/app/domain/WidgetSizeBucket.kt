// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * Which layout a widget renders (C §3.3): the small host box gets the compact, text-only variant.
 *
 * Pure and hook-free so it can be tested on the JVM. Missing host options arrive as 0 (or a
 * negative sentinel) and mean "assume FULL", matching the pre-compact behaviour after an update.
 */
enum class WidgetLayoutVariant { FULL, COMPACT }

object WidgetSizeBucket {

    const val COMPACT_MAX_WIDTH_DP = 180
    const val COMPACT_MAX_HEIGHT_DP = 100

    /** Compact when the host box is small in either axis; options missing (<= 0) mean FULL. */
    fun variantFor(widthDp: Int, heightDp: Int): WidgetLayoutVariant =
        if (widthDp in 1 until COMPACT_MAX_WIDTH_DP || heightDp in 1 until COMPACT_MAX_HEIGHT_DP) {
            WidgetLayoutVariant.COMPACT
        } else {
            WidgetLayoutVariant.FULL
        }
}
