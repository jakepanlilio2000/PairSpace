// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.ActivityLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the movement badge (feature item 2, `domain/Activity.kt`).
 *
 * Thresholds pinned by the file's own documented table:
 * `null`/NaN/±Infinity/negative → UNKNOWN; `< 0.4` STILL; `< 1.8` WALKING; `< 3.5` RUNNING;
 * `< 8.0` CYCLING; `>= 8.0` DRIVING. Unknown input must never be guessed as "Resting".
 */
class ActivityLabelTest {

    @Test
    fun `null and non finite speeds are unknown`() {
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(null))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(Double.NaN))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(Double.POSITIVE_INFINITY))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(Double.NEGATIVE_INFINITY))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(-0.1))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromSpeed(-42.0))
    }

    @Test
    fun `documented sample speeds classify as expected`() {
        assertEquals(ActivityKind.STILL, ActivityLabel.fromSpeed(0.0))
        assertEquals(ActivityKind.WALKING, ActivityLabel.fromSpeed(1.0))
        assertEquals(ActivityKind.RUNNING, ActivityLabel.fromSpeed(3.0))
        assertEquals(ActivityKind.CYCLING, ActivityLabel.fromSpeed(6.0))
        assertEquals(ActivityKind.DRIVING, ActivityLabel.fromSpeed(15.0))
    }

    @Test
    fun `threshold boundaries belong to the faster bucket`() {
        // Each upper bound is exclusive: 0.4 is already WALKING, 8.0 is already DRIVING.
        assertEquals(ActivityKind.STILL, ActivityLabel.fromSpeed(0.3999))
        assertEquals(ActivityKind.WALKING, ActivityLabel.fromSpeed(0.4))
        assertEquals(ActivityKind.WALKING, ActivityLabel.fromSpeed(1.7999))
        assertEquals(ActivityKind.RUNNING, ActivityLabel.fromSpeed(1.8))
        assertEquals(ActivityKind.RUNNING, ActivityLabel.fromSpeed(3.4999))
        assertEquals(ActivityKind.CYCLING, ActivityLabel.fromSpeed(3.5))
        assertEquals(ActivityKind.CYCLING, ActivityLabel.fromSpeed(7.9999))
        assertEquals(ActivityKind.DRIVING, ActivityLabel.fromSpeed(8.0))
        assertEquals(ActivityKind.DRIVING, ActivityLabel.fromSpeed(120.0))
    }

    @Test
    fun `labels and badges are non empty and stable`() {
        val kinds = ActivityKind.values().toList()
        assertEquals("activity kinds are pinned by PLAN §5", 6, kinds.size)
        assertEquals(
            setOf("STILL", "WALKING", "RUNNING", "DRIVING", "CYCLING", "UNKNOWN"),
            kinds.map { it.name }.toSet(),
        )

        val labels = kinds.map { ActivityLabel.label(it) }
        val badges = kinds.map { ActivityLabel.badge(it) }
        assertEquals("labels must be unique", labels.size, labels.toSet().size)
        assertEquals("badges must be unique", badges.size, badges.toSet().size)
        for ((kind, label) in kinds.zip(labels)) {
            assertTrue("empty label for $kind", label.isNotBlank())
            assertEquals("label for $kind must be stable", label, ActivityLabel.label(kind))
        }
        for ((kind, badge) in kinds.zip(badges)) {
            assertTrue("empty badge for $kind", badge.isNotBlank())
            assertEquals("badge for $kind must be stable", badge, ActivityLabel.badge(kind))
        }
        assertEquals("Unknown", ActivityLabel.label(ActivityKind.UNKNOWN))
        assertEquals("?", ActivityLabel.badge(ActivityKind.UNKNOWN))
    }

    @Test
    fun `fromName parses repository labels and degrades to unknown`() {
        // Repositories.latestActivity() returns a plain enum name; E's HANDOFF maps it this way.
        assertEquals(ActivityKind.WALKING, ActivityLabel.fromName("WALKING"))
        assertEquals(ActivityKind.STILL, ActivityLabel.fromName("STILL"))
        assertEquals(ActivityKind.DRIVING, ActivityLabel.fromName("DRIVING"))
        assertEquals(ActivityKind.RUNNING, ActivityLabel.fromName("running"))
        assertEquals(ActivityKind.CYCLING, ActivityLabel.fromName(" Cycling "))
    }

    @Test
    fun `fromName rejects blank legacy and junk values`() {
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromName(null))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromName(""))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromName("   "))
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromName("IN_VEHICLE")) // Play Services legacy value
        assertEquals(ActivityKind.UNKNOWN, ActivityLabel.fromName("TILTING"))
    }

    @Test
    fun `classification never disagrees with the rendered label`() {
        for (mps in listOf(0.0, 0.4, 1.0, 1.8, 3.0, 3.5, 6.0, 8.0, 15.0)) {
            val kind = ActivityLabel.fromSpeed(mps)
            val label = ActivityLabel.label(kind)
            assertNotEquals("a real speed must not render as Unknown: $mps", "Unknown", label)
            assertTrue("label blank for $mps", label.isNotBlank())
        }
        assertEquals("no speed must never look like Resting", "Unknown", ActivityLabel.label(ActivityLabel.fromSpeed(null)))
    }
}



