// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.backup.BackupArchiveReader
import com.pairspace.app.domain.backup.BackupArchiveWriter
import com.pairspace.app.domain.backup.BackupCrypto
import com.pairspace.app.domain.backup.BackupEntryKind
import com.pairspace.app.domain.backup.BackupEntrySource
import com.pairspace.app.domain.backup.BackupFormat
import com.pairspace.app.domain.backup.BackupManifestCodec
import com.pairspace.app.domain.backup.BackupPaths
import com.pairspace.app.domain.backup.FieldEnvelope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Round-trip and failure contract for the streaming archive
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.3–§1.5, §1.14).
 */
class BackupArchiveTest {

    private val passphrase = "correct horse battery staple".toCharArray()

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifest(db: ByteArray, files: Map<String, ByteArray>): BackupManifestCodec.BackupManifest =
        BackupManifestCodec.BackupManifest(
            createdAt = 1_733_000_000_000L,
            app = BackupManifestCodec.AppInfo(versionName = "1.1.0", versionCode = 3, schemaVersion = 6),
            schemaVersion = 6,
            database = BackupManifestCodec.DatabaseInfo(
                entry = BackupPaths.DB_ENTRY,
                schemaVersion = 6,
                size = db.size.toLong(),
                sha256 = sha(db),
                tables = listOf("users", "messages"),
            ),
            files = files.entries.sortedBy { it.key }.map { BackupManifestCodec.FileInfo(it.key, it.value.size.toLong(), sha(it.value)) },
            prefs = listOf(BackupManifestCodec.PrefsBlock("pairspace_settings", mapOf("theme_mode" to "DARK"))),
            fieldColumns = listOf(BackupManifestCodec.FieldColumn("messages", listOf("text"))),
            counts = mapOf("messages" to 2),
            omitted = listOf("backend_token"),
        )

    private fun sources(db: ByteArray, files: Map<String, ByteArray>): List<BackupEntrySource> {
        val list = ArrayList<BackupEntrySource>()
        list.add(BackupEntrySource(BackupPaths.DB_ENTRY, BackupEntryKind.DATABASE, db.size.toLong(), sha(db)) { ByteArrayInputStream(db) })
        for ((entry, bytes) in files.entries.sortedBy { it.key }) {
            list.add(BackupEntrySource(entry, BackupEntryKind.FILE, bytes.size.toLong(), sha(bytes)) { ByteArrayInputStream(bytes) })
        }
        return list
    }

    private fun archive(db: ByteArray, files: Map<String, ByteArray>, passphrase: CharArray = this.passphrase): ByteArray {
        val out = ByteArrayOutputStream()
        val result = BackupArchiveWriter(out, passphrase) { 1L }.write(manifest(db, files), sources(db, files))
        assertTrue("write failed: $result", result is Outcome.Ok)
        return out.toByteArray()
    }

    private fun read(bytes: ByteArray, passphrase: CharArray = this.passphrase, collected: MutableMap<String, ByteArray> = mutableMapOf()): Outcome<BackupManifestCodec.BackupManifest> {
        val header = (BackupFormat.readHeader(bytes) as? Outcome.Ok)?.value
            ?: return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "test archive has no header")
        val keys = BackupCrypto.deriveKeys(passphrase, header.header.salt, header.header.iterations)
        val reader = BackupArchiveReader(ByteArrayInputStream(bytes), keys)
        val readHeader = reader.readHeader()
        if (readHeader is Outcome.Err) return readHeader
        val readManifest = reader.readManifest()
        if (readManifest is Outcome.Err) return readManifest
        val entries = reader.forEachEntry { entry, input ->
            collected[entry.entry] = input.readBytes()
            Outcome.Ok(Unit)
        }
        if (entries is Outcome.Err) return entries
        return readManifest
    }

    @Test
    fun `a round trip preserves a multi chunk payload byte for byte`() {
        val db = ByteArray(3_000) { (it % 251).toByte() }
        val big = ByteArray(BackupFormat.CHUNK_SIZE + 700) { (it % 199).toByte() }
        val files = mapOf("store/photos/big.jpg" to big, "doodles/small.png" to byteArrayOf(1, 2, 3))
        val bytes = archive(db, files)
        val collected = mutableMapOf<String, ByteArray>()
        val result = read(bytes, collected = collected)
        assertTrue("read failed: $result", result is Outcome.Ok)
        assertEquals(BackupPaths.DB_ENTRY, collected.keys.first())
        assertArrayEquals(db, collected.getValue(BackupPaths.DB_ENTRY))
        assertArrayEquals(big, collected.getValue("store/photos/big.jpg"))
        assertArrayEquals(byteArrayOf(1, 2, 3), collected.getValue("doodles/small.png"))
        val manifest = (result as Outcome.Ok).value
        assertEquals(2, manifest.files.size)
    }

    @Test
    fun `a wrong passphrase fails on the header tag and yields no entries`() {
        val bytes = archive(byteArrayOf(1, 2, 3), mapOf("store/photos/a.jpg" to byteArrayOf(4, 5)))
        val collected = mutableMapOf<String, ByteArray>()
        val result = read(bytes, "not the passphrase at all".toCharArray(), collected)
        assertTrue(result is Outcome.Err)
        assertEquals(BackupFormat.ERR_WRONG_PASSPHRASE, (result as Outcome.Err).code)
        assertTrue(collected.isEmpty())
    }

    @Test
    fun `a damaged chunk fails its tag`() {
        val bytes = archive(ByteArray(5_000) { it.toByte() }, emptyMap())
        val damaged = bytes.copyOf()
        damaged[150] = (damaged[150].toInt() xor 0x40).toByte()
        val result = read(damaged)
        assertTrue(result is Outcome.Err)
    }

    @Test
    fun `a truncated archive fails cleanly`() {
        val bytes = archive(ByteArray(4_000) { it.toByte() }, mapOf("store/photos/a.jpg" to ByteArray(2_000)))
        val truncated = bytes.copyOf(bytes.size - 20)
        val result = read(truncated)
        assertTrue(result is Outcome.Err)
    }

    @Test
    fun `data after the final chunk is trailing data`() {
        val bytes = archive(byteArrayOf(7), emptyMap())
        val padded = bytes + byteArrayOf(0, 0, 0, 0, 0)
        val result = read(padded)
        assertTrue(result is Outcome.Err)
        assertEquals(BackupFormat.ERR_TRAILING_DATA, (result as Outcome.Err).code)
    }

    @Test
    fun `reordered chunks are rejected`() {
        val bytes = archive(ByteArray(BackupFormat.CHUNK_SIZE + 10) { it.toByte() }, emptyMap())
        val header = (BackupFormat.readHeader(bytes) as Outcome.Ok).value.header
        var offset = BackupFormat.HEADER_BYTES
        val frames = ArrayList<ByteArray>()
        while (offset < bytes.size) {
            val headerBytes = bytes.copyOfRange(offset, offset + BackupFormat.CHUNK_HEADER_BYTES)
            val declared = (BackupFormat.readChunkHeader(headerBytes) as Outcome.Ok).value
            val total = BackupFormat.CHUNK_HEADER_BYTES + declared.ciphertextLength
            frames.add(bytes.copyOfRange(offset, offset + total))
            offset += total
        }
        assertTrue(frames.size >= 4)
        val swapped = ByteArrayOutputStream()
        swapped.write(bytes, 0, BackupFormat.HEADER_BYTES)
        frames[0].let { swapped.write(it) }
        frames[2].let { swapped.write(it) }
        frames[1].let { swapped.write(it) }
        for (index in 3 until frames.size) swapped.write(frames[index])
        assertEquals(header.totalChunks, frames.size)
        val result = read(swapped.toByteArray())
        assertTrue(result is Outcome.Err)
        assertEquals(BackupFormat.ERR_CHUNK_OUT_OF_ORDER, (result as Outcome.Err).code)
    }

    @Test
    fun `an empty file entry round trips`() {
        val bytes = archive(byteArrayOf(1), mapOf("albums/empty.png" to ByteArray(0)))
        val collected = mutableMapOf<String, ByteArray>()
        val result = read(bytes, collected = collected)
        assertTrue("$result", result is Outcome.Ok)
        assertEquals(0, collected.getValue("albums/empty.png").size)
    }

    @Test
    fun `the field envelope binds a value to its column`() {
        val keys = BackupCrypto.deriveKeys(passphrase, ByteArray(32) { 2 }, 120_000)
        val wrapped = FieldEnvelope.wrap(keys, "messages", "text", "hello there")
        assertTrue(wrapped.startsWith("benc:v1:"))
        assertEquals("hello there", (FieldEnvelope.unwrap(keys, "messages", "text", wrapped) as Outcome.Ok).value)
        assertEquals("", (FieldEnvelope.unwrap(keys, "messages", "text", "") as Outcome.Ok).value)
        assertTrue("a cell moved to another column must fail", FieldEnvelope.unwrap(keys, "messages", "title", wrapped) is Outcome.Err)
        assertTrue("a cell moved to another table must fail", FieldEnvelope.unwrap(keys, "memories", "text", wrapped) is Outcome.Err)
        assertTrue(FieldEnvelope.unwrap(keys, "messages", "text", "enc:v1:abc:def") is Outcome.Err)
        assertTrue(FieldEnvelope.unwrap(keys, "messages", "text", "plain legacy") is Outcome.Err)

        val other = BackupCrypto.deriveKeys("another long passphrase".toCharArray(), ByteArray(32) { 3 }, 120_000)
        assertTrue(FieldEnvelope.unwrap(other, "messages", "text", wrapped) is Outcome.Err)
    }

    @Test
    fun `the passphrase policy is normalized and validated`() {
        val composed = "e\u0301".toCharArray()
        assertEquals("é", String(com.pairspace.app.domain.backup.BackupPolicy.normalize(composed)))
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate("tooshort".toCharArray()) is Outcome.Err)
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate("correct horse battery".toCharArray()) is Outcome.Ok)
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate("            ".toCharArray()) is Outcome.Err)
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate("aaaaaaaaaaaaaaaa".toCharArray()) is Outcome.Err)
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate("short\u0007passphrase!".toCharArray()) is Outcome.Err)
        val astral = "😀😀😀😀😀😀😀".toCharArray() // 7 code points, 14 UTF-16 units
        assertTrue(com.pairspace.app.domain.backup.BackupPolicy.validate(astral) is Outcome.Err)
        assertEquals(
            com.pairspace.app.domain.backup.BackupPolicy.Strength.STRONG,
            com.pairspace.app.domain.backup.BackupPolicy.strength("Tr0ub4dor & Correct Horse".toCharArray()),
        )
        assertEquals(
            com.pairspace.app.domain.backup.BackupPolicy.Strength.WEAK,
            com.pairspace.app.domain.backup.BackupPolicy.strength("passwordpassword".toCharArray()),
        )
        assertEquals(BackupFormat.WRITE_ITERATIONS, com.pairspace.app.domain.backup.BackupPolicy.iterationsForWriter())
    }
}
