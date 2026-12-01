// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Q-01: the app decoded camera-sized photos at full sensor resolution, on the main thread,
 * for thumbnails as small as 64 dp. Every decode now samples down to a bounded long edge
 * and callers run it off the UI thread.
 */
object ImageDecode {

    /** Long edge used for list and strip thumbnails. */
    const val THUMB_PX = 256

    /** Long edge used for the full-width images on the memory detail screen. */
    const val DETAIL_PX = 1_024

    /**
     * Decodes [path] with an `inSampleSize` that keeps the long edge at or below
     * [maxLongEdgePx]. Returns null for unreadable/undecodable files. Never throws.
     */
    fun sampled(path: String, maxLongEdgePx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        if (longEdge <= 0) return@runCatching null
        var sample = 1
        while (longEdge / sample > maxLongEdgePx.coerceAtLeast(1)) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            // Thumbnails do not benefit from 32-bit colour; the detail view keeps ARGB.
            if (maxLongEdgePx <= THUMB_PX) inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeFile(path, options)
    }.getOrNull()
}


