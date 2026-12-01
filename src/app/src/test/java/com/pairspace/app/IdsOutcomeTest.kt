// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Audit D-11: `Ids` and `Outcome` had zero assertions. */
class IdsOutcomeTest {

    private val inviteAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    @Test
    fun `new id is a unique uuid`() {
        val ids = List(10_000) { Ids.newId() }
        assertTrue("duplicate id generated", ids.toSet().size == ids.size)
        val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        for (id in ids.take(500)) {
            assertEquals("bad length for $id", 36, id.length)
            assertTrue("not a uuid: $id", uuid.matches(id))
        }
    }

    @Test
    fun `invite code uses only the look-alike free alphabet`() {
        for (code in List(500) { Ids.inviteCode() }) {
            assertEquals("bad length: $code", 6, code.length)
            for (character in code) {
                assertTrue("'$character' is not in the invite alphabet ($code)", character in inviteAlphabet)
            }
            for (banned in listOf('0', '1', 'I', 'L', 'O')) {
                assertFalse("banned look-alike '$banned' in $code", code.contains(banned))
            }
        }
    }

    @Test
    fun `invite code honours the requested length`() {
        assertEquals("", Ids.inviteCode(length = 0))
        assertEquals(1, Ids.inviteCode(length = 1).length)
        assertEquals(12, Ids.inviteCode(length = 12).length)
        assertTrue(Ids.inviteCode(length = 12).all { it in inviteAlphabet })
    }

    @Test
    fun `invite code is deterministic for a seeded random`() {
        assertEquals(Ids.inviteCode(Random(42)), Ids.inviteCode(Random(42)))
        assertNotEquals(Ids.inviteCode(Random(1)), Ids.inviteCode(Random(2)))
    }

    @Test
    fun `normalize invite code trims and uppercases`() {
        assertEquals("AB2CD3", Ids.normalizeInviteCode(" ab2cd3 "))
        assertEquals("AB2CD3", Ids.normalizeInviteCode("AB2CD3"))
        assertEquals("", Ids.normalizeInviteCode(""))
        assertEquals("", Ids.normalizeInviteCode("   "))
    }

    @Test
    fun `outcome map transforms ok values`() {
        val mapped = Outcome.Ok(2).map { it * 3 }
        assertEquals(Outcome.Ok(6), mapped)
        assertEquals(6, mapped.valueOrNull()!!)
        assertEquals(Outcome.Ok("2!"), Outcome.Ok(2).map { "$it!" })
    }

    @Test
    fun `outcome map preserves an error unchanged`() {
        val error: Outcome<Int> = Outcome.Err("network", "no route")
        val mapped = error.map { it * 3 }
        assertEquals(Outcome.Err("network", "no route"), mapped)
        assertNull(mapped.valueOrNull())
        assertTrue(mapped is Outcome.Err)
    }

    @Test
    fun `outcome value or null exposes only ok values`() {
        assertEquals("value", Outcome.Ok("value").valueOrNull())
        assertNull(Outcome.Err("code", "message").valueOrNull())
    }
}


