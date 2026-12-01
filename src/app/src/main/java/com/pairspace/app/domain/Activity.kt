// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * Movement state shown next to the partner marker and on the activity status card.
 *
 * An earlier design used Play Services' `ActivityRecognition` (`Detector`) plus a
 * background foreground-service. This build is framework-only and offline, so the
 * classification comes from [ActivityLabel.fromSpeed] (a fix that carries velocity) or
 * from the accelerometer heuristic in `features/location/ActivityTracker.kt`.
 * `CYCLING` is a first-class value because a remote payload or a step-cadence
 * classifier can report it; speed alone cannot separate cycling from driving.
 */
enum class ActivityKind { STILL, WALKING, RUNNING, DRIVING, CYCLING, UNKNOWN }

/**
 * Pure presentation and classification rules for [ActivityKind]. No Android imports, so the
 * same code runs in the screens and in JVM unit tests.
 */
object ActivityLabel {

    /** Human label used by status rows/cards. */
    fun label(kind: ActivityKind): String = when (kind) {
        ActivityKind.STILL -> "Resting"
        ActivityKind.WALKING -> "Walking"
        ActivityKind.RUNNING -> "Running"
        ActivityKind.DRIVING -> "Driving"
        ActivityKind.CYCLING -> "Cycling"
        ActivityKind.UNKNOWN -> "Unknown"
    }

    /** Single glyph drawn inside the small badge beside a map marker; never an image asset. */
    fun badge(kind: ActivityKind): String = when (kind) {
        ActivityKind.STILL -> "·"
        ActivityKind.WALKING -> "→"
        ActivityKind.RUNNING -> "⇒"
        ActivityKind.DRIVING -> "▲"
        ActivityKind.CYCLING -> "⇢"
        ActivityKind.UNKNOWN -> "?"
    }

    /**
     * Classifies a speed in metres per second.
     *
     * Documented thresholds (the contract unit tests pin):
     * - `null`, NaN, infinite or negative speed → [ActivityKind.UNKNOWN] (nothing is guessed;
     *   a static fix reports no velocity at all and must not look like "Resting");
     * - `< 0.4` m/s → [ActivityKind.STILL];
     * - `< 1.8` m/s → [ActivityKind.WALKING];
     * - `< 3.5` m/s → [ActivityKind.RUNNING];
     * - `< 8.0` m/s → [ActivityKind.CYCLING];
     * - `>= 8.0` m/s → [ActivityKind.DRIVING].
     */
    fun fromSpeed(mps: Double?): ActivityKind {
        if (mps == null || mps.isNaN() || mps.isInfinite() || mps < 0.0) return ActivityKind.UNKNOWN
        return when {
            mps < 0.4 -> ActivityKind.STILL
            mps < 1.8 -> ActivityKind.WALKING
            mps < 3.5 -> ActivityKind.RUNNING
            mps < 8.0 -> ActivityKind.CYCLING
            else -> ActivityKind.DRIVING
        }
    }

    /**
     * Parses a plain enum name (the shape `Repositories.latestActivity()` returns). Unknown,
     * blank or legacy values degrade to [ActivityKind.UNKNOWN] instead of throwing.
     */
    fun fromName(raw: String?): ActivityKind {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ActivityKind.UNKNOWN
        return runCatching { ActivityKind.valueOf(value.uppercase()) }.getOrDefault(ActivityKind.UNKNOWN)
    }
}



