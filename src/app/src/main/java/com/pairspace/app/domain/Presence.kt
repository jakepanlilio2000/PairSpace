// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import com.pairspace.app.core.Validation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A partner position as the Places tab and the Love Map render it.
 *
 * [simulated] is part of the type on purpose: this build has no second device and no partner
 * backend by default, so the demo partner position is deterministic and *always* labelled
 * simulated in the UI. A remote fix (when a server is configured) can set it to `false`.
 */
data class PartnerPresence(
    val latitude: Double,
    val longitude: Double,
    val activity: ActivityKind = ActivityKind.UNKNOWN,
    val updatedAtMs: Long = 0L,
    val simulated: Boolean = true,
)

/**
 * Deterministic local demo partner. Pure (no Android imports, no clock, no random), so the
 * distance card shows the same position on every re-render and survives process death
 * without any new database table.
 *
 * Motion model: a seed-derived bearing and a 1.2–8.5 km base distance from the anchor, plus a
 * slow 60 m drift every [DRIFT_STEP_MS]. Every 90 s the demonstrative activity label cycles
 * through resting/walking/running/cycling/driving, classified through
 * [ActivityLabel.fromSpeed] so the label can never disagree with the simulated speed.
 */
object PresenceSimulator {

    /** How often the demo partner moves one 60 m step and re-labels its activity. */
    const val DRIFT_STEP_MS = 90_000L

    /**
     * Default sampling cadence of [routePosition]: one demo step per Live-Travel tick.
     * The screens pass their persisted cadence (`MapStyleStore.liveIntervalMs`) instead.
     */
    const val ROUTE_TICK_MS = 10_000L

    private const val METERS_PER_DEGREE = 111_320.0
    private const val MIN_BASE_METERS = 1_200.0
    private const val RANGE_METERS = 7_300L
    private const val DRIFT_STEPS = 12L
    private const val DRIFT_STEP_METERS = 60.0
    private const val DEFAULT_LATITUDE = 48.8566
    private const val DEFAULT_LONGITUDE = 2.3522

    /**
     * Continuous demo route (Live Travel): the partner circles a small closed loop around the
     * deterministic base point. [routePosition] is not bucketed like [partnerLocation], so every
     * Live-Travel tick moves the marker instead of repainting an identical dot.
     */
    private const val ROUTE_LOOP_METERS = 1_200.0

    /** Demo driving speed in m/s; along the loop one tick moves 40-110 m depending on cadence. */
    private const val ROUTE_SPEED_MPS = 9.5

    /** Fractional speed swing around [ROUTE_SPEED_MPS]; keeps the motion smooth but varied. */
    private const val ROUTE_SPEED_SWING = 0.12

    private const val TWO_PI = 2.0 * PI

    /**
     * The partner position at [nowMs] for [seed] (use the couple id so a couple always gets
     * the same demo partner). Anchored near [anchorLatitude]/[anchorLongitude] when they are
     * valid — callers pass the user's own latest fix so the distance is couple-sized (a few
     * km) instead of intercontinental.
     */
    fun partnerLocation(
        nowMs: Long,
        seed: String,
        anchorLatitude: Double = DEFAULT_LATITUDE,
        anchorLongitude: Double = DEFAULT_LONGITUDE,
    ): PartnerPresence {
        val anchorLat = if (Validation.latitudeInRange(anchorLatitude)) anchorLatitude else DEFAULT_LATITUDE
        val anchorLon = if (Validation.longitudeInRange(anchorLongitude)) anchorLongitude else DEFAULT_LONGITUDE
        val hash = hash(seed)
        val bearing = Math.toRadians(Math.floorMod(hash, 360L).toDouble())
        val baseMeters = MIN_BASE_METERS + Math.floorMod(hash / 7L, RANGE_METERS).toDouble()
        val drift = Math.floorMod(nowMs / DRIFT_STEP_MS, DRIFT_STEPS).toDouble() * DRIFT_STEP_METERS
        val metres = baseMeters + drift
        val north = metres * cos(bearing)
        val east = metres * sin(bearing)
        val latitude = Geo.clampLatitude(anchorLat + north / METERS_PER_DEGREE)
        val longitudeScale = (METERS_PER_DEGREE * cos(Math.toRadians(anchorLat))).coerceAtLeast(1_000.0)
        val longitude = Geo.clampLongitude(anchorLon + east / longitudeScale)
        return PartnerPresence(
            latitude = latitude,
            longitude = longitude,
            activity = simulatedActivity(nowMs, seed),
            updatedAtMs = (nowMs / DRIFT_STEP_MS) * DRIFT_STEP_MS,
            simulated = true,
        )
    }

    /**
     * Continuous demo route used by Live Travel: a small closed loop around the deterministic
     * base point of [partnerLocation], sampled at [nowMs]. Unlike [partnerLocation] this is
     * **not** bucketed on the 90 s drift step, so every Live-Travel tick visibly moves the
     * partner marker instead of repainting an identical dot (gap 2b/2c).
     *
     * Properties kept from the simulator contract:
     * * pure/deterministic — same `(nowMs, seed, anchor, tickMs)` always yields the same fix
     *   (no clock, no random, no Android imports);
     * * valid — the anchor falls back exactly like [partnerLocation] and the result is always
     *   inside the legal latitude/longitude ranges;
     * * smooth — the position is interpolated along the loop with a periodic speed profile
     *   (`v = ROUTE_SPEED_MPS * (1 + swing * cos(2π·phase))`), and the loop closes exactly
     *   (phase 0 and phase 1 are the same point), so there is no sawtooth jump-back after
     *   18 minutes like the old 12-step drift;
     * * labelled — [PartnerPresence.activity] comes from [ActivityLabel.fromSpeed] of the
     *   instantaneous simulated speed, so the badge can never contradict the motion.
     *
     * [tickMs] is the screen's persisted Live-Travel cadence: it buckets `updatedAtMs` (so
     * "just now"/"x s ago" agrees with the tick that was drawn) and keeps the model stable for
     * a given time bucket. It never changes the path.
     */
    fun routePosition(
        nowMs: Long,
        seed: String,
        anchorLatitude: Double = DEFAULT_LATITUDE,
        anchorLongitude: Double = DEFAULT_LONGITUDE,
        tickMs: Long = ROUTE_TICK_MS,
    ): PartnerPresence {
        val anchorLat = if (Validation.latitudeInRange(anchorLatitude)) anchorLatitude else DEFAULT_LATITUDE
        val anchorLon = if (Validation.longitudeInRange(anchorLongitude)) anchorLongitude else DEFAULT_LONGITUDE
        val hash = hash(seed)
        val bearing = Math.toRadians(Math.floorMod(hash, 360L).toDouble())
        val baseMeters = MIN_BASE_METERS + Math.floorMod(hash / 7L, RANGE_METERS).toDouble()
        // Closed loop: once around in LOOP_METERS at the demo speed (about two minutes).
        val loopPeriodMs = (ROUTE_LOOP_METERS / ROUTE_SPEED_MPS * 1000.0).toLong().coerceAtLeast(1L)
        val cycle = Math.floorDiv(nowMs, loopPeriodMs)
        val phase = (nowMs - cycle * loopPeriodMs).toDouble() / loopPeriodMs
        // `phase + swing * sin(2π·phase) / 2π` is strictly increasing (swing < 1), starts at 0,
        // ends at exactly 1 and its derivative is the smooth speed profile; because sin(2π) = 0
        // the wrap point is continuous instead of the old sawtooth reset.
        val along = ROUTE_LOOP_METERS * (phase + ROUTE_SPEED_SWING * sin(TWO_PI * phase) / TWO_PI)
        val radius = ROUTE_LOOP_METERS / TWO_PI
        val angle = TWO_PI * along / ROUTE_LOOP_METERS
        val metresNorth = baseMeters * cos(bearing) + radius * cos(angle)
        val metresEast = baseMeters * sin(bearing) + radius * sin(angle)
        val latitude = Geo.clampLatitude(anchorLat + metresNorth / METERS_PER_DEGREE)
        val longitudeScale = (METERS_PER_DEGREE * cos(Math.toRadians(anchorLat))).coerceAtLeast(1_000.0)
        val longitude = Geo.clampLongitude(anchorLon + metresEast / longitudeScale)
        val speed = ROUTE_SPEED_MPS * (1.0 + ROUTE_SPEED_SWING * cos(TWO_PI * phase))
        val bucketMs = tickMs.coerceAtLeast(1L)
        return PartnerPresence(
            latitude = latitude,
            longitude = longitude,
            activity = ActivityLabel.fromSpeed(speed),
            updatedAtMs = Math.floorDiv(nowMs, bucketMs) * bucketMs,
            simulated = true,
        )
    }

    /** Deterministic demo activity label, advancing on the same 90 s bucket as the drift. */
    fun simulatedActivity(nowMs: Long, seed: String): ActivityKind {
        val bucket = Math.floorMod(nowMs / DRIFT_STEP_MS + hash(seed), 6L).toInt()
        val speedMps = when (bucket) {
            0 -> 0.0
            1 -> 1.2
            2 -> 2.4
            3 -> 5.4
            4 -> 12.0
            else -> 0.9
        }
        return ActivityLabel.fromSpeed(speedMps)
    }

    /** Haversine distance, delegated to [Geo] so there is exactly one implementation. */
    fun distanceMeters(
        aLatitude: Double,
        aLongitude: Double,
        bLatitude: Double,
        bLongitude: Double,
    ): Double = Geo.distanceMeters(aLatitude, aLongitude, bLatitude, bLongitude)

    /**
     * Distance self→partner, or `null` when either side is missing or outside the valid
     * coordinate ranges. Keeps NaN/Infinity (and the "2147483647 km" rendering it would
     * cause through [Geo.formatDistance]) out of the UI.
     */
    fun safeDistanceMeters(self: LocationPoint?, partner: PartnerPresence?): Double? {
        if (self == null || partner == null) return null
        if (!Validation.latitudeInRange(self.latitude) || !Validation.longitudeInRange(self.longitude)) return null
        if (!Validation.latitudeInRange(partner.latitude) || !Validation.longitudeInRange(partner.longitude)) return null
        return distanceMeters(self.latitude, self.longitude, partner.latitude, partner.longitude)
            .takeIf { it.isFinite() && it >= 0.0 }
    }

    /**
     * Unit formatting that reuses [Geo.formatDistance] but refuses non-finite/negative input
     * (the shared helper maps `+Infinity` to "2147483647 km" and a test pins that behaviour).
     */
    fun formatDistance(meters: Double): String {
        if (!meters.isFinite() || meters < 0.0) return "—"
        return Geo.formatDistance(meters)
    }

    private fun hash(seed: String): Long = seed.hashCode().toLong()
}


