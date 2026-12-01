// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.qr.QrMatrix
import com.pairspace.app.domain.qr.QrPayload
import com.pairspace.app.pairing.PairingCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round-trip and rejection contract for the QR pairing payload (`G §3.1`). */
class QrPayloadTest {

    private val invite = QrPayload.QrInvite(
        code = PairingCode.encode("192.168.1.24", PairingCode.DEFAULT_PORT, byteArrayOf(1, 2, 3, 4)),
        host = "192.168.1.24",
        port = PairingCode.DEFAULT_PORT,
        fingerprintPrefix = "9f0c1a2b",
    )

    @Test
    fun `round trip preserves code endpoint and fingerprint`() {
        val encoded = QrPayload.encode(invite)
        assertTrue("$encoded", encoded is Outcome.Ok)
        val payload = (encoded as Outcome.Ok).value
        assertTrue(payload.startsWith("pairspace://pair/1?c="))
        assertTrue("fixed query order", payload.indexOf("&e=") < payload.indexOf("&f="))
        val parsed = (QrPayload.parse(payload) as Outcome.Ok).value
        assertEquals(invite.code, parsed.code)
        assertEquals(invite.host, parsed.host)
        assertEquals(invite.port, parsed.port)
        assertEquals(invite.fingerprintPrefix, parsed.fingerprintPrefix)
    }

    @Test
    fun `the worst case stays inside the QR envelope`() {
        val worst = QrPayload.QrInvite(
            code = invite.code,
            host = "255.255.255.255".let { "192.168.100.200" },
            port = 65535,
            fingerprintPrefix = "ffffffff",
        )
        val payload = (QrPayload.encode(worst) as Outcome.Ok).value
        assertTrue("worst case ≤ 64 chars, was ${payload.length}", payload.length <= 64)
        val version = QrMatrix.versionFor(payload.length)
        assertTrue("must fit version 5 at ECC M, was $version", version != null && version <= 5)
        assertTrue(QrMatrix.encode(payload) != null)
    }

    @Test
    fun `malformed payloads are typed errors`() {
        val good = (QrPayload.encode(invite) as Outcome.Ok).value
        val bad = listOf(
            "",
            "   ",
            "pairspace://pair/1",
            "PAIRSPACE://pair/1?c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b",
            "pairspace://pair/2?c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b",
            "pairspace://pair/1?c=SHORT&e=192.168.1.24:47832&f=9f0c1a2b",
            "pairspace://pair/1?c=${invite.code}&e=example.com:47832&f=9f0c1a2b",
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:80&f=9f0c1a2b",
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:47832&f=zzzzzzzz",
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:47832",
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b&x=1",
            "pairspace://pair/1?c=${invite.code}&c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b",
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b&",
            good + "x".repeat(80),
            "pairspace://pair/1?c=${invite.code}&e=192.168.1.24:47832&f=9f0c1a2b\u00e9",
        )
        for (text in bad) assertTrue("'$text' must be rejected", QrPayload.parse(text) is Outcome.Err)
        assertTrue(QrPayload.encode(invite.copy(port = 80)) is Outcome.Err)
        assertTrue(QrPayload.encode(invite.copy(host = "not-an-ip")) is Outcome.Err)
        assertTrue(QrPayload.encode(invite.copy(fingerprintPrefix = "xyz")) is Outcome.Err)
        assertTrue(QrPayload.encode(invite.copy(code = "nope")) is Outcome.Err)
    }

    @Test
    fun `any query order parses`() {
        val reordered = "pairspace://pair/1?f=9f0c1a2b&e=192.168.1.24:47832&c=${invite.code}"
        val parsed = (QrPayload.parse(reordered) as Outcome.Ok).value
        assertEquals(invite.port, parsed.port)
        assertTrue(QrPayload.looksLikePairInvite(reordered))
        assertTrue(!QrPayload.looksLikePairInvite("pairspace://pair/2"))
        assertTrue(!QrPayload.looksLikePairInvite(null))
    }
}
