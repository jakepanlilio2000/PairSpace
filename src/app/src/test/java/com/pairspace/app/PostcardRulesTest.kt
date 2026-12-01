// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Postcard
import com.pairspace.app.domain.PostcardKind
import com.pairspace.app.domain.PostcardRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for voice / video postcards (roadmap S1).
 *
 * The caps are the contract: a clip is clamped to 1 s .. 30 s on write, the waveform is exactly 32
 * buckets in 16 levels, and a corrupt stored waveform decodes to "no waveform" instead of crashing
 * the list. Retention never expires an unreadable `createdAt = 0` row.
 */
class PostcardRulesTest {

    // ------------------------------------------------------------------------ caps

    @Test
    fun `duration is clamped into the one to thirty second window`() {
        assertEquals(1_000L, PostcardRules.MIN_DURATION_MS)
        assertEquals(30_000L, PostcardRules.MAX_DURATION_MS)
        assertEquals(1_000L, PostcardRules.clampDuration(0L))
        assertEquals(1_000L, PostcardRules.clampDuration(-9_000L))
        assertEquals(1_000L, PostcardRules.clampDuration(999L))
        assertEquals(1_000L, PostcardRules.clampDuration(1_000L))
        assertEquals(12_345L, PostcardRules.clampDuration(12_345L))
        assertEquals(30_000L, PostcardRules.clampDuration(30_000L))
        assertEquals(30_000L, PostcardRules.clampDuration(120_000L))

        assertTrue(PostcardRules.isWithinCap(1_000L))
        assertTrue(PostcardRules.isWithinCap(30_000L))
        assertFalse(PostcardRules.isWithinCap(999L))
        assertFalse(PostcardRules.isWithinCap(30_001L))
    }

    @Test
    fun `validation reports the first blocking reason`() {
        assertEquals("Attach a photo first.", PostcardRules.validate(PostcardKind.VOICE, 5_000L, 10L, ""))
        assertEquals("That file is empty.", PostcardRules.validate(PostcardKind.VOICE, 5_000L, 0L, "/p"))
        assertEquals("That file is too large to keep on this device.", PostcardRules.validate(PostcardKind.VOICE, 5_000L, PostcardRules.MAX_BYTES + 1, "/p"))
        assertEquals("Keep the clip between 1 and 30 seconds.", PostcardRules.validate(PostcardKind.VIDEO, 999L, 10L, "/p"))
        assertNull("a valid payload has no error", PostcardRules.validate(PostcardKind.VIDEO, 5_000L, 10L, "/p"))
        assertNull(PostcardRules.validate(PostcardKind.VOICE, 30_000L, PostcardRules.MAX_BYTES, "/p"))
        assertEquals(8L * 1024L * 1024L, PostcardRules.MAX_BYTES)
        assertEquals(365, PostcardRules.RETENTION_DAYS)
    }

    // ------------------------------------------------------------------- waveform

    @Test
    fun `an empty sample set becomes a silent waveform of the right size`() {
        val waveform = PostcardRules.waveformFrom(emptyList())
        assertEquals(PostcardRules.WAVEFORM_BUCKETS, waveform.size)
        assertTrue("silence is all zeros", waveform.all { it == 0 })
        assertEquals(32, PostcardRules.WAVEFORM_BUCKETS)
        assertEquals(16, PostcardRules.WAVEFORM_LEVELS)
        assertEquals(4, PostcardRules.waveformFrom(emptyList(), buckets = 4).size)
        assertEquals("a zero bucket request still yields one bucket", 1, PostcardRules.waveformFrom(listOf(5), buckets = 0).size)
    }

    @Test
    fun `resampling keeps the peak at the top level and stays in range`() {
        val samples = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
        val waveform = PostcardRules.waveformFrom(samples, buckets = 4)
        assertEquals(4, waveform.size)
        assertEquals("the loudest window maps to the top level", PostcardRules.WAVEFORM_LEVELS - 1, waveform.max())
        assertTrue("every bucket is in 0..15", waveform.all { it in 0 until PostcardRules.WAVEFORM_LEVELS })
        assertTrue("a silent sample set is all zero", PostcardRules.waveformFrom(listOf(0, 0, 0, 0)).all { it == 0 })
        assertTrue("negative peaks are measured by magnitude", PostcardRules.waveformFrom(listOf(-100, 100)).max() == 15)
    }

    @Test
    fun `waveforms round-trip and corrupt values decode to empty`() {
        val buckets = listOf(0, 1, 15, 7, 3)
        val encoded = PostcardRules.encodeWaveform(buckets)
        assertTrue("the format is versioned", encoded.startsWith("v1:"))
        assertEquals(buckets, PostcardRules.decodeWaveform(encoded))
        assertEquals(
            "out-of-range values clamp on encode",
            listOf(0, 15),
            PostcardRules.decodeWaveform(PostcardRules.encodeWaveform(listOf(-4, 99))),
        )
        assertTrue(PostcardRules.decodeWaveform("").isEmpty())
        assertTrue(PostcardRules.decodeWaveform("foreign:1,2").isEmpty())
        assertTrue(PostcardRules.decodeWaveform("v1:").isEmpty())
        assertTrue("a bad hex token invalidates the whole value", PostcardRules.decodeWaveform("v1:0,z,3").isEmpty())
        assertTrue(PostcardRules.decodeWaveform("v1:0,11,3").isEmpty())
    }

    // --------------------------------------------------------------------- labels

    @Test
    fun `duration labels are minute second and clamped at zero`() {
        assertEquals("0:00", PostcardRules.durationLabel(-5_000L))
        assertEquals("0:00", PostcardRules.durationLabel(0L))
        assertEquals("0:00", PostcardRules.durationLabel(999L))
        assertEquals("0:01", PostcardRules.durationLabel(1_000L))
        assertEquals("0:07", PostcardRules.durationLabel(7_000L))
        assertEquals("0:30", PostcardRules.durationLabel(30_000L))
        assertEquals("1:01", PostcardRules.durationLabel(61_000L))
    }

    @Test
    fun `remaining time is clamped against a backwards clock`() {
        assertEquals(5_000L, PostcardRules.remainingMs(1_000L, 1_000L, 5_000L))
        assertEquals(2_000L, PostcardRules.remainingMs(1_000L, 4_000L, 5_000L))
        assertEquals(
            "a backwards clock yields zero elapsed, so the whole clip is still remaining",
            5_000L,
            PostcardRules.remainingMs(10_000L, 1_000L, 5_000L),
        )
        assertEquals(0L, PostcardRules.remainingMs(0L, 99_999L, 5_000L))
        assertEquals(0L, PostcardRules.remainingMs(0L, 0L, -5L))
    }

    @Test
    fun `retention never expires an unreadable creation time`() {
        val retentionMs = PostcardRules.RETENTION_DAYS * 24L * 60L * 60L * 1_000L
        assertFalse("a zero timestamp is never expired", PostcardRules.isExpired(0L, Long.MAX_VALUE))
        assertFalse("negative timestamps are never expired", PostcardRules.isExpired(-5L, 100L))
        assertFalse(PostcardRules.isExpired(1_000L, 1_000L + retentionMs))
        assertTrue(PostcardRules.isExpired(1_000L, 1_001L + retentionMs))
        assertFalse("a future creation time is not expired", PostcardRules.isExpired(10_000L, 1_000L))
    }

    @Test
    fun `a postcard defaults to an unopened caption-less row`() {
        val postcard = Postcard(
            id = "p1",
            kind = PostcardKind.VOICE,
            durationMs = 5_000L,
            mediaPath = "/postcards/p1.m4a",
        )
        assertEquals(PostcardKind.VOICE, postcard.kind)
        assertEquals("", postcard.caption)
        assertTrue(postcard.waveform.isEmpty())
        assertNull(postcard.openedAtMs)
        assertNull(postcard.thumbPath)
        assertEquals(0L, postcard.createdAt)
        assertEquals(200, PostcardRules.CAPTION_MAX)
    }
}
