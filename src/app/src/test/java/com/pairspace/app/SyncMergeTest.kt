// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.pairing.SyncEvent
import com.pairspace.app.pairing.SyncMerge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The last-writer-wins merge of the paired sync streams: ordering, tombstones, duplicate
 * suppression and the "two versions" conflict path.
 */
class SyncMergeTest {

    private fun event(
        id: String = "01H8Z",
        entity: String = "chat",
        op: String = "upsert",
        payload: String = """{"text":"hello"}""",
        lamport: Long = 1L,
        deviceId: String = "device-a",
        deleted: Boolean = false,
    ): SyncEvent = SyncEvent(
        id = id,
        entity = entity,
        op = op,
        payloadJson = payload,
        lamport = lamport,
        deviceId = deviceId,
        deleted = deleted,
    )

    @Test
    fun `a new remote event is applied`() {
        val remote = event()
        val result = SyncMerge.merge(emptyList(), listOf(remote))
        assertEquals(listOf(remote), result.applied)
        assertTrue(result.conflicts.isEmpty())
        assertFalse(result.hasConflicts)
        assertEquals(listOf(remote), result.mergedInto(emptyList()))
    }

    @Test
    fun `an event already known by id and device is a duplicate`() {
        val local = event()
        assertTrue(SyncMerge.merge(listOf(local), listOf(local)).applied.isEmpty())
        assertTrue(SyncMerge.merge(listOf(local), listOf(local.copy(payloadJson = "other"))).applied.isEmpty())
        assertTrue(SyncMerge.merge(listOf(local), listOf(local.copy(lamport = 99))).applied.isEmpty())
    }

    @Test
    fun `an older remote event loses`() {
        val local = event(lamport = 5, deviceId = "device-a")
        val remote = event(lamport = 4, deviceId = "device-b")
        val result = SyncMerge.merge(listOf(local), listOf(remote))
        assertTrue(result.applied.isEmpty())
        assertTrue(result.conflicts.isEmpty())
        assertEquals(local, result.mergedInto(listOf(local)).single())
    }

    @Test
    fun `a newer remote event wins`() {
        val local = event(lamport = 4, deviceId = "device-a")
        val remote = event(lamport = 5, deviceId = "device-b")
        val result = SyncMerge.merge(listOf(local), listOf(remote))
        assertEquals(listOf(remote), result.applied)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(remote, result.mergedInto(listOf(local)).single())
    }

    @Test
    fun `lamport ties are broken by device id`() {
        val local = event(lamport = 7, deviceId = "device-a")
        val remote = event(lamport = 7, deviceId = "device-b")
        val forward = SyncMerge.merge(listOf(local), listOf(remote))
        assertEquals(listOf(remote), forward.applied)
        assertTrue("the same content is not a conflict", forward.conflicts.isEmpty())

        val backward = SyncMerge.merge(listOf(remote), listOf(local))
        assertTrue("the lower device id loses", backward.applied.isEmpty())
        assertTrue(backward.conflicts.isEmpty())
        assertEquals(remote, backward.mergedInto(listOf(remote)).single())
    }

    @Test
    fun `equal lamport different payload is a conflict and never a silent overwrite`() {
        val mine = event(lamport = 9, deviceId = "device-z", payload = """{"text":"mine"}""")
        val theirs = event(lamport = 9, deviceId = "device-a", payload = """{"text":"theirs"}""")

        val losing = SyncMerge.merge(listOf(mine), listOf(theirs))
        assertTrue("the lower device id loses the tie", losing.applied.isEmpty())
        assertEquals(1, losing.conflicts.size)
        assertEquals(mine, losing.conflicts[0].local)
        assertEquals(theirs, losing.conflicts[0].remote)
        assertEquals(mine.id, losing.conflicts[0].id)
        assertEquals(
            "the local version must survive a conflicting tie",
            mine.payloadJson,
            losing.mergedInto(listOf(mine)).single().payloadJson,
        )

        val winning = SyncMerge.merge(listOf(theirs), listOf(mine))
        assertEquals(listOf(mine), winning.applied)
        assertEquals("the tie is still surfaced to the user", 1, winning.conflicts.size)
        assertEquals(mine, winning.mergedInto(listOf(theirs)).single())
    }

    @Test
    fun `a tombstone wins over older content`() {
        val content = event(lamport = 3, deviceId = "device-a")
        val tombstone = event(lamport = 4, deviceId = "device-b", op = "delete", deleted = true)
        val result = SyncMerge.merge(listOf(content), listOf(tombstone))
        assertEquals(listOf(tombstone), result.applied)
        assertTrue(result.conflicts.isEmpty())
        assertTrue(result.mergedInto(listOf(content)).single().deleted)
    }

    @Test
    fun `a tombstone wins when the lamport ties`() {
        val content = event(lamport = 5, deviceId = "device-z")
        val tombstone = event(lamport = 5, deviceId = "device-a", op = "delete", deleted = true)
        val result = SyncMerge.merge(listOf(content), listOf(tombstone))
        assertEquals(listOf(tombstone), result.applied)
        assertTrue("deleting content is a resolution, not an unresolved conflict", result.conflicts.isEmpty())
        assertTrue(result.mergedInto(listOf(content)).single().deleted)
    }

    @Test
    fun `older content cannot revive a tombstone`() {
        val tombstone = event(lamport = 5, deviceId = "device-a", op = "delete", deleted = true)
        val stale = event(lamport = 4, deviceId = "device-b")
        val result = SyncMerge.merge(listOf(tombstone), listOf(stale))
        assertTrue(result.applied.isEmpty())
        assertTrue(result.conflicts.isEmpty())
        assertTrue(result.mergedInto(listOf(tombstone)).single().deleted)
    }

    @Test
    fun `a newer write revives a tombstone`() {
        val tombstone = event(lamport = 5, deviceId = "device-a", op = "delete", deleted = true)
        val revived = event(lamport = 6, deviceId = "device-b", payload = """{"text":"back"}""")
        val result = SyncMerge.merge(listOf(tombstone), listOf(revived))
        assertEquals(listOf(revived), result.applied)
        assertFalse(result.mergedInto(listOf(tombstone)).single().deleted)
    }

    @Test
    fun `duplicates inside one remote batch are applied once`() {
        val remote = event(lamport = 3)
        val result = SyncMerge.merge(emptyList(), listOf(remote, remote, remote))
        assertEquals(1, result.applied.size)
        assertEquals(remote, result.applied.single())
    }

    @Test
    fun `rows merge independently and the outcome is order independent`() {
        val local = listOf(
            event(id = "a", lamport = 1, deviceId = "device-a"),
            event(id = "b", lamport = 5, deviceId = "device-a"),
        )
        val remote = listOf(
            event(id = "a", lamport = 2, deviceId = "device-b"),
            event(id = "b", lamport = 4, deviceId = "device-b"),
            event(id = "c", lamport = 1, deviceId = "device-b"),
        )
        val result = SyncMerge.merge(local, remote)
        assertEquals(setOf("a", "c"), result.applied.map { it.id }.toSet())

        val merged = result.mergedInto(local)
        assertEquals(3, merged.size)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertEquals(2L, merged.first { it.id == "a" }.lamport)
        assertEquals(5L, merged.first { it.id == "b" }.lamport)

        val again = SyncMerge.merge(merged, local)
        assertTrue("merging the originals again must be a no-op", again.applied.isEmpty())
        assertTrue(again.conflicts.isEmpty())
        assertEquals(merged, again.mergedInto(merged))
    }

    @Test
    fun `merge does not modify its inputs`() {
        val local = mutableListOf(event())
        val remote = mutableListOf(event(id = "other", lamport = 2))
        val localBefore = local.toList()
        val remoteBefore = remote.toList()
        SyncMerge.merge(local, remote)
        assertEquals(localBefore, local)
        assertEquals(remoteBefore, remote)
    }

    @Test
    fun `the merge order is lamport then tombstone then device`() {
        assertTrue(SyncMerge.compare(event(lamport = 2), event(lamport = 1)) > 0)
        assertTrue(SyncMerge.compare(event(lamport = 1), event(lamport = 2)) < 0)
        assertTrue(
            "a tombstone outranks content at the same lamport",
            SyncMerge.compare(event(lamport = 3, deleted = true), event(lamport = 3)) > 0,
        )
        assertTrue(
            "the device id breaks a full tie",
            SyncMerge.compare(event(lamport = 3, deviceId = "device-b"), event(lamport = 3, deviceId = "device-a")) > 0,
        )
        assertEquals(
            0,
            SyncMerge.compare(event(lamport = 3, deviceId = "device-a"), event(lamport = 3, deviceId = "device-a")),
        )
        assertFalse(SyncMerge.sameContent(event(), event(payload = """{"text":"other"}""")))
        assertTrue(SyncMerge.sameContent(event(), event()))
    }
}
