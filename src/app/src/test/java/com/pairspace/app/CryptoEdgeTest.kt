// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Crypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Audit D-25: Crypto's shape, unicode and tampering edges were unasserted. */
class CryptoEdgeTest {

    @Test
    fun `hash format is salt dollar hash with fixed sizes`() {
        val stored = Crypto.hashPassword("format-check")
        val parts = stored.split("$")
        assertEquals("expected exactly two base64 parts: $stored", 2, parts.size)
        assertEquals(16, Base64.getDecoder().decode(parts[0]).size)
        assertEquals(32, Base64.getDecoder().decode(parts[1]).size)
        assertFalse("hash must not contain the password", stored.contains("format-check"))
    }

    @Test
    fun `hash is deterministic for an explicit salt`() {
        val salt = ByteArray(16) { 7 }
        val first = Crypto.hashPassword("same-password", salt)
        val second = Crypto.hashPassword("same-password", salt)
        assertEquals(first, second)
        assertTrue(Crypto.verifyPassword("same-password", first))
    }

    @Test
    fun `different salts produce different hashes`() {
        val saltOne = ByteArray(16) { 1 }
        val saltTwo = ByteArray(16) { 2 }
        assertNotEquals(
            Crypto.hashPassword("same-password", saltOne),
            Crypto.hashPassword("same-password", saltTwo),
        )
    }

    @Test
    fun `new salt is sixteen random bytes`() {
        val first = Crypto.newSalt()
        val second = Crypto.newSalt()
        assertEquals(16, first.size)
        assertEquals(16, second.size)
        assertFalse("two salts must differ", first.contentEquals(second))
    }

    @Test
    fun `verify rejects malformed stored shapes`() {
        assertFalse(Crypto.verifyPassword("anything", ""))
        assertFalse(Crypto.verifyPassword("anything", "garbage"))
        assertFalse("three parts", Crypto.verifyPassword("anything", "a\$b\$c"))
        assertFalse("empty hash part", Crypto.verifyPassword("anything", "AAAA\$"))
        assertFalse("invalid base64", Crypto.verifyPassword("anything", "not-base64\$%%"))
        assertFalse(Crypto.verifyPassword("anything", "\$\$"))
    }

    @Test
    fun `verify rejects a tampered hash`() {
        val salt = ByteArray(16) { 3 }
        val stored = Crypto.hashPassword("tamper-me", salt)
        assertTrue("control: the untampered hash verifies", Crypto.verifyPassword("tamper-me", stored))

        val parts = stored.split("$")
        val hash = parts[1]
        val first = hash.first()
        val tamperedHash = (if (first == 'A') 'B' else 'A') + hash.drop(1)
        val tampered = parts[0] + "$" + tamperedHash
        assertFalse("tampered hash must not verify", Crypto.verifyPassword("tamper-me", tampered))
    }

    @Test
    fun `unicode and emoji passwords round trip`() {
        val password = "pässwörd🔐"
        val stored = Crypto.hashPassword(password)
        assertTrue(Crypto.verifyPassword(password, stored))
        assertFalse(Crypto.verifyPassword("passwörd🔐", stored))
    }

    @Test
    fun `very long passwords round trip`() {
        val password = "x".repeat(1_000) + "A1!"
        val stored = Crypto.hashPassword(password)
        assertTrue(Crypto.verifyPassword(password, stored))
        assertFalse(Crypto.verifyPassword(password.dropLast(1), stored))
    }
}


