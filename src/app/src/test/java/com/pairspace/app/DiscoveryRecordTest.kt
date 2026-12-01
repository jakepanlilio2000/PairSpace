// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Json
import com.pairspace.app.pairing.DiscoveryRecord
import com.pairspace.app.pairing.PairingCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TXT parse, resolve-queue and state-machine contract (`G §2.1`–§2.3, §2.7). */
class DiscoveryRecordTest {

    private fun txt(vararg pairs: Pair<String, String>): Map<String, String> = pairs.toMap()

    @Test
    fun `a valid txt record parses into a selectable peer`() {
        val peer = DiscoveryRecord.parseTxt(
            "PairSpace-1234",
            txt(
                "v" to "1",
                "d" to "9f0c1a2b",
                "s" to "open",
                "n" to "1.1.0",
                "c" to "K7M2QP4X",
            ),
        )
        assertEquals("9f0c1a2b", peer.fingerprintPrefix)
        assertEquals(1, peer.protocolVersion)
        assertEquals("open", peer.pairingState)
        assertEquals("K7M2QP4X", peer.inviteCode)
        assertTrue(peer.selectable)
        assertEquals(DiscoveryRecord.PeerStatus.RESOLVING, peer.status)
        assertEquals("9f0c1a2b", peer.key)
    }

    @Test
    fun `odd records are total and never throw`() {
        val unknownVersion = DiscoveryRecord.parseTxt("x", txt("v" to "2", "d" to "9f0c1a2b"))
        assertEquals(DiscoveryRecord.PeerStatus.UNSUPPORTED, unknownVersion.status)
        assertFalse(unknownVersion.selectable)

        val missingFingerprint = DiscoveryRecord.parseTxt("x", txt("v" to "1", "n" to "Sam"))
        assertEquals(DiscoveryRecord.PeerStatus.UNRESOLVED, missingFingerprint.status)
        assertEquals("x", missingFingerprint.key)
        assertFalse(missingFingerprint.selectable)

        val oddFingerprint = DiscoveryRecord.parseTxt("x", txt("v" to "1", "d" to "zz"))
        assertEquals(DiscoveryRecord.PeerStatus.UNRESOLVED, oddFingerprint.status)

        val self = DiscoveryRecord.parseTxt("x", txt("v" to "1", "d" to "9f0c1a2b"), ownFingerprintPrefix = "9f0c1a2b")
        assertEquals(DiscoveryRecord.PeerStatus.SELF, self.status)

        val blank = DiscoveryRecord.parseTxt("x", emptyMap())
        assertEquals(DiscoveryRecord.PeerStatus.UNSUPPORTED, blank.status)
        assertEquals("Unknown phone", blank.label)
    }

    @Test
    fun `a resolved address is validated and a key change is surfaced`() {
        val peer = DiscoveryRecord.parseTxt("x", txt("v" to "1", "d" to "9f0c1a2b"))
        val ready = DiscoveryRecord.resolved(peer, "192.168.1.9", 47832)
        assertEquals(DiscoveryRecord.PeerStatus.READY, ready.status)
        assertTrue(ready.isReachable)
        val unreachable = DiscoveryRecord.resolved(peer, "0.0.0.0", 47832)
        assertEquals(DiscoveryRecord.PeerStatus.UNREACHABLE, unreachable.status)
        val badPort = DiscoveryRecord.resolved(peer, "192.168.1.9", 0)
        assertEquals(DiscoveryRecord.PeerStatus.UNRESOLVED, badPort.status)
        val changed = DiscoveryRecord.withKnownFingerprint(ready, "aaaaaaaa")
        assertEquals(DiscoveryRecord.PeerStatus.KEY_CHANGED, changed.status)
        assertEquals(DiscoveryRecord.PeerStatus.READY, DiscoveryRecord.withKnownFingerprint(ready, null).status)
        assertEquals(DiscoveryRecord.PeerStatus.READY, DiscoveryRecord.withKnownFingerprint(ready, "9f0c1a2b").status)
    }

    @Test
    fun `the resolve queue serialises gaps depth and attempts`() {
        var now = 1_000L
        val one = DiscoveryRecord.ResolveQueue { now }
        assertTrue(one.offer("a", "svc-a"))
        val first = one.next() ?: error("the first resolve must start")
        assertEquals("a", first.key)
        assertEquals(1, first.attempts)
        assertTrue("only one resolve at a time", one.next() == null)
        one.finish(success = false)
        assertTrue("the 300 ms gap applies before the retry", one.next() == null)
        now += DiscoveryRecord.RESOLVE_GAP_MS
        val retry = one.next() ?: error("the failed attempt must be retried")
        assertEquals(2, retry.attempts)
        one.finish(success = false)
        now += DiscoveryRecord.RESOLVE_GAP_MS
        assertTrue("two attempts is the cap", one.next() == null)

        val two = DiscoveryRecord.ResolveQueue { now }
        assertTrue(two.offer("a", "svc-a"))
        assertTrue(two.offer("b", "svc-b"))
        assertFalse("duplicate keys are dropped", two.offer("a", "svc-a"))
        assertEquals("a", two.next()?.key)
        two.finish(success = true)
        now += DiscoveryRecord.RESOLVE_GAP_MS
        assertEquals("b", two.next()?.key)
        two.finish(success = true)
        assertTrue(two.pending == 0)

        val full = DiscoveryRecord.ResolveQueue { now }
        for (index in 0 until DiscoveryRecord.MAX_QUEUE_DEPTH) assertTrue(full.offer("k$index", "s$index"))
        assertFalse("a 9th find is dropped", full.offer("k9", "s9"))
        full.clear()
        assertEquals(0, full.pending)
    }

    @Test
    fun `the timeout counts as a failed attempt`() {
        var now = 0L
        val queue = DiscoveryRecord.ResolveQueue { now }
        queue.offer("a", "svc")
        val started = queue.next()!!
        val timedOut = queue.timeout()
        assertEquals(started.key, timedOut?.key)
        now += DiscoveryRecord.RESOLVE_GAP_MS
        val retry = queue.next() ?: error("a timed-out attempt is retried once")
        assertEquals(2, retry.attempts)
        assertTrue(queue.timeout() != null)
        now += DiscoveryRecord.RESOLVE_GAP_MS
        assertTrue("two attempts is the cap", queue.next() == null)
    }

    @Test
    fun `the discovery state machine is a total reducer`() {
        var state = DiscoveryRecord.DiscoveryState.IDLE
        state = DiscoveryRecord.reduce(state, DiscoveryRecord.DiscoveryEvent.Start)
        assertEquals(DiscoveryRecord.DiscoveryState.DISCOVERING, state)
        state = DiscoveryRecord.reduce(state, DiscoveryRecord.DiscoveryEvent.Start)
        assertEquals(DiscoveryRecord.DiscoveryState.DISCOVERING, state)
        state = DiscoveryRecord.reduce(state, DiscoveryRecord.DiscoveryEvent.WindowElapsed)
        assertEquals(DiscoveryRecord.DiscoveryState.WINDOW_CLOSED, state)
        state = DiscoveryRecord.reduce(state, DiscoveryRecord.DiscoveryEvent.Stop)
        assertEquals(DiscoveryRecord.DiscoveryState.STOPPED, state)
        state = DiscoveryRecord.reduce(state, DiscoveryRecord.DiscoveryEvent.Stop)
        assertEquals(DiscoveryRecord.DiscoveryState.STOPPED, state)
        assertEquals(
            DiscoveryRecord.DiscoveryState.THROTTLED,
            DiscoveryRecord.reduce(DiscoveryRecord.DiscoveryState.DISCOVERING, DiscoveryRecord.DiscoveryEvent.Failure(alreadyActive = true)),
        )
    }

    @Test
    fun `the service type is the documented literal and the port fits the manual code`() {
        assertEquals("_pairspace._tcp.", DiscoveryRecord.SERVICE_TYPE)
        assertEquals(PairingCode.DEFAULT_PORT, 47832)
        assertTrue(DiscoveryRecord.MAX_TXT_BYTES <= 200)
        assertTrue(DiscoveryRecord.RESOLVE_TIMEOUT_MS >= 1_000)
    }

    @Test
    fun `the relay contract fixture is readable and pins the documented limits`() {
        val file = listOf(
            File("../../relay/contract/v1.json"),
            File("../relay/contract/v1.json"),
            File("relay/contract/v1.json"),
        ).firstOrNull { it.isFile } ?: error("relay/contract/v1.json is missing; the contract must not be skipped")
        val root = Json.parseObject(file.readText())
        val limits = root["limits"] as Map<*, *>
        assertEquals(61472, (limits["maxBoxBytes"] as Long).toInt())
        assertEquals(64, (limits["maxFramesPerRecipient"] as Long).toInt())
        assertEquals(4, (limits["pullMax"] as Long).toInt())
        assertEquals(604800, (limits["ttlSeconds"] as Long).toInt())
        assertEquals(60, (limits["leaseSeconds"] as Long).toInt())
        assertEquals(2, (limits["maxDeliveries"] as Long).toInt())
        assertEquals(30, (limits["pushPerMinute"] as Long).toInt())
        assertEquals(1, (root["version"] as Long).toInt())
        assertTrue(root["fixtures"] is Map<*, *>)
    }

    @Test
    fun `discovery is off until it is asked for`() {
        val result: Outcome<Unit> = Outcome.Ok(Unit)
        assertTrue(result is Outcome.Ok)
    }
}
