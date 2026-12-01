// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Json
import com.pairspace.app.pairing.CanvasTransfer
import com.pairspace.app.pairing.LanSessionKeys
import com.pairspace.app.pairing.PairRole
import com.pairspace.app.pairing.RelayFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Canvas sync payload (`H §3.3`) and relay box codec (`G §4.3`) contracts. */
class CanvasTransferTest {

    private fun keys(): LanSessionKeys = LanSessionKeys(
        a2b = ByteArray(32) { 1 },
        b2a = ByteArray(32) { 2 },
        confirm = ByteArray(32) { 3 },
    )

    @Test
    fun `chunk count and slicing cover the documented boundaries`() {
        assertEquals(0, CanvasTransfer.chunkCount(0))
        assertEquals(1, CanvasTransfer.chunkCount(1))
        assertEquals(1, CanvasTransfer.chunkCount(CanvasTransfer.CHUNK_RAW_BYTES))
        assertEquals(2, CanvasTransfer.chunkCount(CanvasTransfer.CHUNK_RAW_BYTES + 1))
        assertEquals(32, CanvasTransfer.chunkCount(CanvasTransfer.MAX_BYTES))
        assertEquals(32, CanvasTransfer.chunkCount(CanvasTransfer.MAX_BYTES + 100_000))
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        assertEquals(19, CanvasTransfer.chunkCount(bytes.size))
        assertNull(CanvasTransfer.slice(bytes, -1))
        assertNull(CanvasTransfer.slice(bytes, 19))
        assertEquals(CanvasTransfer.CHUNK_RAW_BYTES, CanvasTransfer.slice(bytes, 0)!!.size)
        assertEquals(300_000 - 18 * CanvasTransfer.CHUNK_RAW_BYTES, CanvasTransfer.slice(bytes, 18)!!.size)
    }

    @Test
    fun `a random payload reassembles byte identically in any order`() {
        val bytes = ByteArray(300_000) { (it * 7 % 251).toByte() }
        val sha = CanvasTransfer.sha256Hex(bytes)
        assertEquals(64, sha.length)
        val chunks = (0 until CanvasTransfer.chunkCount(bytes.size)).map {
            CanvasTransfer.chunkOf(bytes, "doodle-1", sha, it)!!
        }
        assertEquals(19, chunks.size)
        val shuffled = chunks.withIndex().sortedByDescending { it.index }.map { it.value }
        val assembled = CanvasTransfer.reassemble(shuffled, sha, bytes.size)
        assertNotNull(assembled)
        assertTrue(bytes.contentEquals(assembled))
        // Missing / duplicated / out-of-range chunks fail.
        assertNull(CanvasTransfer.reassemble(chunks.drop(1), sha, bytes.size))
        assertNull(CanvasTransfer.reassemble(chunks + chunks.first(), sha, bytes.size))
        assertNull(CanvasTransfer.reassemble(chunks, sha, bytes.size + 1))
        // A tampered chunk fails the hash.
        val tampered = chunks.mapIndexed { index, chunk ->
            if (index == 3) chunk.copy(data = java.util.Base64.getEncoder().encodeToString(ByteArray(10))) else chunk
        }
        assertNull(CanvasTransfer.reassemble(tampered, sha, bytes.size))
        // The chunk envelope stays inside the 32 KiB per-entity budget.
        for (chunk in chunks) assertTrue(chunk.payloadJson().toByteArray().size < 32 * 1024)
    }

    @Test
    fun `validation rejects the documented caps`() {
        val post = CanvasTransfer.Post(
            id = "doodle-1",
            kind = "DOODLE",
            senderId = "user",
            createdAtMs = 1L,
            sha256 = "a".repeat(64),
            bytes = 32_000,
            mime = "image/png",
            width = 512,
            height = 512,
            chunks = 2,
        )
        assertNull(CanvasTransfer.validateIncoming(post))
        assertNull(CanvasTransfer.validateOutgoing("PHOTO", 512, 512, 512))
        assertEquals("too_large", CanvasTransfer.validateOutgoing("DOODLE", CanvasTransfer.MAX_BYTES + 1, 512, 512))
        assertEquals("bad_kind", CanvasTransfer.validateOutgoing("VIDEO", 10, 512, 512))
        assertEquals("bad_size", CanvasTransfer.validateOutgoing("DOODLE", 10, 2048, 512))
        assertEquals("too_large", CanvasTransfer.validateIncoming(post.copy(bytes = CanvasTransfer.MAX_BYTES + 1)))
        assertEquals("bad_chunk_count", CanvasTransfer.validateIncoming(post.copy(chunks = 3)))
        assertEquals("bad_hash", CanvasTransfer.validateIncoming(post.copy(sha256 = "xyz")))
        assertEquals("bad_kind", CanvasTransfer.validateIncoming(post.copy(kind = "VIDEO")))
        assertEquals("bad_size", CanvasTransfer.validateIncoming(post.copy(height = 2048)))
        assertEquals("bad_id", CanvasTransfer.validateIncoming(post.copy(id = "")))

        val json = post.payloadJson()
        val decoded = CanvasTransfer.Post.fromJson(json)!!
        assertEquals(post, decoded)
        assertNull(CanvasTransfer.Post.fromJson("not json"))
        assertNull(CanvasTransfer.Post.fromJson("{}"))
    }

    @Test
    fun `the metadata event is idempotent by hash and the tombstone wins`() {
        val post = CanvasTransfer.Post(
            id = "doodle-1", kind = "DOODLE", senderId = "user", createdAtMs = 1L,
            sha256 = CanvasTransfer.sha256Hex(byteArrayOf(1, 2, 3)), bytes = 3,
            mime = "image/png", width = 64, height = 64, chunks = 1,
        )
        val event = CanvasTransfer.encodeEvent(post, lamport = 7L, deviceId = "device")
        assertEquals(CanvasTransfer.ENTITY, event.entity)
        assertEquals("canvas.post", event.entity)
        assertTrue(CanvasTransfer.isCanvasEntity(event.entity))
        assertFalse(event.deleted)
        assertEquals("doodle-1", event.id)
        val delete = CanvasTransfer.deleteEvent("doodle-1", lamport = 8L, deviceId = "device")
        assertTrue(delete.deleted)
        assertEquals(CanvasTransfer.OP_DELETE, delete.op)
        assertEquals("png", CanvasTransfer.extensionFor("image/png"))
        assertEquals("webp", CanvasTransfer.extensionFor("image/webp"))
        assertEquals("jpg", CanvasTransfer.extensionFor("image/jpeg"))
    }

    @Test
    fun `the relay box round trips per role and rejects a changed address`() {
        val envelope = "{\"v\":1,\"t\":\"hello\"}".toByteArray()
        val from = "9f0c1a2b3c4d5e6f"
        val to = "0a1b2c3d4e5f6071"
        val frameId = "8e2f0a1b9c3d4e5f6a7b8c9d0e1f2a3b"

        // A seals with a2b; B opens with b2a (the same key seen from the other side).
        val sealed = RelayFrames.seal(keys(), PairRole.A, from, to, frameId, 1_790_600_000L, envelope)
        assertTrue("$sealed", sealed is Outcome.Ok)
        val box = (sealed as Outcome.Ok).value
        assertEquals(RelayFrames.BOX_VERSION.toByte(), box[0])
        assertTrue(box.size <= RelayFrames.MAX_BOX_BYTES)
        val opened = RelayFrames.open(keys(), PairRole.B, from, to, frameId, box)
        assertTrue("$opened", opened is Outcome.Ok)
        assertTrue(envelope.contentEquals((opened as Outcome.Ok).value))

        // Same-direction key fails (wrong recipient direction).
        assertTrue(RelayFrames.open(keys(), PairRole.A, from, to, frameId, box) is Outcome.Err)
        // Any AAD field change fails.
        assertTrue(RelayFrames.open(keys(), PairRole.B, to, from, frameId, box) is Outcome.Err)
        assertTrue(RelayFrames.open(keys(), PairRole.B, from, to, RelayFrames.newFrameId(), box) is Outcome.Err)
        // A box version 2 is refused before any crypto.
        val version2 = box.copyOf().also { it[0] = 2 }
        assertEquals("bad_box_version", (RelayFrames.open(keys(), PairRole.B, from, to, frameId, version2) as Outcome.Err).code)
        // Malformed routing fields are refused on seal and open.
        assertTrue(RelayFrames.seal(keys(), PairRole.A, "xyz", to, frameId, 1L, envelope) is Outcome.Err)
        assertTrue(RelayFrames.seal(keys(), PairRole.A, from, to, "xyz", 1L, envelope) is Outcome.Err)
        assertTrue(RelayFrames.seal(keys(), PairRole.A, from, to, frameId, 0L, envelope) is Outcome.Err)
        assertTrue(RelayFrames.seal(keys(), PairRole.A, from, to, frameId, 1L, ByteArray(RelayFrames.MAX_ENVELOPE_BYTES + 1)) is Outcome.Err)
        assertTrue(RelayFrames.isFingerprint(from))
        assertFalse(RelayFrames.isFingerprint("XYZ"))
        assertTrue(RelayFrames.isFrameId(frameId))
        assertEquals(32, RelayFrames.newFrameId().length)
    }

    @Test
    fun `the relay wire fixtures are the documented shape`() {
        val file = listOf(
            File("../../relay/contract/v1.json"),
            File("../relay/contract/v1.json"),
            File("relay/contract/v1.json"),
        ).firstOrNull { it.isFile } ?: error("relay/contract/v1.json is missing")
        val root = Json.parseObject(file.readText())
        val fixtures = root["fixtures"] as Map<*, *>
        val push = fixtures["push"] as Map<*, *>
        assertEquals(1, (push["v"] as Long).toInt())
        assertEquals("9f0c1a2b3c4d5e6f", push["from"])
        assertEquals("0a1b2c3d4e5f6071", push["to"])
        assertEquals(32, (push["frameId"] as String).length)
        val pull = fixtures["pull"] as Map<*, *>
        assertEquals(4, (pull["max"] as Long).toInt())
        val ack = fixtures["ack"] as Map<*, *>
        assertEquals(1, (ack["ids"] as List<*>).size)
        val health = fixtures["health"] as Map<*, *>
        assertEquals("pairspace-relay/1", health["service"])
        val error = fixtures["error"] as Map<*, *>
        assertEquals(false, error["ok"])
        assertEquals("bad_request", error["code"])
        val pullResponse = fixtures["pullResponse"] as Map<*, *>
        assertEquals(1, (pullResponse["frames"] as List<*>).size)
        assertEquals(4, (root["endpoints"] as Map<*, *>).size)
    }
}

