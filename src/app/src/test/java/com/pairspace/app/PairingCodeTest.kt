// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.pairing.PairingCode
import com.pairspace.app.pairing.Sas
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The eight-character invite code and the six-digit short authentication string.
 *
 * The code carries the address (see the bit budget in [PairingCode]); these tests pin the
 * alphabet, the version, the checksum, the address validation and every rejection path that a
 * person typing the code on the other phone can trigger.
 */
class PairingCodeTest {

    private val fingerprint: ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44)

    /** Builds a raw eight-character code from the 39-bit value, independently of [PairingCode]. */
    private fun rawCode(value: Long): String {
        var rest = value
        val digits = CharArray(PairingCode.LENGTH)
        for (index in PairingCode.LENGTH - 1 downTo 0) {
            digits[index] = PairingCode.ALPHABET[(rest % 31).toInt()]
            rest /= 31
        }
        assertEquals("raw value does not fit in eight characters", 0L, rest)
        return String(digits)
    }

    // ---------------------------------------------------------------------------- round trips

    @Test
    fun `a code round trips host and port`() {
        val code = PairingCode.encode("192.168.1.42", PairingCode.DEFAULT_PORT, fingerprint)
        assertEquals(PairingCode.LENGTH, code.length)
        val invite = PairingCode.decode(code)!!
        assertEquals("192.168.1.42", invite.host)
        assertEquals(PairingCode.DEFAULT_PORT, invite.port)
        assertEquals("192.168.1.42:47832", invite.address())
    }

    @Test
    fun `typical lan and loopback addresses round trip`() {
        val hosts = listOf(
            "192.168.0.1",
            "192.168.255.254",
            "10.1.2.3",
            "172.16.0.5",
            "172.31.255.255",
            "127.0.0.1",
            "169.254.10.20",
            "8.8.8.8",
        )
        for (host in hosts) {
            val code = PairingCode.encode(host, PairingCode.DEFAULT_PORT, fingerprint)
            val decoded = PairingCode.decode(code)
            assertEquals("round trip failed for $host", host, decoded?.host)
        }
    }

    @Test
    fun `the alphabet is unambiguous and eight symbols wide`() {
        assertEquals(31, PairingCode.ALPHABET.length)
        assertEquals("the alphabet must not repeat a symbol", 31, PairingCode.ALPHABET.toSet().size)
        for (ambiguous in listOf('0', 'O', '1', 'I', 'L')) {
            assertFalse("ambiguous character $ambiguous must be excluded", PairingCode.ALPHABET.contains(ambiguous))
        }
        assertEquals(
            PairingCode.LENGTH,
            PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, fingerprint).length,
        )
    }

    @Test
    fun `lowercase and separators are normalised`() {
        val code = PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, fingerprint)
        val invite = PairingCode.decode(code)!!
        assertEquals(invite, PairingCode.decode(code.lowercase()))
        val withDashes = code.substring(0, 4) + "-" + code.substring(4)
        assertEquals(invite, PairingCode.decode(withDashes))
        assertEquals(invite, PairingCode.decode(" $code "))
        assertEquals(invite, PairingCode.decode(code.substring(0, 3) + " " + code.substring(3)))
    }

    @Test
    fun `the default port is the documented one`() {
        assertEquals(47832, PairingCode.DEFAULT_PORT)
        assertEquals(PairingCode.DEFAULT_PORT, PairingCode.decode(
            PairingCode.encode("192.168.1.10", 47832, fingerprint),
        )!!.port)
    }

    // ------------------------------------------------------------------------------- rejections

    @Test
    fun `wrong lengths and nulls are rejected`() {
        assertNull(PairingCode.decode(null))
        assertNull(PairingCode.decode(""))
        assertNull(PairingCode.decode("   "))
        assertNull(PairingCode.decode("ABC"))
        assertNull(PairingCode.decode("ABCDEFG"))
        assertNull(PairingCode.decode("ABCDEFGHJ"))
        assertNull(PairingCode.decode("ABCDEFGHD"))
        assertNull(PairingCode.decode("ABCD-EFG"))
    }

    @Test
    fun `ambiguous or unknown characters are rejected`() {
        for (code in listOf(
            "ABCDEFG0",
            "ABCDEFG1",
            "ABCDEFGI",
            "ABCDEFGL",
            "ABCDEFGO",
            "ABCDEFG!",
            "ABCDEFG.",
            "abcdefg0",
        )) {
            assertNull("code $code must not decode", PairingCode.decode(code))
        }
    }

    @Test
    fun `a typo never silently maps to the original invite`() {
        val invite = PairingCode.decode(PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, fingerprint))!!
        val code = PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, fingerprint)
        var rejected = 0
        var total = 0
        for (index in code.indices) {
            for (replacement in PairingCode.ALPHABET) {
                if (replacement == code[index]) continue
                total += 1
                val tampered = code.substring(0, index) + replacement + code.substring(index + 1)
                val decoded = PairingCode.decode(tampered)
                if (decoded == null) {
                    rejected += 1
                } else {
                    assertNotEquals(
                        "position $index changed to $replacement produced the original invite",
                        invite,
                        decoded,
                    )
                }
            }
        }
        assertTrue(
            "the five-bit checksum must reject almost every typo, rejected $rejected of $total",
            rejected >= total - total / 16,
        )
    }

    @Test
    fun `unknown version is rejected`() {
        val address = PairingCode.parseIpv4("192.168.1.42")!!
        for (version in 0..3) {
            if (version == PairingCode.VERSION) continue
            val code = rawCode((version.toLong() shl 37) or (address shl 5))
            assertNull("version $version must not decode", PairingCode.decode(code))
        }
    }

    @Test
    fun `crafted codes for reserved addresses are rejected`() {
        val reserved = listOf(
            0x00000000L, // 0.0.0.0
            0x00000001L, // 0.0.0.1
            0xFFFFFFFFL, // 255.255.255.255
            0xE0000001L, // 224.0.0.1 multicast
            0xEF000001L, // 239.0.0.1 multicast
            0xF0000001L, // 240.0.0.1 reserved
            0xFF000001L, // 255.0.0.1 broadcast range
        )
        for (address in reserved) {
            for (checksum in 0..31) {
                val code = rawCode((1L shl 37) or (address shl 5) or checksum.toLong())
                assertNull(
                    "reserved address ${PairingCode.formatIpv4(address)} must not decode",
                    PairingCode.decode(code),
                )
            }
        }
    }

    @Test
    fun `a crafted code decodes only for the exact checksum`() {
        val address = PairingCode.parseIpv4("192.168.1.42")!!
        var decoded = 0
        for (checksum in 0..31) {
            val code = rawCode((1L shl 37) or (address shl 5) or checksum.toLong())
            val invite = PairingCode.decode(code)
            if (invite != null) {
                decoded += 1
                assertEquals("192.168.1.42", invite.host)
                assertEquals(code, PairingCode.encode("192.168.1.42", PairingCode.DEFAULT_PORT, fingerprint))
            }
        }
        assertEquals("exactly one of the 32 checksums must verify", 1, decoded)
    }

    @Test
    fun `encode rejects unusable hosts ports and fingerprints`() {
        val badHosts = listOf(
            "0.0.0.0",
            "255.255.255.255",
            "224.0.0.1",
            "239.255.255.255",
            "240.0.0.1",
            "255.1.2.3",
            "1.2.3",
            "1.2.3.4.5",
            "1.2.3.256",
            "192.168.01.1",
            "192.168.1.",
            ".192.168.1.1",
            "192.168.1.1 ",
            "host.local",
            "",
        )
        for (host in badHosts) {
            assertThrows("host '$host' must be rejected", IllegalArgumentException::class.java) {
                PairingCode.encode(host, PairingCode.DEFAULT_PORT, fingerprint)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT + 1, fingerprint)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, ByteArray(3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, ByteArray(5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCode.encode("10.1.2.3", PairingCode.DEFAULT_PORT, ByteArray(4))
        }
    }

    @Test
    fun `isDialableHost agrees with the encoded addresses`() {
        assertTrue(PairingCode.isDialableHost("192.168.1.10"))
        assertTrue(PairingCode.isDialableHost("10.1.2.3"))
        assertTrue(PairingCode.isDialableHost("172.16.0.5"))
        assertTrue(PairingCode.isDialableHost("127.0.0.1"))
        assertTrue(PairingCode.isDialableHost("169.254.1.2"))
        assertFalse(PairingCode.isDialableHost(null))
        assertFalse(PairingCode.isDialableHost(""))
        assertFalse(PairingCode.isDialableHost("0.0.0.0"))
        assertFalse(PairingCode.isDialableHost("255.255.255.255"))
        assertFalse(PairingCode.isDialableHost("224.0.0.1"))
        assertFalse(PairingCode.isDialableHost("192.168.1"))
        assertFalse(PairingCode.isDialableHost("192.168.1.256"))
        assertFalse(PairingCode.isDialableHost("192.168.01.1"))
        assertFalse(PairingCode.isDialableHost("text"))
    }

    // ------------------------------------------------------------------------------------- SAS

    @Test
    fun `sas is six deterministic decimal digits`() {
        val transcript = ByteArray(32) { (it * 7 + 1).toByte() }
        val first = Sas.derive(transcript)
        val second = Sas.derive(transcript)
        assertEquals(first, second)
        assertEquals(Sas.LENGTH, first.length)
        assertTrue("SAS must be six decimal digits, got '$first'", Regex("^[0-9]{6}$").matches(first))
    }

    @Test
    fun `sas changes with the transcript and stays six digits`() {
        val seen = HashSet<String>()
        for (index in 0 until 128) {
            val transcript = ByteArray(32) { (it + index).toByte() }
            val sas = Sas.derive(transcript)
            assertTrue("bad SAS '$sas'", Regex("^[0-9]{6}$").matches(sas))
            seen.add(sas)
        }
        assertTrue("SAS values look constant across transcripts", seen.size > 100)
        assertFalse(Sas.derive(ByteArray(32) { 0 }) == Sas.derive(ByteArray(32) { 1 }))
    }

    @Test
    fun `sas keeps leading zeros`() {
        assertEquals("000000", Sas.sixDigits(0))
        assertEquals("000007", Sas.sixDigits(7))
        assertEquals("000123", Sas.sixDigits(123))
        assertEquals("012345", Sas.sixDigits(12_345))
        assertEquals("999999", Sas.sixDigits(999_999))
        assertEquals("000000", Sas.sixDigits(1_000_000))
        assertEquals("000456", Sas.sixDigits(-999_544))

        var foundLeadingZero = false
        for (index in 0 until 512) {
            val sas = Sas.derive(ByteArray(32) { (it * 13 + index).toByte() })
            if (sas.startsWith("0")) {
                foundLeadingZero = true
                assertEquals(Sas.LENGTH, sas.length)
            }
        }
        assertTrue("a leading zero was never rendered", foundLeadingZero)
    }

    @Test
    fun `sas derive rejects a transcript shorter than the sample`() {
        assertThrows(IllegalArgumentException::class.java) { Sas.derive(ByteArray(4)) }
        assertThrows(IllegalArgumentException::class.java) { Sas.derive(ByteArray(0)) }
        assertEquals(6, Sas.derive(ByteArray(8) { 0x55 }).length)
    }

    @Test
    fun `sas comparison is content and shape strict`() {
        assertTrue(Sas.matches("123456", "123456"))
        assertTrue(Sas.matches("000000", "000000"))
        assertFalse(Sas.matches("123456", "123457"))
        assertFalse("a difference in the last digit must be found", Sas.matches("654321", "654322"))
        assertFalse(Sas.matches("12345", "12345"))
        assertFalse(Sas.matches("1234567", "1234567"))
        assertFalse(Sas.matches(null, "123456"))
        assertFalse(Sas.matches("123456", null))
        assertFalse(Sas.matches("", ""))
    }
}
