// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.Geo
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.PartnerPresence
import com.pairspace.app.domain.PresenceSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the distance card / map marker (feature item 1, `domain/Presence.kt`).
 *
 * The demo partner is generated locally (no backend), so the properties that matter are:
 * same `(now, seed, anchor)` → same position; a 90 s step moves the marker by ~60 m (never a
 * teleport); coordinates are always finite and inside the legal latitude/longitude ranges;
 * `distanceMeters` is exactly [Geo.distanceMeters]; and `safeDistanceMeters` refuses every
 * input that would render as `NaN` / `2147483647 km`.
 */
class PresenceTest {

    private val now = 1_800_000_000_000L // exactly on a PresenceSimulator.DRIFT_STEP_MS boundary
    private val seed = "couple-1"

    private fun presence(nowMs: Long = now, seedValue: String = seed): PartnerPresence =
        PresenceSimulator.partnerLocation(nowMs, seedValue)

    private fun metresBetween(a: PartnerPresence, b: PartnerPresence): Double =
        PresenceSimulator.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)

    // --------------------------------------------------------------------- determinism

    @Test
    fun `partner location is deterministic for the same now and seed`() {
        assertEquals(presence(), presence())
        assertEquals(presence(now + 12_345, "abc"), presence(now + 12_345, "abc"))
        assertEquals(presence().updatedAtMs, presence().updatedAtMs)
        assertEquals(presence().simulated, true)
    }

    @Test
    fun `a different seed gives a different demo partner`() {
        val a = presence(seedValue = "couple-1")
        val b = presence(seedValue = "couple-2")
        assertNotEquals("different couples must not get the same demo partner", a, b)
        assertNotEquals(a.latitude to a.longitude, b.latitude to b.longitude)
    }

    @Test
    fun `partner location is stable inside one 90 second bucket`() {
        assertEquals(presence(now), presence(now + 89_999))
        assertEquals(presence(now).updatedAtMs, presence(now + 89_999).updatedAtMs)
    }

    // --------------------------------------------------------------------------- drift

    @Test
    fun `partner location drifts about sixty metres per step`() {
        val base = presence(now)
        val oneStep = presence(now + PresenceSimulator.DRIFT_STEP_MS)
        assertEquals("one 90 s step moves the marker by the documented 60 m", 60.0, metresBetween(base, oneStep), 2.0)

        // Three consecutive steps stay in the same 12-step window (no wrap-around here).
        val threeSteps = presence(now + 3 * PresenceSimulator.DRIFT_STEP_MS)
        assertEquals("three steps drift 180 m", 180.0, metresBetween(base, threeSteps), 5.0)
    }

    @Test
    fun `drift is slow relative to a day`() {
        val later = presence(now + 86_400_000)
        val drift = metresBetween(presence(now), later)
        assertTrue("a day of drift must stay under 1 km, was $drift m", drift in 0.0..1_000.0)
    }

    // ------------------------------------------------------------------ validity / no NaN

    @Test
    fun `partner coordinates are always finite and in range`() {
        val seeds = listOf("", "a", "couple-1", "x".repeat(120), "seed with spaces")
        val offsets = listOf(0L, 90_000L, 86_400_000L, 365 * 86_400_000L, -1L)
        for (s in seeds) {
            for (offset in offsets) {
                val p = PresenceSimulator.partnerLocation(now + offset, s)
                assertTrue("latitude NaN/Inf for seed '$s'", p.latitude.isFinite())
                assertTrue("longitude NaN/Inf for seed '$s'", p.longitude.isFinite())
                assertTrue("latitude out of range: ${p.latitude}", p.latitude in -90.0..90.0)
                assertTrue("longitude out of range: ${p.longitude}", p.longitude in -180.0..180.0)
                assertTrue("demo partner must be labelled simulated", p.simulated)
                assertTrue(
                    "updatedAtMs must be bucket aligned, was ${p.updatedAtMs}",
                    p.updatedAtMs % PresenceSimulator.DRIFT_STEP_MS == 0L,
                )
                assertTrue("updatedAtMs must not be in the future", p.updatedAtMs <= now + offset)
            }
        }
    }

    @Test
    fun `invalid anchor coordinates fall back to the default location`() {
        val fallback = PresenceSimulator.partnerLocation(now, seed, Double.NaN, Double.NaN)
        val default = PresenceSimulator.partnerLocation(now, seed)
        assertEquals("NaN anchor must fall back to the default anchor", default, fallback)

        val outOfRange = PresenceSimulator.partnerLocation(now, seed, 200.0, 1_000.0)
        assertEquals("out-of-range anchor must fall back to the default anchor", default, outOfRange)
    }

    @Test
    fun `demo partner is couple-sized distance from the anchor`() {
        for (s in listOf("couple-1", "couple-2", "partner-local")) {
            val p = presence(seedValue = s)
            val fromAnchor = PresenceSimulator.distanceMeters(
                48.8566, 2.3522, p.latitude, p.longitude,
            )
            assertTrue("demo distance must be a few km, was $fromAnchor m", fromAnchor in 1_000.0..10_000.0)
        }
    }

    // ------------------------------------------------------------------------ distance

    @Test
    fun `distance matches the shared haversine implementation`() {
        val aLat = 48.8566
        val aLon = 2.3522
        val bLat = 51.5074
        val bLon = -0.1278
        val expected = Geo.distanceMeters(aLat, aLon, bLat, bLon)
        assertEquals(expected, PresenceSimulator.distanceMeters(aLat, aLon, bLat, bLon), 1e-9)
        // Known sanity band: Paris -> London is ~343-344 km.
        assertTrue("Paris-London distance out of band: $expected", expected in 340_000.0..347_000.0)
        assertEquals("the same point is zero metres", 0.0, PresenceSimulator.distanceMeters(aLat, aLon, aLat, aLon), 1e-9)
    }

    @Test
    fun `distance is finite for every simulated position`() {
        for (offset in listOf(0L, 90_000L, 86_400_000L)) {
            val p = presence(now + offset)
            val d = PresenceSimulator.distanceMeters(48.8566, 2.3522, p.latitude, p.longitude)
            assertTrue("distance NaN/Inf: $d", d.isFinite())
            assertTrue("distance negative: $d", d >= 0.0)
        }
    }

    @Test
    fun `safe distance rejects missing and invalid positions`() {
        val valid = presence()
        val self = LocationPoint(id = "self", latitude = 48.8566, longitude = 2.3522)
        assertNull(PresenceSimulator.safeDistanceMeters(null, valid))
        assertNull(PresenceSimulator.safeDistanceMeters(self, null))
        assertNull(PresenceSimulator.safeDistanceMeters(null, null))

        val badLat = self.copy(latitude = 91.0)
        assertNull(PresenceSimulator.safeDistanceMeters(badLat, valid))
        val badLon = self.copy(longitude = Double.NaN)
        assertNull(PresenceSimulator.safeDistanceMeters(badLon, valid))
        val badPartner = valid.copy(latitude = Double.POSITIVE_INFINITY)
        assertNull(PresenceSimulator.safeDistanceMeters(self, badPartner))
    }

    @Test
    fun `safe distance equals the direct distance when both are valid`() {
        val self = LocationPoint(id = "self", latitude = 48.8566, longitude = 2.3522)
        val partner = presence()
        val safe = PresenceSimulator.safeDistanceMeters(self, partner)
        val direct = PresenceSimulator.distanceMeters(self.latitude, self.longitude, partner.latitude, partner.longitude)
        assertEquals(direct, safe!!, 1e-9)
        assertTrue(safe.isFinite())
    }

    @Test
    fun `format distance refuses non finite values`() {
        assertEquals("—", PresenceSimulator.formatDistance(Double.NaN))
        assertEquals("—", PresenceSimulator.formatDistance(Double.POSITIVE_INFINITY))
        assertEquals("—", PresenceSimulator.formatDistance(Double.NEGATIVE_INFINITY))
        assertEquals("—", PresenceSimulator.formatDistance(-1.0))
        assertEquals("0 m", PresenceSimulator.formatDistance(0.0))
        assertEquals("1.5 km", PresenceSimulator.formatDistance(1_500.0))
        assertEquals("12 km", PresenceSimulator.formatDistance(12_000.0))
    }

    // ------------------------------------------------------------------------ activity

    @Test
    fun `simulated activity cycles through five real kinds and never unknown`() {
        val kinds = (0..5).map { PresenceSimulator.simulatedActivity(now + it * 90_000L, seed) }
        assertEquals(6, kinds.size)
        assertTrue("simulation must never report UNKNOWN: $kinds", kinds.none { it == ActivityKind.UNKNOWN })
        assertEquals(
            "the six buckets cover the five demo activities",
            setOf(
                ActivityKind.STILL,
                ActivityKind.WALKING,
                ActivityKind.RUNNING,
                ActivityKind.CYCLING,
                ActivityKind.DRIVING,
            ),
            kinds.toSet(),
        )
    }

    @Test
    fun `presence carries the same activity the simulator reports`() {
        for (offset in 0L..5L) {
            val at = now + offset * 90_000L
            val p = presence(at)
            assertEquals(PresenceSimulator.simulatedActivity(at, seed), p.activity)
            assertTrue("activity must be a real kind at bucket $offset", p.activity != ActivityKind.UNKNOWN)
        }
    }
}



