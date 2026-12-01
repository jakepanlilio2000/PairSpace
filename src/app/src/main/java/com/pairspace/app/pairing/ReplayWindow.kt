// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

/**
 * A 64-wide sliding replay window over per-direction sequence numbers.
 *
 * The bitmap remembers the last [width] sequence numbers relative to [highest]; a frame is
 * fresh when it is not negative, not already in the bitmap, and not so old that it has fallen
 * out of the window. The window is a `Long`, so its natural width is 64; smaller widths are
 * allowed mainly so tests can exercise the boundary without 64 frames of setup.
 *
 * Sequence numbers are `Long`s here even though the wire field is 32 bits, so callers never
 * have to reason about overflow of a counter: a jump to a very large number simply slides the
 * window and forgets everything older, and a sequence near [Long.MAX_VALUE] is still ordered
 * correctly because no arithmetic is done with the *difference* except on non-negative values.
 *
 * Two-step API: [accept] is a pure check, [markSeen] commits the number. The pairing link
 * validates the sequence, then decrypts, and only marks the frame as seen once the tag has
 * verified - otherwise a single forged frame could burn a legitimate sequence number and make
 * the peer's next real frame look like a replay.
 */
class ReplayWindow(private val width: Int = DEFAULT_WIDTH) {

    init {
        require(width in 1..MAX_WIDTH) { "replay window width must be 1..$MAX_WIDTH" }
    }

    /** Highest sequence number committed so far, or -1 when the window is empty. */
    var highest: Long = -1L
        private set

    private var bitmap: Long = 0L

    /** True when [seq] is fresh: in order, inside the window and not seen before. */
    fun accept(seq: Long): Boolean {
        if (seq < 0L) return false
        if (highest < 0L) return true
        if (seq > highest) return true
        val offset = highest - seq
        if (offset >= width.toLong()) return false
        return (bitmap and (1L shl offset.toInt())) == 0L
    }

    /**
     * Records [seq] as seen.
     *
     * @return true when it was newly recorded, false when it was already inside the bitmap or
     *   is older than the window (both are replays as far as the caller is concerned).
     */
    fun markSeen(seq: Long): Boolean {
        if (seq < 0L) return false
        if (highest < 0L || seq > highest) {
            val shift = if (highest < 0L) width.toLong() else seq - highest
            bitmap = if (shift <= 0L || shift >= width.toLong()) {
                1L
            } else {
                (bitmap shl shift.toInt()) or 1L
            }
            highest = seq
            return true
        }
        val offset = highest - seq
        if (offset >= width.toLong()) return false
        val bit = 1L shl offset.toInt()
        if ((bitmap and bit) != 0L) return false
        bitmap = bitmap or bit
        return true
    }

    /** [accept] followed by [markSeen]; true when the sequence was fresh and has been committed. */
    fun offer(seq: Long): Boolean {
        if (!accept(seq)) return false
        return markSeen(seq)
    }

    /** True when [seq] is already inside the window (a replay), false otherwise. */
    fun isSeen(seq: Long): Boolean {
        if (seq < 0L || highest < 0L) return false
        if (seq > highest) return false
        val offset = highest - seq
        if (offset >= width.toLong()) return false
        return (bitmap and (1L shl offset.toInt())) != 0L
    }

    /** Forgets every sequence number; used when a link is re-established. */
    fun reset() {
        highest = -1L
        bitmap = 0L
    }

    companion object {
        /** Natural width of the window, matching the 64-frame limit of the protocol. */
        const val DEFAULT_WIDTH: Int = 64

        /** The bitmap is a single `Long`, so it cannot be wider than this. */
        const val MAX_WIDTH: Int = 64
    }
}
