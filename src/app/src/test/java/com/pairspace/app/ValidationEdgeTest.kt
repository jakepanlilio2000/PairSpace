// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Validation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Field-contract edges from audit D-14, D-15, D-25 and the coordinate parsing added for
 * defect #2 (numeric pre-fill: "1.3521" must never become "0.0135").
 */
class ValidationEdgeTest {

    // --------------------------------------------------------------- password

    @Test
    fun `password rejects the empty and too short values`() {
        assertEquals("Enter a password.", Validation.password(""))
        assertEquals("Use at least 8 characters.", Validation.password("1234567"))
        assertEquals("Use at least 8 characters.", Validation.password("a".repeat(7)))
    }

    @Test
    fun `password rejects more than 128 characters`() {
        assertEquals("Use 128 characters or fewer.", Validation.password("a".repeat(129)))
        assertNull("128 characters is the inclusive limit", Validation.password("a" + "1".repeat(127)))
    }

    /** Audit D-14: the old rule only rejected all-digit passwords. */
    @Test
    fun `password requires at least one letter`() {
        assertNotNull("digits plus a symbol has no letter", Validation.password("1234567!"))
        assertNotNull("eight spaces has no letter or digit", Validation.password("        "))
        assertNotNull(Validation.password("!@#$%^&*"))
        assertNotNull("all digits", Validation.password("12345678"))
    }

    @Test
    fun `password accepts a mixed value with a letter`() {
        assertNull(Validation.password("correct horse"))
        assertNull(Validation.password("abcd1234"))
        assertNull(Validation.password("pässwörd"))
        assertNull(Validation.password("  spaced out  "))
    }

    // ------------------------------------------------------- nickname / title

    @Test
    fun `nickname rejects blank and trims before measuring`() {
        assertEquals("Tell us what to call you.", Validation.nickname(""))
        assertEquals("Tell us what to call you.", Validation.nickname("   "))
        assertNull(Validation.nickname("x".repeat(24)))
        assertNotNull(Validation.nickname("x".repeat(25)))
        assertNull("surrounding spaces are trimmed", Validation.nickname("  Ari  "))
        assertNull(Validation.nickname(" " + "x".repeat(24) + " "))
        assertNotNull(Validation.nickname(" " + "x".repeat(25) + " "))
    }

    @Test
    fun `title enforces the 80 character limit after trimming`() {
        assertEquals("Give this a title.", Validation.title(""))
        assertEquals("Give this a title.", Validation.title("  "))
        assertNull(Validation.title("x".repeat(80)))
        assertNotNull(Validation.title("x".repeat(81)))
        assertNull(Validation.title("  x  "))
        assertNull(Validation.title(" " + "x".repeat(80) + " "))
        assertNotNull(Validation.title(" " + "x".repeat(81) + " "))
    }

    @Test
    fun `story text enforces the 280 character limit after trimming`() {
        assertEquals("Write something first.", Validation.storyText(""))
        assertNull(Validation.storyText("x".repeat(280)))
        assertNotNull(Validation.storyText("x".repeat(281)))
        assertNull("trailing spaces must not count", Validation.storyText("x".repeat(280) + "   "))
        assertNotNull(Validation.storyText("x".repeat(281) + "   "))
    }

    @Test
    fun `validation limits match the documented contract`() {
        assertEquals(24, Validation.NICKNAME_MAX)
        assertEquals(80, Validation.TITLE_MAX)
        assertEquals(280, Validation.STORY_MAX)
        assertEquals(128, Validation.PASSWORD_MAX)
        assertEquals(254, Validation.EMAIL_MAX)
        assertEquals(6, Validation.INVITE_CODE_LENGTH)
    }

    // ------------------------------------------------------------------ email

    @Test
    fun `email rejects blank and over long values`() {
        assertEquals("Enter your email address.", Validation.email(""))
        assertEquals("Enter your email address.", Validation.email("   "))
        assertEquals("That email address is too long.", Validation.email("a".repeat(250) + "@x.co"))
        assertNull("254 characters is the inclusive limit", Validation.email("a".repeat(248) + "@x.co"))
    }

    @Test
    fun `email accepts uppercase and surrounding spaces`() {
        assertNull(Validation.email("  Person@Example.COM  "))
        assertNull(Validation.email("a@b.co"))
        assertNotNull(Validation.email("a@b"))
    }

    // ------------------------------------------------------------- invite code

    @Test
    fun `invite code accepts the full safe alphabet`() {
        assertNull(Validation.inviteCode("ABCDEF"))
        assertNull(Validation.inviteCode("abcde2"))
        assertNull(Validation.inviteCode("234567"))
        assertNull(Validation.inviteCode(" ab2cd3 "))
    }

    @Test
    fun `invite code rejects wrong length`() {
        assertEquals("Enter an invite code.", Validation.inviteCode(""))
        assertEquals("Enter an invite code.", Validation.inviteCode("   "))
        assertEquals("Use a 6-character invite code.", Validation.inviteCode("ABCDE"))
        assertEquals("Use a 6-character invite code.", Validation.inviteCode("ABCDEFG"))
    }

    @Test
    fun `invite code rejects look alike characters`() {
        val charError = "That code contains characters that are not used in invite codes."
        for (code in listOf("ABCDEI", "ABCDEL", "ABCDEO", "ABCDE0", "ABCDE1", "ABCDE-", "ABC!EF")) {
            assertEquals("expected rejection for '$code'", charError, Validation.inviteCode(code))
        }
    }

    // ----------------------------------------------------------------- radius

    @Test
    fun `radius accepts the inclusive bounds and trims`() {
        assertEquals(50, Validation.radiusMeters("50"))
        assertEquals(5_000, Validation.radiusMeters("5000"))
        assertEquals(200, Validation.radiusMeters(" 200 "))
        assertEquals(1_000, Validation.radiusMeters("1000"))
    }

    @Test
    fun `radius rejects out of range and non integer input`() {
        assertNull(Validation.radiusMeters("49"))
        assertNull(Validation.radiusMeters("5001"))
        assertNull(Validation.radiusMeters("-200"))
        assertNull(Validation.radiusMeters("0"))
        assertNull(Validation.radiusMeters("200.0"))
        assertNull(Validation.radiusMeters("abc"))
        assertNull(Validation.radiusMeters(""))
    }

    // ------------------------------------------------------------- coordinates

    @Test
    fun `parse latitude accepts valid decimal degrees`() {
        assertEquals(1.3521, Validation.parseLatitude("1.3521")!!, 1e-9)
        assertEquals(1.3521, Validation.parseLatitude("  1.3521  ")!!, 1e-9)
        assertEquals(-45.123456, Validation.parseLatitude("-45.123456")!!, 1e-9)
        assertEquals(90.0, Validation.parseLatitude("90")!!, 1e-9)
        assertEquals(-90.0, Validation.parseLatitude("-90")!!, 1e-9)
        assertEquals(0.0, Validation.parseLatitude("0")!!, 1e-9)
        assertEquals(12.5, Validation.parseLatitude("+12.5")!!, 1e-9)
    }

    @Test
    fun `parse latitude rejects out of range values`() {
        assertNull(Validation.parseLatitude("90.0001"))
        assertNull(Validation.parseLatitude("-90.0001"))
        assertNull(Validation.parseLatitude("91"))
        assertNull(Validation.parseLatitude("-300"))
        assertNull("1e3 is 1000 degrees", Validation.parseLatitude("1e3"))
    }

    @Test
    fun `parse latitude rejects non numeric and non finite input`() {
        assertNull(Validation.parseLatitude(""))
        assertNull(Validation.parseLatitude("   "))
        assertNull(Validation.parseLatitude("abc"))
        assertNull(Validation.parseLatitude("1.3521abc"))
        assertNull(Validation.parseLatitude("NaN"))
        assertNull(Validation.parseLatitude("Infinity"))
        assertNull(Validation.parseLatitude("-Infinity"))
        assertNull(Validation.parseLatitude("0x10"))
        assertNull("comma decimals are rejected, not silently truncated", Validation.parseLatitude("1,5"))
        assertNull(Validation.parseLatitude("1 5"))
    }

    @Test
    fun `parse longitude accepts valid decimal degrees`() {
        assertEquals(103.8198, Validation.parseLongitude("103.8198")!!, 1e-9)
        assertEquals(180.0, Validation.parseLongitude("180")!!, 1e-9)
        assertEquals(-180.0, Validation.parseLongitude("-180")!!, 1e-9)
        assertEquals(170.0, Validation.parseLongitude("1.7e2")!!, 1e-9)
    }

    @Test
    fun `parse longitude rejects out of range and junk`() {
        assertNull(Validation.parseLongitude("180.0001"))
        assertNull(Validation.parseLongitude("-180.0001"))
        assertNull(Validation.parseLongitude("1e3"))
        assertNull(Validation.parseLongitude("abc"))
        assertNull(Validation.parseLongitude(""))
        assertNull(Validation.parseLongitude("NaN"))
        assertNull(Validation.parseLongitude("12,5"))
    }

    @Test
    fun `coordinate range helpers reject non finite values`() {
        assertTrue(Validation.latitudeInRange(0.0))
        assertTrue(Validation.latitudeInRange(90.0))
        assertTrue(Validation.latitudeInRange(-90.0))
        assertFalse(Validation.latitudeInRange(90.0001))
        assertFalse(Validation.latitudeInRange(Double.NaN))
        assertFalse(Validation.latitudeInRange(Double.POSITIVE_INFINITY))
        assertTrue(Validation.longitudeInRange(180.0))
        assertFalse(Validation.longitudeInRange(180.5))
        assertFalse(Validation.longitudeInRange(Double.NaN))
        assertFalse(Validation.longitudeInRange(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun `parsed coordinates survive a formatting round trip`() {
        // Defect #2 was a numeric pre-fill that turned 1.3521 into 0.0135.
        val raw = "1.3521"
        val parsed = Validation.parseLatitude(raw)!!
        assertEquals(1.3521, parsed, 1e-9)
        assertEquals(raw, String.format("%.4f", parsed))
    }
}


