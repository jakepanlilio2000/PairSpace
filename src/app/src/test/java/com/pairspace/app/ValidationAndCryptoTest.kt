// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Crypto
import com.pairspace.app.core.Validation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidationAndCryptoTest {

    @Test
    fun `email validation accepts normal addresses`() {
        assertNull(Validation.email("person@example.com"))
        assertNull(Validation.email("first.last+tag@sub.domain.co"))
    }

    @Test
    fun `email validation rejects malformed input`() {
        assertNotNull(Validation.email(""))
        assertNotNull(Validation.email("not-an-email"))
        assertNotNull(Validation.email("a@b"))
        assertNotNull(Validation.email("spaces in@example.com"))
    }

    @Test
    fun `password rules require length and a letter`() {
        assertNull(Validation.password("correct horse"))
        assertEquals("Use at least 8 characters.", Validation.password("short"))
        assertEquals("Add a letter so the password is not only digits.", Validation.password("12345678"))
    }

    @Test
    fun `confirm password must match`() {
        assertNull(Validation.confirmPassword("abcdefgh", "abcdefgh"))
        assertNotNull(Validation.confirmPassword("abcdefgh", "abcdefgi"))
    }

    @Test
    fun `invite codes are normalized and validated`() {
        assertNull(Validation.inviteCode(" ab2cd3 "))
        assertNotNull(Validation.inviteCode("ABC"))
        assertNotNull(Validation.inviteCode("ABCDE0")) // 0 is not in the alphabet
        assertNotNull(Validation.inviteCode(""))
    }

    @Test
    fun `radius must sit in the supported range`() {
        assertEquals(200, Validation.radiusMeters("200"))
        assertNull(Validation.radiusMeters("10"))
        assertNull(Validation.radiusMeters("6000"))
        assertNull(Validation.radiusMeters("abc"))
    }

    @Test
    fun `story text is bounded`() {
        assertNull(Validation.storyText("a normal line"))
        assertNotNull(Validation.storyText("   "))
        assertNotNull(Validation.storyText("x".repeat(281)))
    }

    @Test
    fun `password hash verifies and rejects wrong input`() {
        val stored = Crypto.hashPassword("s3cret-passphrase")
        assertTrue(stored.contains("$"))
        assertTrue(Crypto.verifyPassword("s3cret-passphrase", stored))
        assertFalse(Crypto.verifyPassword("s3cret-passphrasE", stored))
        assertFalse(Crypto.verifyPassword("s3cret-passphrase", "garbage"))
    }

    @Test
    fun `two hashes of the same password differ because of the salt`() {
        val a = Crypto.hashPassword("same-password")
        val b = Crypto.hashPassword("same-password")
        assertFalse(a == b)
        assertTrue(Crypto.verifyPassword("same-password", a))
        assertTrue(Crypto.verifyPassword("same-password", b))
    }
}


