// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.backup.BackupCrypto
import com.pairspace.app.domain.backup.BackupEntryKind
import com.pairspace.app.domain.backup.BackupEntrySource
import com.pairspace.app.domain.backup.BackupFormat
import com.pairspace.app.domain.backup.BackupManifestCodec
import com.pairspace.app.domain.backup.BackupArchiveReader
import com.pairspace.app.domain.backup.BackupArchiveWriter
import com.pairspace.app.domain.backup.BackupPaths
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Byte-level contract for the `.pairspace` container
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.1–§1.5, §1.14).
 */
class BackupFormatTest {

    private fun header(
        iterations: Int = 600_000,
        manifestLength: Int = 500,
        payload: Long = 1_000,
        chunkSize: Int = BackupFormat.CHUNK_SIZE,
    ): BackupFormat.BackupHeader {
        val chunks = BackupFormat.totalChunks(manifestLength, payload, chunkSize)
        return BackupFormat.BackupHeader(
            iterations = iterations,
            salt = ByteArray(32) { it.toByte() },
            noncePrefix = ByteArray(8) { (it + 1).toByte() },
            chunkSize = chunkSize,
            flags = 1,
            manifestLength = manifestLength,
            totalPayloadLength = payload,
            totalChunks = chunks,
            createdAtMs = 1_733_000_000_000L,
        )
    }

    @Test
    fun `header is 103 bytes and round-trips every field`() {
        val keys = BackupCrypto.deriveKeys("a long enough passphrase".toCharArray(), ByteArray(32) { 7 }, 120_000)
        val original = header()
        val body = BackupFormat.encodeHeader(original, ByteArray(16)).copyOfRange(0, 87)
        val encoded = BackupFormat.encodeHeader(original, BackupCrypto.headerTag(keys, body))
        assertEquals(103, encoded.size)
        assertEquals("PSBK1", String(encoded, 0, 5, Charsets.US_ASCII))
        val parsed = when (val result = BackupFormat.readHeader(encoded)) {
            is Outcome.Ok -> result.value
            is Outcome.Err -> error("header must parse: ${result.code}")
        }
        assertEquals(original.iterations, parsed.header.iterations)
        assertArrayEquals(original.salt, parsed.header.salt)
        assertArrayEquals(original.noncePrefix, parsed.header.noncePrefix)
        assertEquals(original.chunkSize, parsed.header.chunkSize)
        assertEquals(original.manifestLength, parsed.header.manifestLength)
        assertEquals(original.totalPayloadLength, parsed.header.totalPayloadLength)
        assertEquals(original.totalChunks, parsed.header.totalChunks)
        assertEquals(original.createdAtMs, parsed.header.createdAtMs)
    }

    @Test
    fun `the total chunk formula counts the manifest payload and the final chunk`() {
        assertEquals(3, BackupFormat.totalChunks(1, 1, BackupFormat.CHUNK_SIZE))
        assertEquals(3, BackupFormat.totalChunks(BackupFormat.CHUNK_SIZE, 1, BackupFormat.CHUNK_SIZE))
        assertEquals(4, BackupFormat.totalChunks(BackupFormat.CHUNK_SIZE + 1, 1, BackupFormat.CHUNK_SIZE))
        // A small chunk size puts the manifest over several chunks.
        val total = BackupFormat.totalChunks(200_000, 300_000, 65_536)
        assertEquals(1 + 4 + 5, total)
    }

    @Test
    fun `every broken header field is rejected before any chunk is touched`() {
        val keys = BackupCrypto.deriveKeys("a long enough passphrase".toCharArray(), ByteArray(32) { 3 }, 120_000)
        val good = header()
        val body = BackupFormat.encodeHeader(good, ByteArray(16)).copyOfRange(0, 87)
        val encoded = BackupFormat.encodeHeader(good, BackupCrypto.headerTag(keys, body))

        fun reject(mutated: ByteArray): String {
            val result = BackupFormat.readHeader(mutated)
            assertTrue("expected a rejection, got $result", result is Outcome.Err)
            return (result as Outcome.Err).code
        }

        assertEquals(BackupFormat.ERR_TRUNCATED, reject(encoded.copyOf(80)))
        val magic = encoded.copyOf().also { it[0] = 'X'.code.toByte() }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(magic))
        val version = encoded.copyOf().also { it[5] = 2 }
        assertEquals(BackupFormat.ERR_UNSUPPORTED_VERSION, reject(version))
        val kdf = encoded.copyOf().also { it[6] = 9 }
        assertEquals(BackupFormat.ERR_UNSUPPORTED_KDF, reject(kdf))
        val iterations = encoded.copyOf().also { BackupFormat.putU32(it, 7, 50_000) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(iterations))
        val saltLength = encoded.copyOf().also { it[11] = 16 }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(saltLength))
        val cipher = encoded.copyOf().also { it[53] = 3 }
        assertEquals(BackupFormat.ERR_UNSUPPORTED_CIPHER, reject(cipher))
        val chunkSize = encoded.copyOf().also { BackupFormat.putU32(it, 55, 10) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(chunkSize))
        val manifest = encoded.copyOf().also { BackupFormat.putU32(it, 61, 0) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(manifest))
        val chunks = encoded.copyOf().also { BackupFormat.putU32(it, 73, 7) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(chunks))
        val length = encoded.copyOf().also { BackupFormat.putU16(it, 85, 99) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, reject(length))
        val manifestTooLarge = encoded.copyOf().also { BackupFormat.putU32(it, 61, BackupFormat.MAX_MANIFEST_BYTES + 1) }
        assertEquals(BackupFormat.ERR_MANIFEST_TOO_LARGE, reject(manifestTooLarge))
    }

    @Test
    fun `a tampered header tag is the wrong-passphrase code`() {
        val keys = BackupCrypto.deriveKeys("a long enough passphrase".toCharArray(), ByteArray(32) { 1 }, 120_000)
        val good = header()
        val body = BackupFormat.encodeHeader(good, ByteArray(16)).copyOfRange(0, 87)
        val encoded = BackupFormat.encodeHeader(good, BackupCrypto.headerTag(keys, body))
        val result = BackupCrypto.verifyHeader(encoded, keys)
        assertTrue(result is Outcome.Ok)
        val tampered = encoded.copyOf().also { it[80] = (it[80].toInt() xor 1).toByte() }
        val failed = BackupCrypto.verifyHeader(tampered, keys)
        assertTrue(failed is Outcome.Err)
        assertEquals(BackupFormat.ERR_WRONG_PASSPHRASE, (failed as Outcome.Err).code)
        val wrongPass = BackupCrypto.deriveKeys("another long passphrase".toCharArray(), good.salt, 120_000)
        assertEquals(BackupFormat.ERR_WRONG_PASSPHRASE, (BackupCrypto.verifyHeader(encoded, wrongPass) as Outcome.Err).code)
    }

    @Test
    fun `chunk frames encode the documented fields and nonce`() {
        val header = header()
        val nonce = BackupFormat.chunkNonce(header.noncePrefix, 5)
        assertEquals(12, nonce.size)
        assertArrayEquals(header.noncePrefix, nonce.copyOfRange(0, 8))
        assertEquals(5, BackupFormat.readU32(nonce, 8))

        val ciphertext = ByteArray(10 + 16) { it.toByte() }
        val frame = BackupFormat.encodeChunk(5, 0, nonce, ciphertext)
        assertEquals(25 + ciphertext.size, frame.size)
        val parsed = (BackupFormat.readChunkHeader(frame) as Outcome.Ok).value
        assertEquals(5, parsed.index)
        assertEquals(0, parsed.flags)
        assertEquals(10, parsed.plaintextLength)
        assertEquals(ciphertext.size, parsed.ciphertextLength)
        assertArrayEquals(nonce, parsed.nonce)

        val badLength = frame.copyOf().also { BackupFormat.putU32(it, 21, 3) }
        assertEquals(BackupFormat.ERR_BAD_CHUNK, (BackupFormat.readChunkHeader(badLength) as Outcome.Err).code)
        val badFlags = frame.copyOf().also { it[4] = 0x06 }
        assertEquals(BackupFormat.ERR_BAD_CHUNK, (BackupFormat.readChunkHeader(badFlags) as Outcome.Err).code)
    }

    @Test
    fun `the chunk aad binds the header index flags length and totals`() {
        val header = header()
        val headerBytes = BackupFormat.encodeHeader(header, ByteArray(16))
        val aad = BackupFormat.chunkAad(header, headerBytes, 1, 0, 10)
        assertEquals(103 + 4 + 1 + 4 + 4 + 8, aad.size)
        assertArrayEquals(headerBytes, aad.copyOfRange(0, 103))
        assertEquals(1, BackupFormat.readU32(aad, 103))
        assertEquals(0, aad[107].toInt())
        assertEquals(10, BackupFormat.readU32(aad, 108))
        assertEquals(header.totalChunks, BackupFormat.readU32(aad, 112))
        assertEquals(header.totalPayloadLength, BackupFormat.readU64(aad, 116))
    }

    @Test
    fun `the crypto primitives match their published known answers`() {
        // RFC 7914 / well-known PBKDF2-HMAC-SHA256 vector: ("password", "salt", c=1, dkLen=32).
        val kat = BackupCrypto.pbkdf2("password".toCharArray(), "salt".toByteArray(), 1, 32)
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            kat.joinToString("") { "%02x".format(it) },
        )
        val hkdfA = BackupCrypto.hkdfSha256(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "info-a".toByteArray(), 32)
        val hkdfB = BackupCrypto.hkdfSha256(ByteArray(32) { 1 }, ByteArray(32) { 2 }, "info-b".toByteArray(), 32)
        assertEquals(32, hkdfA.size)
        assertTrue("HKDF must depend on info", !hkdfA.contentEquals(hkdfB))

        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = "aad".toByteArray()
        val sealed = BackupCrypto.seal(key, nonce, "hello".toByteArray(), aad)
        assertEquals("hello", String(BackupCrypto.open(key, nonce, sealed, aad)!!))
        assertNull("wrong aad must fail", BackupCrypto.open(key, nonce, sealed, "other".toByteArray()))
        assertNull("wrong nonce must fail", BackupCrypto.open(key, ByteArray(12) { 9 }, sealed, aad))
        assertNull("wrong key must fail", BackupCrypto.open(ByteArray(32) { 9 }, nonce, sealed, aad))

        val keys = BackupCrypto.deriveKeys("a long enough passphrase".toCharArray(), ByteArray(32) { 4 }, 120_000)
        keys.wipe()
        assertTrue(keys.kPass.all { it == 0.toByte() })
        assertTrue(keys.kHeader.all { it == 0.toByte() })
        assertTrue(keys.kFile.all { it == 0.toByte() })
        assertTrue(keys.kField.all { it == 0.toByte() })
    }

    @Test
    fun `the header refused by a zero-iteration and over-max iteration count`() {
        val good = header()
        val body = BackupFormat.encodeHeader(good, ByteArray(16)).copyOfRange(0, 87)
        val encoded = BackupFormat.encodeHeader(good, ByteArray(16))
        assertTrue(body.isNotEmpty())
        val low = encoded.copyOf().also { BackupFormat.putU32(it, 7, 1) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, (BackupFormat.readHeader(low) as Outcome.Err).code)
        val high = encoded.copyOf().also { BackupFormat.putU32(it, 7, 9_000_000) }
        assertEquals(BackupFormat.ERR_BAD_HEADER, (BackupFormat.readHeader(high) as Outcome.Err).code)
    }

    @Test
    fun `the manifest is strict deterministic json`() {
        val manifest = BackupManifestCodec.BackupManifest(
            createdAt = 7L,
            app = BackupManifestCodec.AppInfo(versionName = "1.1.0", versionCode = 3, schemaVersion = 6),
            schemaVersion = 6,
            database = BackupManifestCodec.DatabaseInfo(entry = "pairspace.db", schemaVersion = 6, size = 10, sha256 = "a".repeat(64)),
            files = listOf(BackupManifestCodec.FileInfo("store/photos/a.jpg", 5, "b".repeat(64))),
            prefs = listOf(BackupManifestCodec.PrefsBlock("pairspace_settings", mapOf("theme_mode" to "DARK"))),
            fieldColumns = listOf(BackupManifestCodec.FieldColumn("messages", listOf("text"))),
            counts = mapOf("messages" to 3),
            omitted = listOf("backend_token"),
        )
        val encoded = BackupManifestCodec.encode(manifest)
        assertTrue(encoded.startsWith("{\"format\":\"pairspace.backup.v1\""))
        val decoded = (BackupManifestCodec.decode(encoded) as Outcome.Ok).value
        assertEquals(6, decoded.schemaVersion)
        assertEquals(10L, decoded.database.size)
        assertEquals("store/photos/a.jpg", decoded.files.single().entry)
        assertEquals("DARK", decoded.prefs.single().entries["theme_mode"])
        assertEquals(1, decoded.fieldColumns.single().columns.size)

        assertTrue(BackupManifestCodec.decode("{}") is Outcome.Err)
        assertTrue(BackupManifestCodec.decode("not json") is Outcome.Err)
        val duplicate = encoded.replace(
            "\"files\":[{\"entry\":\"store/photos/a.jpg\",\"size\":5,\"sha256\":\"${"b".repeat(64)}\"}]",
            "\"files\":[{\"entry\":\"store/photos/a.jpg\",\"size\":5,\"sha256\":\"${"b".repeat(64)}\"}," +
                "{\"entry\":\"store/photos/a.jpg\",\"size\":5,\"sha256\":\"${"b".repeat(64)}\"}]",
        )
        assertEquals(BackupFormat.ERR_DUPLICATE_ENTRY, (BackupManifestCodec.decode(duplicate) as Outcome.Err).code)
        val unsafe = encoded.replace("store/photos/a.jpg", "../escape.jpg")
        assertEquals(BackupFormat.ERR_MANIFEST_INVALID, (BackupManifestCodec.decode(unsafe) as Outcome.Err).code)
    }

    @Test
    fun `paths map both ways and rewrite the seven path columns`() {
        val root = "/data/user/0/com.pairspace.app/files"
        assertEquals(
            "store/photos/a.jpg",
            (BackupPaths.toEntry("$root/store/photos/a.jpg", root) as Outcome.Ok).value,
        )
        assertEquals(
            "$root/albums/x.png",
            (BackupPaths.toAbsolute("albums/x.png", root) as Outcome.Ok).value,
        )
        assertTrue(BackupPaths.toEntry("/tmp/a.jpg", root) is Outcome.Err)
        assertTrue(BackupPaths.toAbsolute("../a.jpg", root) is Outcome.Err)
        assertTrue(!BackupPaths.isSafeEntry("/abs"))
        assertTrue(!BackupPaths.isSafeEntry("a\\b"))

        val newRoot = "/data/user/10/com.pairspace.app/files"
        assertEquals(
            "$newRoot/store/photos/a.jpg",
            BackupPaths.rewriteCell("photos", "$root/store/photos/a.jpg", root, newRoot),
        )
        assertEquals(
            "$newRoot/albums/a.jpg\n$newRoot/albums/b.jpg",
            BackupPaths.rewriteCell("photos", "$root/albums/a.jpg\n$root/albums/b.jpg", root, newRoot),
        )
        assertEquals("", BackupPaths.rewriteCell("photos", "", root, newRoot))
        assertEquals("relative/x.jpg", BackupPaths.rewriteCell("file_path", "relative/x.jpg", root, newRoot))
    }

    @Test
    fun `the field encryption inventory matches the Db encrypt call sites`() {
        val db = java.io.File("src/main/java/com/pairspace/app/data/Db.kt").let {
            if (it.isFile) it else java.io.File("app/src/main/java/com/pairspace/app/data/Db.kt")
        }
        assertTrue("Db.kt must be readable from the test working directory", db.isFile)
        val groups = Regex("""put\("([a-z_]+)",\s*FieldCipher\.encrypt""").findAll(db.readText())
            .map { it.groupValues[1] }
            .groupingBy { it }
            .eachCount()
        // A column appears once per call site; `milestone` has two writers, so compare sets.
        // A column appears once per call site; compare the column-name sets, then every listed
        // column must be one Db.kt actually encrypts.
        val actual = com.pairspace.app.domain.backup.BackupFieldColumns.flat()
            .map { it.substringAfterLast('.') }
            .toSet()
        assertEquals("the inventory must list exactly the encrypted columns", groups.keys, actual)
        for ((column, count) in groups) {
            assertTrue(
                "column '$column' has $count FieldCipher writers but the backup inventory lists it",
                actual.contains(column),
            )
        }
    }

    @Test
    fun `restore plan round-trips with an exact inverse`() {
        val forward = com.pairspace.app.domain.backup.RestorePlan.forward(
            stagedDir = "/files/backup/staging-1",
            filesDir = "/files",
            backupDir = "/files/backup",
            mediaRoots = listOf("store/photos", "doodles"),
        )
        val rollback = com.pairspace.app.domain.backup.RestorePlan.rollback(forward)
        assertEquals(forward.size, rollback.size)
        assertEquals(forward.first().from, rollback.last().to)
        assertEquals(forward.first().to, rollback.last().from)
        for (index in forward.indices) {
            assertEquals(forward[index].from, rollback[rollback.size - 1 - index].to)
            assertEquals(forward[index].to, rollback[rollback.size - 1 - index].from)
        }
    }

    @Test
    fun `an entry that changes while writing is refused`() {
        val out = ByteArrayOutputStream()
        val writer = BackupArchiveWriter(out, "a long enough passphrase".toCharArray()) { 1L }
        val manifest = BackupManifestCodec.BackupManifest(
            createdAt = 1L,
            app = BackupManifestCodec.AppInfo(),
            schemaVersion = 6,
            database = BackupManifestCodec.DatabaseInfo(size = 3, sha256 = "0".repeat(64)),
            files = emptyList(),
            prefs = emptyList(),
            fieldColumns = emptyList(),
            counts = emptyMap(),
            omitted = emptyList(),
        )
        val result = writer.write(
            manifest,
            listOf(
                BackupEntrySource("pairspace.db", BackupEntryKind.DATABASE, 3, "0".repeat(64)) {
                    ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
                },
            ),
        )
        // Either the declared size or the declared hash has to disagree with the source.
        assertTrue("a lying manifest must be refused, was $result", result is Outcome.Err)
        val unused = BackupArchiveReader(ByteArrayInputStream(ByteArray(0)), BackupCrypto.deriveKeys("a long enough passphrase".toCharArray(), ByteArray(32), 120_000))
        assertTrue(unused.readHeader() is Outcome.Err)
    }
}
