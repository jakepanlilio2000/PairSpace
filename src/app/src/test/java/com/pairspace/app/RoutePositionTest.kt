// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.PartnerPresence
import com.pairspace.app.domain.PresenceSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the continuous demo route used by Live Travel (gap 2b/2c, `domain/Presence.kt`).
 *
 * [PresenceSimulator.routePosition] replaced the 12-step bucketed drift for the *moving* marker:
 * the partner circles a small closed loop around the deterministic base point and is sampled at
 * the screen's tick. The properties pinned here are the ones the map depends on:
 *
 * - deterministic: pure `(nowMs, seed, anchor, tickMs)` → same fix (no clock, no random);
 * - it actually **moves** every 10 s tick (the old bucketing repainted an identical dot), and the
 *   step distance matches the documented demo speed (9.5 m/s ± the 12 % swing);
 * - the loop closes **continuously**: `t` and `t + loopPeriod` are the same point, so there is no
 *   sawtooth jump-back after one lap;
 * - the marker stays in a couple-sized radius of the anchor and in legal coordinates;
 * - the activity label is always DRIVING (the speed never leaves the `>= 8 m/s` class), so the
 *   badge can never contradict the motion;
 * - [PresenceSimulator.partnerLocation] keeps its old 90 s-bucket semantics (regression), which is
 *   exactly why the Live Travel marker uses the route instead.
 *
 * Pure JVM test — no Android imports.
 */
class RoutePositionTest {

    private val now = 1_800_000_000_000L
    private val seed = "couple-route-1"
    private val anchorLat = 48.8566
    private val anchorLon = 2.3522

    private fun route(
        nowMs: Long = now,
        seedValue: String = seed,
        latitude: Double = anchorLat,
        longitude: Double = anchorLon,
        tickMs: Long = PresenceSimulator.ROUTE_TICK_MS,
    ): PartnerPresence = PresenceSimulator.routePosition(
        nowMs = nowMs,
        seed = seedValue,
        anchorLatitude = latitude,
        anchorLongitude = longitude,
        tickMs = tickMs,
    )

    private fun distance(a: PartnerPresence, b: PartnerPresence): Double =
        PresenceSimulator.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)

    private fun metresFromAnchor(p: PartnerPresence): Double =
        PresenceSimulator.distanceMeters(anchorLat, anchorLon, p.latitude, p.longitude)

    /**
     * Detects the closed-loop period from the model itself: the only positive offset that maps the
     * position onto itself is one full lap (~126 s for the documented 1.2 km loop at 9.5 m/s).
     */
    private fun loopPeriodMs(): Long {
        val base = route()
        for (period in 100_000L..200_000L) {
            val moved = route(now + period)
            if (moved.latitude == base.latitude && moved.longitude == base.longitude) return period
        }
        error("routePosition does not close its loop inside 100-200 s")
    }

    // ------------------------------------------------------------------- determinism

    @Test
    fun `the route position is deterministic for the same inputs`() {
        assertEquals(route(), route())
        assertEquals(route(now + 4_321), route(now + 4_321))
        assertEquals("the demo partner is always labelled simulated", true, route().simulated)
        assertEquals(route(seedValue = "abc"), route(seedValue = "abc"))
    }

    @Test
    fun `a different seed draws a different route`() {
        assertNotEquals(route(seedValue = "couple-route-1"), route(seedValue = "couple-route-2"))
        assertNotEquals(
            route(seedValue = "couple-route-1").latitude to route(seedValue = "couple-route-1").longitude,
            route(seedValue = "couple-route-2").latitude to route(seedValue = "couple-route-2").longitude,
        )
    }

    @Test
    fun `an invalid anchor falls back to the default anchor`() {
        assertEquals(route(), route(latitude = Double.NaN, longitude = Double.NaN))
        assertEquals(route(), route(latitude = 200.0, longitude = 1_000.0))
    }

    // ---------------------------------------------------------------------- movement

    @Test
    fun `a ten second tick moves the marker instead of repainting the same dot`() {
        val base = route()
        val next = route(now + PresenceSimulator.ROUTE_TICK_MS)
        assertNotEquals(
            "the old bucketed simulator returned the identical position inside one bucket",
            base.latitude to base.longitude,
            next.latitude to next.longitude,
        )
        val moved = distance(base, next)
        assertTrue("one 10 s tick must move at least 60 m, was $moved", moved > 60.0)
        assertTrue("one 10 s tick must stay under 140 m, was $moved", moved < 140.0)
    }

    @Test
    fun `consecutive ticks all move and never repeat a position`() {
        val positions = (0 until 20).map { tick ->
            val p = route(now + tick * PresenceSimulator.ROUTE_TICK_MS)
            p.latitude to p.longitude
        }
        assertEquals("every sampled tick must be distinct", positions.size, positions.toSet().size)
        for (tick in 1 until positions.size) {
            val previous = route(now + (tick - 1) * PresenceSimulator.ROUTE_TICK_MS)
            val current = route(now + tick * PresenceSimulator.ROUTE_TICK_MS)
            val moved = distance(previous, current)
            assertTrue("tick $tick moved an implausible $moved m", moved in 60.0..140.0)
        }
    }

    @Test
    fun `the step distance varies with the documented speed swing`() {
        val steps = (1..12).map { tick ->
            distance(
                route(now + (tick - 1) * PresenceSimulator.ROUTE_TICK_MS),
                route(now + tick * PresenceSimulator.ROUTE_TICK_MS),
            )
        }
        val min = steps.min()
        val max = steps.max()
        assertTrue("the demo speed must vary (min=$min, max=$max)", max - min > 5.0)
        assertTrue("the swing stays inside the documented 12 % band (min=$min, max=$max)", max / min < 1.5)
    }

    // ------------------------------------------------------------------------ geometry

    @Test
    fun `the marker stays in a couple sized radius of the anchor`() {
        val loop = loopPeriodMs()
        for (index in 0 until 64) {
            val p = route(now + loop * index / 32)
            val radius = metresFromAnchor(p)
            assertTrue("route radius must stay couple-sized, was $radius m", radius in 900.0..10_000.0)
        }
    }

    @Test
    fun `route coordinates are always finite and in range`() {
        val loop = loopPeriodMs()
        for (index in 0 until 40) {
            val p = route(now + loop * index / 8)
            assertTrue("latitude not finite: ${p.latitude}", p.latitude.isFinite())
            assertTrue("longitude not finite: ${p.longitude}", p.longitude.isFinite())
            assertTrue("latitude out of range: ${p.latitude}", p.latitude in -90.0..90.0)
            assertTrue("longitude out of range: ${p.longitude}", p.longitude in -180.0..180.0)
            assertTrue("demo partner must be labelled simulated", p.simulated)
        }
    }

    @Test
    fun `the loop closes exactly so there is no sawtooth jump back`() {
        val loop = loopPeriodMs()
        for (offset in listOf(0L, 4_321L, 60_000L, loop - 1)) {
            val before = route(now + offset)
            val after = route(now + offset + loop)
            val jump = distance(before, after)
            assertTrue(
                "t and t+loop must be the same point (offset=$offset, jump=$jump m)",
                jump < 0.5,
            )
        }
    }

    // ------------------------------------------------------------------------ labelling

    @Test
    fun `the route label is always driving`() {
        val loop = loopPeriodMs()
        for (index in 0 until 100) {
            val p = route(now + loop * index / 33)
            assertEquals(
                "the simulated speed (>= 8 m/s) must always classify as DRIVING",
                ActivityKind.DRIVING,
                p.activity,
            )
        }
    }

    // --------------------------------------------------------------------- timestamp

    @Test
    fun `the timestamp is bucketed on the configured tick and never in the future`() {
        val at = now + 7_321L
        val defaultTick = route(at)
        assertEquals(
            "updatedAtMs must be aligned to the 10 s tick",
            0L,
            defaultTick.updatedAtMs % PresenceSimulator.ROUTE_TICK_MS,
        )
        assertEquals(1_800_000_000_000L, defaultTick.updatedAtMs)
        assertTrue("updatedAtMs must not be in the future", defaultTick.updatedAtMs <= at)

        val fiveSecondTick = route(at, tickMs = 5_000L)
        assertEquals(1_800_000_005_000L, fiveSecondTick.updatedAtMs)
    }

    @Test
    fun `the tick only buckets the timestamp and never changes the path`() {
        // 7.3 s into the current 10 s bucket: the 10 s and 5 s buckets disagree, the point does not.
        val at = now + 7_321L
        val tenSeconds = route(at, tickMs = 10_000L)
        val fiveSeconds = route(at, tickMs = 5_000L)
        assertEquals(
            "the rendered point must not depend on the screen cadence",
            tenSeconds.latitude to tenSeconds.longitude,
            fiveSeconds.latitude to fiveSeconds.longitude,
        )
        assertEquals(1_800_000_000_000L, tenSeconds.updatedAtMs)
        assertEquals(1_800_000_005_000L, fiveSeconds.updatedAtMs)
        assertNotEquals(
            "but the 'x s ago' label does",
            tenSeconds.updatedAtMs,
            fiveSeconds.updatedAtMs,
        )
    }

    // --------------------------------------------------- old partnerLocation regression

    @Test
    fun `partner location keeps the old ninety second bucket semantics`() {
        val a = PresenceSimulator.partnerLocation(now, seed, anchorLat, anchorLon)
        val b = PresenceSimulator.partnerLocation(now + 89_999L, seed, anchorLat, anchorLon)
        assertEquals("inside one 90 s bucket the old demo partner is static", a, b)
        assertEquals(
            "the old timestamp is aligned to the 90 s drift step",
            0L,
            a.updatedAtMs % PresenceSimulator.DRIFT_STEP_MS,
        )
        val step = PresenceSimulator.partnerLocation(now + PresenceSimulator.DRIFT_STEP_MS, seed, anchorLat, anchorLon)
        assertEquals(
            "the old demo partner still drifts the documented 60 m per step",
            60.0,
            distance(a, step),
            2.0,
        )
    }

    @Test
    fun `the continuous route is finer than the bucketed partner location`() {
        val tickA = now + 10_000L
        val tickB = now + 20_000L
        assertEquals(
            "partnerLocation is intentionally bucketed (regression pin)",
            PresenceSimulator.partnerLocation(tickA, seed, anchorLat, anchorLon),
            PresenceSimulator.partnerLocation(tickB, seed, anchorLat, anchorLon),
        )
        assertNotEquals(
            "routePosition must move between those same ticks",
            route(tickA).latitude to route(tickA).longitude,
            route(tickB).latitude to route(tickB).longitude,
        )
    }
}


