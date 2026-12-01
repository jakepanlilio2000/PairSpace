// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.pairing.Direction
import com.pairspace.app.features.pairing.PairingCopy
import com.pairspace.app.features.pairing.PeersCopy
import com.pairspace.app.pairing.FakeLanKeySource
import com.pairspace.app.pairing.FakePeerDirectory
import com.pairspace.app.pairing.FrameCodec
import com.pairspace.app.pairing.LanConfig
import com.pairspace.app.pairing.LanError
import com.pairspace.app.pairing.LanFrame
import com.pairspace.app.pairing.LanHandshake
import com.pairspace.app.pairing.LanHello
import com.pairspace.app.pairing.LanKeySchedule
import com.pairspace.app.pairing.LanMode
import com.pairspace.app.pairing.LanSessionKeys
import com.pairspace.app.pairing.LanSocketFactory
import com.pairspace.app.pairing.LanTimeouts
import com.pairspace.app.pairing.LanTransport
import com.pairspace.app.pairing.PairRole
import com.pairspace.app.pairing.PairingCode
import com.pairspace.app.pairing.PairingCrypto
import com.pairspace.app.pairing.PeerInfo
import com.pairspace.app.pairing.PeerHandshake
import com.pairspace.app.pairing.Sas
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM contract of the LAN pairing transport (`pairing/LanTransport.kt`).
 *
 * No emulator and no external network: two real endpoints talk over `127.0.0.1`, and a scripted
 * peer produces the hostile cases (tampered, replayed, oversized and wrong-direction frames) byte
 * for byte. Timeouts are injected through [LanTimeouts], so the handshake/idle paths finish in
 * milliseconds instead of 10 s / 30 s.
 */
class LanTransportTest {

    private val direct = Executor { runnable -> runnable.run() }

    // ------------------------------------------------------------------ PAIR handshake

    @Test
    fun `pair handshake completes on both sides with the same six digit safety code`() {
        val pair = startPair()
        try {
            awaitTrue("both phones should show a safety code") {
                pair.recorderA.sasDigits.isNotEmpty() && pair.recorderB.sasDigits.isNotEmpty()
            }
            val sasA = pair.recorderA.sasDigits.single()
            val sasB = pair.recorderB.sasDigits.single()
            assertEquals("both phones must show the same code", sasA, sasB)
            assertEquals("a safety code is six digits", 6, sasA.length)
            assertTrue("a safety code is digits only", sasA.all { it in '0'..'9' })
            assertEquals(LanTransport.State.AWAITING_SAS, pair.a.state)
            assertEquals(LanTransport.State.AWAITING_SAS, pair.b.state)
            assertTrue("a code is shown exactly once", pair.recorderA.sasDigits.size == 1)
        } finally {
            pair.close()
        }
    }

    @Test
    fun `one confirmation alone does not establish the link`() {
        val pair = startPair()
        try {
            awaitTrue("the safety code must be shown") { pair.recorderA.sasDigits.isNotEmpty() }
            assertEquals(Outcome.Ok(Unit), pair.a.confirmSas())
            Thread.sleep(150)
            assertEquals(
                "a local confirmation alone must not establish the link",
                LanTransport.State.AWAITING_SAS,
                pair.a.state,
            )
            assertTrue(pair.recorderA.established.isEmpty())

            pair.b.confirmSas()
            awaitTrue("both sides should become established") {
                pair.recorderA.established.isNotEmpty() && pair.recorderB.established.isNotEmpty()
            }
            assertEquals("device-b", pair.recorderA.established.single().deviceId)
            assertEquals("device-a", pair.recorderB.established.single().deviceId)
        } finally {
            pair.close()
        }
    }

    @Test
    fun `both sides persist the other phone's device id and the same root keys`() {
        val pair = establishPair()
        try {
            awaitTrue("the pairing should be persisted on both sides") {
                pair.keysA.all().isNotEmpty() && pair.keysB.all().isNotEmpty()
            }
            val storedA = pair.keysA.all().single()
            val storedB = pair.keysB.all().single()
            assertEquals("A stores the peer", "device-b", storedA.deviceId)
            assertEquals("B stores the peer", "device-a", storedB.deviceId)
            assertEquals("A keeps its own role", PairRole.A, storedA.selfRole)
            assertEquals("B keeps its own role", PairRole.B, storedB.selfRole)
            assertEquals(
                "both phones must persist the same 96 bytes of root material",
                storedA.keys.okm().toList(),
                storedB.keys.okm().toList(),
            )
            assertEquals(
                "the stored peer key is an X.509 P-256 key",
                PairingCrypto.PUBLIC_KEY_X509_BYTES,
                storedA.publicKey.size,
            )
        } finally {
            pair.close()
        }
    }

    @Test
    fun `rejection closes both links with sas_rejected and persists nothing`() {
        val pair = startPair()
        try {
            awaitTrue("the safety code must be shown") { pair.recorderA.sasDigits.isNotEmpty() }
            pair.a.rejectSas("The codes did not match")
            awaitTrue("both sides should end with sas_rejected") {
                pair.recorderA.errors.any { it.code == LanError.SAS_REJECTED } &&
                    pair.recorderB.errors.any { it.code == LanError.SAS_REJECTED }
            }
            assertTrue("nothing may be persisted on rejection", pair.keysA.all().isEmpty())
            assertTrue("nothing may be persisted on rejection", pair.keysB.all().isEmpty())
            assertTrue(pair.recorderA.established.isEmpty())
            assertEquals(LanTransport.State.FAILED, pair.a.state)
            val confirmed = pair.a.confirmSas()
            assertTrue("a failed link cannot be confirmed", confirmed is Outcome.Err)
        } finally {
            pair.close()
        }
    }

    @Test
    fun `data frames arrive byte identical in order and pings are never delivered`() {
        val pair = establishPair()
        try {
            val received = CopyOnWriteArrayList<String>()
            pair.b.onFrame { received.add(String(it)) }
            for (index in 0 until 5) {
                val sent = pair.a.send(LanFrame.Data("a-$index".toByteArray()))
                assertTrue("send $index should be accepted", sent is Outcome.Ok)
            }
            pair.a.send(LanFrame.Ping)
            pair.a.send(LanFrame.Data("after-ping".toByteArray()))
            awaitTrue("all data frames should arrive") { received.size >= 6 }
            assertEquals(
                listOf("a-0", "a-1", "a-2", "a-3", "a-4", "after-ping"),
                received.toList(),
            )

            val back = CopyOnWriteArrayList<String>()
            pair.a.onFrame { back.add(String(it)) }
            pair.b.send(LanFrame.Data("b-0".toByteArray()))
            awaitTrue("frames flow in both directions") { back.size == 1 }
            assertEquals("b-0", back.single())
        } finally {
            pair.close()
        }
    }

    @Test
    fun `a changed public key for a known device raises a non terminal warning`() {
        val keysA = FakeLanKeySource().apply {
            store(
                PeerHandshake("device-b", newPublicKey(), PairRole.B, verified = true),
                PairRole.A,
                LanKeySchedule.deriveSession(randomSecret(), randomSecret()),
            )
        }
        val recorderA = Recorder()
        val keysB = FakeLanKeySource()
        val recorderB = Recorder()
        val a = LanTransport(config(PairRole.A, "device-a"), keysA, recorderA, direct)
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound),
                keysB,
                recorderB,
                direct,
            )
            b.start()
            awaitTrue("the warning and the new code should arrive") {
                recorderA.errors.any { it.code == LanError.KEY_CHANGED } &&
                    recorderA.sasDigits.isNotEmpty()
            }
            val warning = recorderA.errors.single { it.code == LanError.KEY_CHANGED }
            assertFalse("key_changed is a warning, not a terminal error", warning.terminal)
            assertEquals(LanTransport.State.AWAITING_SAS, a.state)
        } finally {
            a.close()
            b?.close()
        }
    }

    // ------------------------------------------------------------------ RESUME re-key

    @Test
    fun `resume link re-keys without a safety code and carries data both ways`() {
        val root = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
        val keysA = FakeLanKeySource().apply {
            store(PeerHandshake("device-b", newPublicKey(), PairRole.B, verified = true), PairRole.A, root)
        }
        val keysB = FakeLanKeySource().apply {
            store(PeerHandshake("device-a", newPublicKey(), PairRole.A, verified = true), PairRole.B, root)
        }
        val recorderA = Recorder()
        val recorderB = Recorder()
        val a = LanTransport(config(PairRole.A, "device-a", mode = LanMode.RESUME), keysA, recorderA, direct)
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound, mode = LanMode.RESUME),
                keysB,
                recorderB,
                direct,
            )
            b.start()
            awaitTrue("the resumed link should establish on both sides") {
                a.state == LanTransport.State.ESTABLISHED &&
                    b.state == LanTransport.State.ESTABLISHED
            }
            assertTrue("a resume has no safety code step", recorderA.sasDigits.isEmpty())
            assertTrue("a resume has no safety code step", recorderB.sasDigits.isEmpty())
            assertEquals("resume reports the paired device", "device-b", recorderA.established.single().deviceId)
            assertTrue("resume reports a verified peer", recorderA.established.single().verified)

            val receivedByB = CopyOnWriteArrayList<String>()
            val receivedByA = CopyOnWriteArrayList<String>()
            b.onFrame { receivedByB.add(String(it)) }
            a.onFrame { receivedByA.add(String(it)) }
            assertEquals(Outcome.Ok(Unit), a.send(LanFrame.Data("hello-a".toByteArray())))
            assertEquals(Outcome.Ok(Unit), b.send(LanFrame.Data("hello-b".toByteArray())))
            awaitTrue("data should flow both ways after a resume") {
                receivedByA.size == 1 && receivedByB.size == 1
            }
            assertEquals("hello-b", receivedByA.single())
            assertEquals("hello-a", receivedByB.single())
        } finally {
            a.close()
            b?.close()
        }
    }

    @Test
    fun `a wrong resume proof fails with mac_failed`() {
        val rootA = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
        val rootB = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
        val keysA = FakeLanKeySource().apply {
            store(PeerHandshake("device-b", newPublicKey(), PairRole.B, verified = true), PairRole.A, rootA)
        }
        val keysB = FakeLanKeySource().apply {
            store(PeerHandshake("device-a", newPublicKey(), PairRole.A, verified = true), PairRole.B, rootB)
        }
        val recorderA = Recorder()
        val recorderB = Recorder()
        val a = LanTransport(config(PairRole.A, "device-a", mode = LanMode.RESUME), keysA, recorderA, direct)
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound, mode = LanMode.RESUME),
                keysB,
                recorderB,
                direct,
            )
            b.start()
            awaitTrue("the listener should reject the unproven resume") {
                recorderA.errors.any { it.code == LanError.MAC_FAILED }
            }
            assertEquals(LanTransport.State.FAILED, a.state)
        } finally {
            a.close()
            b?.close()
        }
    }

    @Test
    fun `a resume hello for an unknown device fails with peer_unknown`() {
        val keysA = FakeLanKeySource().apply {
            val root = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
            store(PeerHandshake("device-someone-else", newPublicKey(), PairRole.B, verified = true), PairRole.A, root)
        }
        val keysB = FakeLanKeySource().apply {
            val root = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
            store(PeerHandshake("device-a", newPublicKey(), PairRole.A, verified = true), PairRole.B, root)
        }
        val recorderA = Recorder()
        val a = LanTransport(config(PairRole.A, "device-a", mode = LanMode.RESUME), keysA, recorderA, direct)
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound, mode = LanMode.RESUME),
                keysB,
                Recorder(),
                direct,
            )
            b.start()
            awaitTrue("the listener should not recognise the device") {
                recorderA.errors.any { it.code == LanError.PEER_UNKNOWN }
            }
            assertEquals(LanTransport.State.FAILED, a.state)
        } finally {
            a.close()
            b?.close()
        }
    }

    @Test
    fun `resume without a paired phone fails before any socket work`() {
        val transport = LanTransport(
            config(PairRole.A, "device-a", mode = LanMode.RESUME),
            FakeLanKeySource(),
            Recorder(),
            direct,
        )
        val result = transport.start(0)
        assertTrue("the start should fail", result is Outcome.Err)
        assertEquals(LanError.PEER_UNKNOWN, (result as Outcome.Err).code)
        assertEquals(LanTransport.State.FAILED, transport.state)
        transport.close()
    }

    // ------------------------------------------------------------------ hostile wire cases

    @Test
    fun `a tampered frame fails authentication`() {
        val hostile = hostilePeer()
        try {
            hostile.establish()
            hostile.sendFrame(innerData("tampered"), tamper = true)
            awaitTrue("the tag failure should close the link") {
                hostile.recorder.errors.any { it.code == LanError.AUTH_FAILED }
            }
            assertEquals(LanTransport.State.FAILED, hostile.transport.state)
        } finally {
            hostile.close()
        }
    }

    @Test
    fun `a replayed frame is rejected as a replay`() {
        val hostile = hostilePeer()
        try {
            hostile.establish()
            val sealed = hostile.encodeFrame(innerData("once"), sequence = 1)
            hostile.sendBytes(sealed)
            hostile.sendBytes(sealed)
            awaitTrue("the replay should close the link") {
                hostile.recorder.errors.any { it.code == LanError.REPLAY }
            }
            assertEquals(LanTransport.State.FAILED, hostile.transport.state)
        } finally {
            hostile.close()
        }
    }

    @Test
    fun `an oversized declared frame is rejected before allocation`() {
        val hostile = hostilePeer()
        try {
            hostile.establish()
            hostile.sendBytes(byteArrayOf(0x00, 0x01, 0x00, 0x01))
            awaitTrue("the oversized frame should be refused") {
                hostile.recorder.errors.any { it.code == LanError.FRAME_TOO_LARGE }
            }
            assertEquals(LanTransport.State.FAILED, hostile.transport.state)
        } finally {
            hostile.close()
        }
    }

    @Test
    fun `a truncated frame is rejected as invalid`() {
        val hostile = hostilePeer()
        try {
            hostile.establish()
            hostile.sendBytes(byteArrayOf(0x00, 0x00, 0x00, 0x04) + ByteArray(4))
            awaitTrue("the truncated frame should be refused") {
                hostile.recorder.errors.any { it.code == LanError.FRAME_INVALID }
            }
        } finally {
            hostile.close()
        }
    }

    @Test
    fun `a frame in the wrong direction is rejected`() {
        val hostile = hostilePeer()
        try {
            hostile.establish()
            hostile.sendFrame(innerData("wrong-way"), sequence = 1, direction = Direction.A_TO_B)
            awaitTrue("the direction mismatch should close the link") {
                hostile.recorder.errors.any { it.code == LanError.DIRECTION_MISMATCH }
            }
        } finally {
            hostile.close()
        }
    }

    // ------------------------------------------------------------------ limits and timeouts

    @Test
    fun `an oversized data send is refused without touching the link`() {
        val pair = establishPair()
        try {
            val result = pair.a.send(LanFrame.Data(ByteArray(LanTransport.MAX_DATA_BYTES + 1)))
            assertTrue(result is Outcome.Err)
            assertEquals(LanError.PAYLOAD_TOO_LARGE, (result as Outcome.Err).code)
            assertEquals(
                "the link survives a refused payload",
                LanTransport.State.ESTABLISHED,
                pair.a.state,
            )
        } finally {
            pair.close()
        }
    }

    @Test
    fun `send before the link is established is refused`() {
        val transport = LanTransport(
            config(PairRole.A, "device-a"),
            FakeLanKeySource(),
            Recorder(),
            direct,
        )
        try {
            val result = transport.send(LanFrame.Data("early".toByteArray()))
            assertTrue(result is Outcome.Err)
            assertEquals(LanError.NOT_ESTABLISHED, (result as Outcome.Err).code)
        } finally {
            transport.close()
        }
    }

    @Test
    fun `a silent peer times out the handshake`() {
        val recorder = Recorder()
        val transport = LanTransport(
            config(PairRole.A, "device-a", timeouts = LanTimeouts(handshakeMs = 250, idleMs = 5_000)),
            FakeLanKeySource(),
            recorder,
            direct,
        )
        var silent: Socket? = null
        try {
            val bound = transport.start(0).valueOrNull()!!
            silent = Socket()
            silent.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), bound), 2_000)
            awaitTrue("the silent peer should time out") {
                recorder.errors.any { it.code == LanError.HANDSHAKE_TIMEOUT }
            }
            assertEquals(LanTransport.State.FAILED, transport.state)
        } finally {
            runCatching { silent?.close() }
            transport.close()
        }
    }

    @Test
    fun `an idle established link is closed`() {
        val recorderA = Recorder()
        val a = LanTransport(
            config(
                PairRole.A,
                "device-a",
                timeouts = LanTimeouts(handshakeMs = 400, idleMs = 400, pingIntervalMs = 60_000),
            ),
            FakeLanKeySource(),
            recorderA,
            direct,
        )
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(
                    PairRole.B,
                    "device-b",
                    peerHost = "127.0.0.1",
                    peerPort = bound,
                    timeouts = LanTimeouts(handshakeMs = 400, idleMs = 60_000, pingIntervalMs = 60_000),
                ),
                FakeLanKeySource(),
                Recorder(),
                direct,
            )
            b.start()
            awaitTrue("the safety code should be shown") { recorderA.sasDigits.isNotEmpty() }
            a.confirmSas()
            b.confirmSas()
            awaitTrue("the link must establish") { a.state == LanTransport.State.ESTABLISHED }
            awaitTrue("silence should close the link") {
                recorderA.errors.any { it.code == LanError.IDLE_TIMEOUT }
            }
            assertEquals(LanTransport.State.FAILED, a.state)
        } finally {
            a.close()
            b?.close()
        }
    }

    @Test
    fun `at most eight frames may be pipelined`() {
        val gate = Gate()
        val recorderA = Recorder()
        val recorderB = Recorder()
        val a = LanTransport(
            config(PairRole.A, "device-a", timeouts = LanTimeouts(handshakeMs = 4_000, idleMs = 60_000, pingIntervalMs = 60_000)),
            FakeLanKeySource(),
            recorderA,
            direct,
            socketFactory = GatedSocketFactory(gate),
        )
        var b: LanTransport? = null
        try {
            val bound = a.start(0).valueOrNull()!!
            b = LanTransport(
                config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound, timeouts = LanTimeouts(handshakeMs = 4_000, idleMs = 60_000, pingIntervalMs = 60_000)),
                FakeLanKeySource(),
                recorderB,
                direct,
            )
            b.start()
            awaitTrue("the safety codes should be shown") {
                recorderA.sasDigits.isNotEmpty() && recorderB.sasDigits.isNotEmpty()
            }
            a.confirmSas()
            b.confirmSas()
            awaitTrue("the link must establish") { a.state == LanTransport.State.ESTABLISHED }

            gate.block = true
            var refused: Outcome<Unit>? = null
            for (index in 0 until 12) {
                val result = a.send(LanFrame.Data(ByteArray(2_048)))
                if (result is Outcome.Err) {
                    refused = result
                    break
                }
            }
            assertNotNull("the ninth queued frame must be refused", refused)
            assertEquals(LanError.QUEUE_FULL, (refused as Outcome.Err).code)
            gate.block = false
        } finally {
            gate.block = false
            a.close()
            b?.close()
        }
    }

    @Test
    fun `close is idempotent and the terminal callback is delivered once`() {
        val pair = establishPair()
        try {
            pair.a.close()
            pair.a.close()
            awaitTrue("a close should report onClosed") { pair.recorderA.closedEvents.get() == 1 }
            Thread.sleep(100)
            assertEquals("a second close must not emit again", 1, pair.recorderA.closedEvents.get())
            assertEquals("no callback may follow the terminal event", 0, pair.recorderA.afterTerminal.get())
            assertEquals(LanTransport.State.CLOSED, pair.a.state)
            val result = pair.a.send(LanFrame.Data("after".toByteArray()))
            assertTrue(result is Outcome.Err)
            assertEquals(LanError.CLOSED, (result as Outcome.Err).code)
        } finally {
            pair.close()
        }
    }

    @Test
    fun `a port that cannot be bound reports bind_failed`() {
        val failing = object : LanSocketFactory {
            override fun newServerSocket(): ServerSocket = object : ServerSocket() {
                override fun bind(endpoint: SocketAddress?, backlog: Int) {
                    throw IOException("port is in use")
                }
            }

            override fun newSocket(): Socket = Socket()
        }
        val transport = LanTransport(
            config(PairRole.A, "device-a"),
            FakeLanKeySource(),
            Recorder(),
            direct,
            socketFactory = failing,
        )
        val result = transport.start(0)
        assertTrue(result is Outcome.Err)
        assertEquals(LanError.BIND_FAILED, (result as Outcome.Err).code)
        transport.close()
    }

    // ------------------------------------------------------------------ key schedule / records

    @Test
    fun `the 96 byte schedule is a superset of the phase one 64 byte derivation`() {
        val secret = randomSecret()
        val salt = randomSecret()
        val session = LanKeySchedule.deriveSession(secret, salt)
        assertEquals(
            PairingCrypto.deriveKeys(secret, salt, Direction.A_TO_B).sendKey.toList(),
            session.a2b.toList(),
        )
        assertEquals(
            PairingCrypto.deriveKeys(secret, salt, Direction.B_TO_A).sendKey.toList(),
            session.b2a.toList(),
        )
        assertEquals(LanSessionKeys.BYTES, session.okm().size)
        assertEquals(
            "the persisted form round trips",
            session.okm().toList(),
            LanSessionKeys.fromOkm(session.okm())!!.okm().toList(),
        )
        assertNull("a short blob is not root material", LanSessionKeys.fromOkm(ByteArray(95)))
    }

    @Test
    fun `the resume re-key differs from the pairing keys`() {
        val root = LanKeySchedule.deriveSession(randomSecret(), randomSecret())
        val resumed = LanKeySchedule.deriveResumeSession(root, randomSecret())
        assertFalse("a re-key must not reuse the root keys", root.a2b.contentEquals(resumed.a2b))
        val again = LanKeySchedule.deriveResumeSession(root, randomSecret())
        assertFalse("fresh nonces mean fresh keys", resumed.a2b.contentEquals(again.a2b))
    }

    @Test
    fun `the safety code transcript is deterministic and sensitive to every field`() {
        val pubA = newPublicKey()
        val pubB = newPublicKey()
        val nonceA = ByteArray(32) { 1 }
        val nonceB = ByteArray(32) { 2 }
        val canonical = LanHandshake.pairTranscript("device-a", pubA, nonceA, "device-b", pubB, nonceB)
        assertEquals(
            canonical.toList(),
            LanHandshake.pairTranscript("device-a", pubA, nonceA, "device-b", pubB, nonceB).toList(),
        )
        val changedId = LanHandshake.pairTranscript("device-a", pubA, nonceA, "device-c", pubB, nonceB)
        val changedNonce = LanHandshake.pairTranscript("device-a", pubA, nonceB, "device-b", pubB, nonceB)
        val swapped = LanHandshake.pairTranscript("device-b", pubB, nonceB, "device-a", pubA, nonceA)
        assertFalse(canonical.contentEquals(changedId))
        assertFalse(canonical.contentEquals(changedNonce))
        assertFalse("field order matters", canonical.contentEquals(swapped))

        val confirm = PairingCrypto.hmacSha256(ByteArray(32) { 9 }, canonical)
        val other = PairingCrypto.hmacSha256(ByteArray(32) { 9 }, changedId)
        assertEquals(6, Sas.derive(confirm).length)
        assertFalse("a changed field changes the code", Sas.matches(Sas.derive(confirm), Sas.derive(other)))
    }

    @Test
    fun `handshake records are strict`() {
        val hello = LanHello(
            LanMode.PAIR,
            PairRole.A,
            "device-a",
            ByteArray(32) { 3 },
            newPublicKey(),
            null,
        )
        val encoded = LanHandshake.encode(hello)
        val decoded = LanHandshake.decode(encoded)
        assertNotNull(decoded)
        assertEquals("device-a", decoded!!.deviceId)
        assertEquals(PairRole.A, decoded.role)
        assertTrue(LanHandshake.hasValidMagic(encoded))
        assertNull("a wrong length prefix is refused", LanHandshake.decode(encoded.copyOf(encoded.size - 1)))
        assertNull("a trailing byte is refused", LanHandshake.decode(encoded + byteArrayOf(0)))
        val wrongMagic = encoded.copyOf()
        wrongMagic[2] = 'X'.code.toByte()
        assertNull("a wrong magic is refused", LanHandshake.decode(wrongMagic))
        assertFalse(LanHandshake.hasValidMagic(wrongMagic))
        assertNull("an empty record is refused", LanHandshake.decode(ByteArray(0)))
    }

    // ------------------------------------------------------------------ UI copy and the seam

    @Test
    fun `safety codes and invite codes are rendered in groups`() {
        assertEquals("123 456", PairingCopy.formatSas("123456"))
        assertEquals("000 007", PairingCopy.formatSas("000007"))
        assertEquals("12345", PairingCopy.formatSas("12345"))
        assertEquals("K7M2 QP4X", PairingCopy.formatCode("K7M2QP4X"))
        assertEquals("K7M2 QP4X", PairingCopy.formatCode("k7m2 qp4x"))
    }

    @Test
    fun `every transport failure has human copy and no wire code leaks`() {
        val codes = listOf(
            LanError.CONFIG_INVALID, LanError.NO_NETWORK, LanError.BIND_FAILED,
            LanError.PEER_UNKNOWN, LanError.KEYSTORE_UNAVAILABLE, LanError.CONNECT_FAILED,
            LanError.CONNECT_TIMEOUT, LanError.PEER_CLOSED, LanError.HANDSHAKE_TIMEOUT,
            LanError.HELLO_INVALID, LanError.VERSION_UNSUPPORTED, LanError.ROLE_CONFLICT,
            LanError.PEER_KEY_INVALID, LanError.KEY_CHANGED, LanError.MAC_FAILED,
            LanError.SAS_REJECTED, LanError.SAS_TIMEOUT, LanError.FRAME_INVALID,
            LanError.FRAME_TOO_LARGE, LanError.DIRECTION_MISMATCH, LanError.AUTH_FAILED,
            LanError.REPLAY, LanError.SEQ_EXHAUSTED, LanError.IDLE_TIMEOUT,
            LanError.QUEUE_FULL, LanError.NOT_ESTABLISHED, LanError.PAYLOAD_TOO_LARGE,
            LanError.IO_ERROR, LanError.CLOSED, "screenshot", "invite_invalid",
        )
        for (code in codes) {
            val title = PairingCopy.titleFor(code)
            val body = PairingCopy.bodyFor(code)
            assertTrue("a title for $code", title.isNotBlank())
            assertTrue("a body for $code", body.isNotBlank())
            assertFalse("no exception text for $code", body.contains("Exception"))
            assertFalse("no raw exception detail for $code", body.contains(":"))
            assertFalse("no wire code leaks in the title ($code)", title.contains("_"))
        }
    }

    @Test
    fun `a peer that never synced never renders an epoch date`() {
        val peer = PeerInfo("device-b", "", "b64", 0L, sasVerified = false)
        assertFalse(peer.hasSynced())
        val label = PeersCopy.lastSyncLabel(peer, 1_700_000_000_000)
        assertEquals("Never synced", label)
        assertFalse("epoch zero must never render as 1970", label.contains("1970"))
        assertEquals("Partner's phone", PeersCopy.labelFor(peer))
    }

    @Test
    fun `the last sync line is relative for a synced peer`() {
        val peer = PeerInfo("device-b", "Sam's phone", "b64", 1_699_999_400_000, sasVerified = true)
        val label = PeersCopy.lastSyncLabel(peer, 1_700_000_000_000)
        assertTrue(label, label.startsWith("Synced "))
        assertTrue(label, label.contains("10m"))
        assertEquals("Sam's phone", PeersCopy.labelFor(peer))
        assertEquals("Verified", PeersCopy.verificationFor(true))
        assertEquals("Not verified yet", PeersCopy.verificationFor(false))
    }

    @Test
    fun `the sync status vocabulary is mapped and repairs are flagged`() {
        assertEquals("Ready", PeersCopy.statusFor(""))
        assertEquals("Ready", PeersCopy.statusFor("ok"))
        assertEquals("Sync paused — connect both phones to the same Wi-Fi", PeersCopy.statusFor("offline"))
        assertEquals("Key changed — pair again", PeersCopy.statusFor("key_changed"))
        assertEquals("Key changed — pair again", PeersCopy.statusFor("auth"))
        assertEquals("Two versions need your choice", PeersCopy.statusFor("conflict"))
        assertEquals("The last sync did not finish", PeersCopy.statusFor("error:io_error"))
        assertTrue(PeersCopy.needsRepair("key_changed"))
        assertTrue(PeersCopy.needsRepair("auth"))
        assertTrue(PeersCopy.needsRepair("conflict"))
        assertFalse(PeersCopy.needsRepair("ok"))
        assertFalse(PeersCopy.needsRepair("offline"))
        assertEquals("1 change needs your choice", PeersCopy.conflictTitle(1))
        assertEquals("3 changes need your choice", PeersCopy.conflictTitle(3))
        assertTrue(PeersCopy.entityLabel("chat.message").isNotBlank())
    }

    @Test
    fun `the fake peer directory stores, updates and unpairs without keeping content`() {
        val directory = FakePeerDirectory()
        val peer = PeerInfo("device-b", "Sam", "pub", 0L, sasVerified = false)
        directory.save(peer, ByteArray(LanSessionKeys.BYTES) { 1 })
        assertEquals(1, directory.peers().size)
        assertEquals(listOf(peer), directory.peers())
        assertEquals(LanSessionKeys.BYTES, directory.transportKeys("device-b")!!.size)

        directory.markSynced("device-b", 1_700_000_000_000, "ok")
        val synced = directory.peers().single()
        assertEquals(1_700_000_000_000, synced.lastSyncAt)
        assertEquals("ok", synced.lastSyncStatus)

        directory.markSynced("unknown-device", 1L, "ok")
        assertEquals("an unknown device must not be created", 1, directory.peers().size)

        directory.unpair("device-b")
        assertTrue(directory.peers().isEmpty())
        assertNull(directory.transportKeys("device-b"))
        directory.unpair("device-b")
    }

    // ------------------------------------------------------------------ helpers

    private inner class Pair(
        val a: LanTransport,
        val b: LanTransport,
        val recorderA: Recorder,
        val recorderB: Recorder,
        val keysA: FakeLanKeySource,
        val keysB: FakeLanKeySource,
    ) {
        fun close() {
            a.close()
            b.close()
        }
    }

    private fun startPair(): Pair {
        val keysA = FakeLanKeySource()
        val keysB = FakeLanKeySource()
        val recorderA = Recorder()
        val recorderB = Recorder()
        val a = LanTransport(
            config(PairRole.A, "device-a", timeouts = LanTimeouts(handshakeMs = 4_000, idleMs = 60_000, pingIntervalMs = 60_000)),
            keysA,
            recorderA,
            direct,
        )
        val bound = a.start(0).valueOrNull() ?: error("the listener did not bind")
        val b = LanTransport(
            config(PairRole.B, "device-b", peerHost = "127.0.0.1", peerPort = bound, timeouts = LanTimeouts(handshakeMs = 4_000, idleMs = 60_000, pingIntervalMs = 60_000)),
            keysB,
            recorderB,
            direct,
        )
        b.start()
        return Pair(a, b, recorderA, recorderB, keysA, keysB)
    }

    private fun establishPair(): Pair {
        val pair = startPair()
        awaitTrue("the safety code must be shown") {
            pair.recorderA.sasDigits.isNotEmpty() && pair.recorderB.sasDigits.isNotEmpty()
        }
        assertEquals(Outcome.Ok(Unit), pair.a.confirmSas())
        assertEquals(Outcome.Ok(Unit), pair.b.confirmSas())
        awaitTrue("the link must establish") {
            pair.a.state == LanTransport.State.ESTABLISHED &&
                pair.b.state == LanTransport.State.ESTABLISHED &&
                pair.recorderA.established.isNotEmpty() &&
                pair.recorderB.established.isNotEmpty()
        }
        return pair
    }

    private fun config(
        role: PairRole,
        deviceId: String,
        peerHost: String? = null,
        peerPort: Int = 47832,
        mode: LanMode = LanMode.PAIR,
        timeouts: LanTimeouts = LanTimeouts(),
    ): LanConfig = LanConfig(
        role = role,
        deviceId = deviceId,
        peerHost = peerHost,
        peerPort = peerPort,
        bindAddress = if (peerHost == null) "127.0.0.1" else null,
        mode = mode,
        timeouts = timeouts,
    )

    private fun randomSecret(): ByteArray = PairingCrypto.randomBytes(32)

    private fun newPublicKey(): ByteArray =
        PairingCrypto.encodePublicKey(PairingCrypto.generateEphemeralKeyPair().public)!!

    private fun innerData(text: String): ByteArray =
        byteArrayOf(0x10) + text.toByteArray(Charsets.UTF_8)

    private fun awaitTrue(message: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue(message, condition())
    }

    private class Recorder : LanTransport.Events {
        val states = CopyOnWriteArrayList<LanTransport.State>()
        val sasDigits = CopyOnWriteArrayList<String>()
        val established = CopyOnWriteArrayList<PeerHandshake>()
        val errors = CopyOnWriteArrayList<LanError>()
        val closedEvents = AtomicInteger(0)
        val afterTerminal = AtomicInteger(0)
        private val terminal = AtomicBoolean(false)

        override fun onState(state: LanTransport.State) {
            if (terminal.get()) afterTerminal.incrementAndGet()
            states.add(state)
        }

        override fun onSas(digits: String) {
            if (terminal.get()) afterTerminal.incrementAndGet()
            sasDigits.add(digits)
        }

        override fun onEstablished(peer: PeerHandshake) {
            if (terminal.get()) afterTerminal.incrementAndGet()
            established.add(peer)
        }

        override fun onError(error: LanError) {
            errors.add(error)
            if (error.terminal) terminal.set(true)
        }

        override fun onClosed() {
            closedEvents.incrementAndGet()
            terminal.set(true)
        }
    }

    /** Gate that blocks socket writes so the outbound pipeline can be filled deterministically. */
    private class Gate {
        @Volatile
        var block: Boolean = false
    }

    private class GateStream(private val delegate: OutputStream, private val gate: Gate) : OutputStream() {
        override fun write(byte: Int) {
            await()
            delegate.write(byte)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            await()
            delegate.write(bytes, offset, length)
        }

        override fun flush() {
            delegate.flush()
        }

        private fun await() {
            while (gate.block) {
                try {
                    Thread.sleep(2)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private class GateSocket(private val delegate: Socket, private val gate: Gate) : Socket() {
        private val gated: OutputStream by lazy { GateStream(delegate.getOutputStream(), gate) }
        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream = gated
        override fun connect(endpoint: SocketAddress?, timeout: Int) = delegate.connect(endpoint, timeout)
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }

        override fun setTcpNoDelay(on: Boolean) {
            delegate.tcpNoDelay = on
        }

        override fun isConnected(): Boolean = delegate.isConnected
    }

    private class GatedSocketFactory(private val gate: Gate) : LanSocketFactory {
        override fun newServerSocket(): ServerSocket = object : ServerSocket() {
            override fun accept(): Socket = GateSocket(super.accept(), gate)
        }

        override fun newSocket(): Socket = Socket()
    }

    /** A scripted peer that performs the PAIR handshake by hand and then speaks raw bytes. */
    private inner class HostilePeer(
        val transport: LanTransport,
        val recorder: Recorder,
        val socket: Socket,
    ) {
        private val input: InputStream = BufferedInputStream(socket.getInputStream())
        private val output: OutputStream = BufferedOutputStream(socket.getOutputStream())
        private lateinit var root: LanSessionKeys
        private var sendSeq = 1

        fun handshake() {
            val ephemeral = PairingCrypto.generateEphemeralKeyPair()
            val nonce = PairingCrypto.randomBytes(LanHandshake.NONCE_BYTES)
            val publicKey = PairingCrypto.encodePublicKey(ephemeral.public)!!
            val hello = LanHello(LanMode.PAIR, PairRole.B, "hostile-peer", nonce, publicKey, null)
            output.write(LanHandshake.encode(hello))
            output.flush()

            val header = readFully(2) ?: error("no handshake record from the transport")
            val declared = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
            val body = readFully(declared) ?: error("a short handshake record")
            val peerHello = LanHandshake.decode(header + body) ?: error("the transport sent an invalid hello")
            val peerPublic = PairingCrypto.decodePublicKey(peerHello.publicKey) ?: error("no peer key")
            val shared = PairingCrypto.sharedSecret(ephemeral.private, peerPublic) ?: error("no shared secret")
            root = LanKeySchedule.deriveSession(shared, peerHello.nonce + nonce)
        }

        fun establish() {
            awaitTrue("the transport should show its safety code") { recorder.sasDigits.isNotEmpty() }
            transport.confirmSas()
            sendFrame(byteArrayOf(0x02), sequence = 0)
            awaitTrue("the transport should establish after both confirmations") {
                transport.state == LanTransport.State.ESTABLISHED
            }
        }

        fun encodeFrame(
            plain: ByteArray,
            sequence: Int = sendSeq++,
            direction: Direction = Direction.B_TO_A,
            tamper: Boolean = false,
        ): ByteArray {
            val frame = FrameCodec.seal(
                direction,
                sequence,
                root.sendKey(PairRole.B),
                plain,
                nonce(sequence),
            )
            val bytes = FrameCodec.encode(frame)
            if (tamper) bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
            return bytes
        }

        fun sendFrame(
            plain: ByteArray,
            sequence: Int = sendSeq++,
            direction: Direction = Direction.B_TO_A,
            tamper: Boolean = false,
        ) {
            sendBytes(encodeFrame(plain, sequence, direction, tamper))
        }

        fun sendBytes(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        fun close() {
            runCatching { socket.close() }
            transport.close()
        }

        private fun nonce(sequence: Int): ByteArray {
            val value = ByteArray(PairingCrypto.NONCE_BYTES)
            for (index in 0 until 8) {
                value[PairingCrypto.NONCE_BYTES - 1 - index] =
                    ((sequence.toLong() ushr (8 * index)) and 0xFF).toByte()
            }
            return value
        }

        private fun readFully(count: Int): ByteArray? {
            val out = ByteArray(count)
            var read = 0
            while (read < count) {
                val chunk = input.read(out, read, count - read)
                if (chunk < 0) return null
                read += chunk
            }
            return out
        }
    }

    private fun hostilePeer(): HostilePeer {
        val recorder = Recorder()
        val transport = LanTransport(
            config(PairRole.A, "device-a", timeouts = LanTimeouts(handshakeMs = 4_000, idleMs = 60_000, pingIntervalMs = 60_000)),
            FakeLanKeySource(),
            recorder,
            direct,
        )
        val bound = transport.start(0).valueOrNull() ?: error("the listener did not bind")
        val socket = Socket()
        socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), bound), 2_000)
        socket.soTimeout = 5_000
        val peer = HostilePeer(transport, recorder, socket)
        peer.handshake()
        return peer
    }
}
