// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Streaming archive writer and reader for the `.pairspace` format
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.1–§1.6, §1.10).
 *
 * The writer builds the header only after pass 1 has hashed every entry, seals the manifest chunks,
 * streams the entry bytes and closes the stream with the FINAL chunk. The reader validates the
 * header tag before allocating anything, then verifies every chunk tag, the chunk order, the
 * per-entry SHA-256 and the FINAL chunk before it reports success. Constant memory: one chunk
 * buffer plus one small manifest buffer.
 */
object BackupEntryKind {
    const val DATABASE: Int = 1
    const val FILE: Int = 2
}

/** A re-openable entry source: [size]/[sha256] are computed by the caller in pass 1. */
class BackupEntrySource(
    val entry: String,
    val kind: Int,
    val size: Long,
    val sha256: String,
    val open: () -> InputStream,
)

data class BackupWriteReport(
    val manifestLength: Int,
    val totalPayloadLength: Long,
    val totalChunks: Int,
    val entryCount: Int,
)

/** One entry as it appears in the payload stream. */
data class BackupEntryHeader(val entry: String, val kind: Int, val size: Long)

class BackupArchiveWriter(
    private val out: OutputStream,
    private val passphrase: CharArray,
    private val salt: ByteArray? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private lateinit var keys: BackupCrypto.ArchiveKeys

    private var header = BackupFormat.BackupHeader(
        iterations = BackupFormat.WRITE_ITERATIONS,
        salt = ByteArray(0),
        noncePrefix = ByteArray(0),
        chunkSize = BackupFormat.CHUNK_SIZE,
        flags = BackupFormat.MANIFEST_FLAG,
        manifestLength = 0,
        totalPayloadLength = 0,
        totalChunks = 0,
        createdAtMs = 0,
    )
    private lateinit var headerBytes: ByteArray
    private var nextIndex = 0

    private val random = SecureRandom()

    fun write(manifest: BackupManifestCodec.BackupManifest, entries: List<BackupEntrySource>): Outcome<BackupWriteReport> {
        if (entries.isEmpty()) return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The backup has no entries.")
        if (entries.size > BackupFormat.MAX_ENTRIES) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "Too many backup entries.")
        }
        val db = entries.firstOrNull()
            ?: return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The backup has no database entry.")
        if (db.kind != BackupEntryKind.DATABASE || db.entry != BackupPaths.DB_ENTRY) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The database entry must be first.")
        }
        if (db.size > BackupFormat.MAX_DB_BYTES) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The database snapshot is too large.")
        }
        val files = entries.drop(1)
        val fileEntries = files.map { it.entry }
        if (fileEntries != fileEntries.sorted() || fileEntries.toSet().size != fileEntries.size) {
            return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "Backup entries must be sorted and unique.")
        }
        for (source in files) {
            if (source.kind != BackupEntryKind.FILE || !BackupPaths.isSafeEntry(source.entry)) {
                return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A backup entry path is not usable.")
            }
            if (source.size < 0 || source.size > BackupFormat.MAX_SINGLE_ENTRY_BYTES) {
                return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A backup entry is too large.")
            }
        }
        val manifestJson = BackupManifestCodec.encode(manifest)
        val manifestBytes = manifestJson.toByteArray(Charsets.UTF_8)
        if (manifestBytes.size > BackupFormat.MAX_MANIFEST_BYTES) {
            return Outcome.Err(BackupFormat.ERR_MANIFEST_TOO_LARGE, "The backup manifest is too large.")
        }
        var payloadLength = 0L
        for (source in entries) {
            val pathBytes = source.entry.toByteArray(Charsets.UTF_8)
            if (pathBytes.size !in 1..1_024) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A backup entry path is too long.")
            payloadLength += 1 + 2 + pathBytes.size + 8 + source.size
        }
        if (payloadLength > BackupFormat.MAX_ARCHIVE_BYTES) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The backup payload is too large.")
        }
        val chunkSize = BackupFormat.CHUNK_SIZE
        val totalChunks = BackupFormat.totalChunks(manifestBytes.size, payloadLength, chunkSize)
        if (totalChunks > BackupFormat.MAX_CHUNKS) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The backup has too many chunks.")
        }
        val effectiveSalt = salt ?: ByteArray(BackupFormat.SALT_BYTES).also { random.nextBytes(it) }
        if (effectiveSalt.size != BackupFormat.SALT_BYTES) {
            return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "The archive salt must be 32 bytes.")
        }
        val noncePrefix = ByteArray(BackupFormat.NONCE_PREFIX_BYTES).also { random.nextBytes(it) }
        // The key schedule is derived from the salt that goes into the header, so the reader can
        // reproduce it from the file alone; the caller cannot pass a mismatched key.
        keys = BackupCrypto.deriveKeys(passphrase, effectiveSalt, BackupFormat.WRITE_ITERATIONS)
        header = BackupFormat.BackupHeader(
            iterations = BackupFormat.WRITE_ITERATIONS,
            salt = effectiveSalt,
            noncePrefix = noncePrefix,
            chunkSize = chunkSize,
            flags = BackupFormat.MANIFEST_FLAG,
            manifestLength = manifestBytes.size,
            totalPayloadLength = payloadLength,
            totalChunks = totalChunks,
            createdAtMs = clock(),
        )
        val tag = BackupCrypto.headerTag(keys, headerBody(header))
        headerBytes = BackupFormat.encodeHeader(header, tag)

        return try {
            out.write(headerBytes)
            nextIndex = 0
            val emitter = ChunkEmitter()
            var offset = 0
            while (offset < manifestBytes.size) {
                val take = minOf(chunkSize, manifestBytes.size - offset)
                emitter.write(manifestBytes, offset, take)
                offset += take
                emitter.flushIfFull()
            }
            // The manifest occupies exactly ceil(manifestLength/chunkSize) chunks; flushing the
            // last partial chunk here is what makes the payload start at the next chunk index.
            emitter.flush()
            for (source in entries) {
                val pathBytes = source.entry.toByteArray(Charsets.UTF_8)
                emitter.write(byteArrayOf(source.kind.toByte()), 0, 1)
                emitter.write(byteArrayOf(((pathBytes.size ushr 8) and 0xFF).toByte(), (pathBytes.size and 0xFF).toByte()), 0, 2)
                emitter.write(pathBytes, 0, pathBytes.size)
                val sizeBytes = ByteArray(8)
                BackupFormat.putU64(sizeBytes, 0, source.size)
                emitter.write(sizeBytes, 0, 8)
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                source.open().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        var filled = 0
                        while (filled < buffer.size) {
                            val read = input.read(buffer, filled, buffer.size - filled)
                            if (read < 0) break
                            filled += read
                        }
                        if (filled <= 0) break
                        digest.update(buffer, 0, filled)
                        emitter.write(buffer, 0, filled)
                        written += filled
                        if (written > source.size) {
                            return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry changed size while writing.")
                        }
                        emitter.flushIfFull()
                    }
                }
                if (written != source.size) {
                    return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry changed size while writing.")
                }
                if (hex(digest.digest()) != source.sha256) {
                    return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry changed while writing.")
                }
            }
            emitter.flush()
            writeFinalChunk()
            out.flush()
            Outcome.Ok(BackupWriteReport(manifestBytes.size, payloadLength, totalChunks, entries.size))
        } catch (t: Throwable) {
            Outcome.Err(BackupFormat.ERR_IO, "Could not write the backup (${t.javaClass.simpleName}).")
        } finally {
            runCatching { keys.wipe() }
        }
    }

    private fun headerBody(header: BackupFormat.BackupHeader): ByteArray =
        BackupFormat.encodeHeader(header, ByteArray(16)).copyOfRange(0, 87)

    private inner class ChunkEmitter {
        private val buffer = ByteArray(BackupFormat.CHUNK_SIZE)
        private var length = 0

        fun write(bytes: ByteArray, offset: Int, count: Int) {
            var position = offset
            var remaining = count
            while (remaining > 0) {
                val take = minOf(remaining, buffer.size - length)
                System.arraycopy(bytes, position, buffer, length, take)
                length += take
                position += take
                remaining -= take
                if (length == buffer.size) flush()
            }
        }

        fun flushIfFull() {
            if (length == buffer.size) flush()
        }

        fun flush() {
            if (length == 0) return
            val plain = buffer.copyOf(length)
            val index = nextIndex
            val nonce = BackupFormat.chunkNonce(header.noncePrefix, index)
            val aad = BackupFormat.chunkAad(header, headerBytes, index, 0, plain.size)
            val sealed = BackupCrypto.seal(keys.kFile, nonce, plain, aad)
            out.write(BackupFormat.encodeChunk(index, 0, nonce, sealed))
            nextIndex++
            length = 0
        }
    }

    private fun writeFinalChunk() {
        val index = BackupFormat.FINAL_INDEX
        val nonce = BackupFormat.chunkNonce(header.noncePrefix, index)
        val aad = BackupFormat.chunkAad(header, headerBytes, index, BackupFormat.FINAL_FLAG, 0)
        val sealed = BackupCrypto.seal(keys.kFile, nonce, ByteArray(0), aad)
        out.write(BackupFormat.encodeChunk(index, BackupFormat.FINAL_FLAG, nonce, sealed))
    }

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
    }
}

/**
 * Single-pass archive reader. Call [readHeader], then [readManifest], then [forEachEntry]; the
 * FINAL chunk is verified at the end of [forEachEntry].
 */
class BackupArchiveReader(
    private val input: InputStream,
    private val keys: BackupCrypto.ArchiveKeys,
) {

    private var parsed: BackupFormat.ParsedHeader? = null
    private var manifest: BackupManifestCodec.BackupManifest? = null
    private var expectedIndex = 0
    private var payloadDelivered = 0L

    fun readHeader(): Outcome<BackupFormat.BackupHeader> {
        val bytes = readFully(BackupFormat.HEADER_BYTES) ?: return truncation()
        val result = BackupCrypto.verifyHeader(bytes, keys)
        if (result is Outcome.Err) return result
        parsed = (result as Outcome.Ok).value
        expectedIndex = 0
        return Outcome.Ok(parsed!!.header)
    }

    fun readManifest(): Outcome<BackupManifestCodec.BackupManifest> {
        val header = parsed?.header ?: return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "Read the header first.")
        val manifestChunks = (header.manifestLength + header.chunkSize - 1) / header.chunkSize
        val buffer = java.io.ByteArrayOutputStream(header.manifestLength)
        for (offset in 0 until manifestChunks) {
            val plain = when (val chunk = readDataChunk(expectedIndex, header)) {
                is Outcome.Err -> return chunk
                is Outcome.Ok -> chunk.value
            }
            expectedIndex++
            buffer.write(plain, 0, plain.size)
        }
        val bytes = buffer.toByteArray()
        if (bytes.size != header.manifestLength) {
            return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "The manifest length does not match the header.")
        }
        return when (val decoded = BackupManifestCodec.decode(String(bytes, Charsets.UTF_8))) {
            is Outcome.Err -> decoded
            is Outcome.Ok -> {
                manifest = decoded.value
                Outcome.Ok(decoded.value)
            }
        }
    }

    /**
     * Parses the payload stream and hands each entry to [sink] as a bounded stream. The entry's
     * size and SHA-256 are verified against the manifest; the FINAL chunk is verified afterwards.
     */
    fun forEachEntry(sink: (BackupEntryHeader, InputStream) -> Outcome<Unit>): Outcome<Unit> = try {
        readEntries(sink)
    } catch (e: ArchiveException) {
        e.error
    } catch (t: Throwable) {
        Outcome.Err(BackupFormat.ERR_IO, "Could not read the backup (${t.javaClass.simpleName}).")
    }

    private fun readEntries(sink: (BackupEntryHeader, InputStream) -> Outcome<Unit>): Outcome<Unit> {
        val manifest = manifest ?: return Outcome.Err(BackupFormat.ERR_MANIFEST_INVALID, "Read the manifest first.")
        val header = parsed?.header ?: return Outcome.Err(BackupFormat.ERR_BAD_HEADER, "Read the header first.")
        val rows = LinkedHashMap<String, Pair<Long, String>>()
        rows[manifest.database.entry] = manifest.database.size to manifest.database.sha256
        for (file in manifest.files) rows[file.entry] = file.size to file.sha256
        val payload = PayloadReader(header)
        val seen = mutableSetOf<String>()
        while (seen.size < rows.size) {
            val kind = payload.readByte()?.toInt() ?: return Outcome.Err(BackupFormat.ERR_MISSING_ENTRY, "The backup ends before its entries do.")
            val high = payload.readByte()?.toInt() ?: return truncation()
            val low = payload.readByte()?.toInt() ?: return truncation()
            val pathLength = (high shl 8) or low
            if (pathLength !in 1..1_024) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "An entry path length is invalid.")
            val pathBytes = payload.readFully(pathLength) ?: return truncation()
            val entry = String(pathBytes, Charsets.UTF_8)
            if (!BackupPaths.isSafeEntry(entry)) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "An entry path is not usable.")
            val row = rows[entry] ?: return Outcome.Err(BackupFormat.ERR_UNEXPECTED_ENTRY, "The backup holds an unlisted entry.")
            if (!seen.add(entry)) return Outcome.Err(BackupFormat.ERR_DUPLICATE_ENTRY, "The backup lists an entry twice.")
            if (kind != BackupEntryKind.DATABASE && kind != BackupEntryKind.FILE) {
                return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "An entry kind is unknown.")
            }
            val sizeBytes = payload.readFully(8) ?: return truncation()
            val size = BackupFormat.readU64(sizeBytes, 0)
            if (size != row.first) return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry size does not match the manifest.")
            val bounded = BoundedEntryStream(payload, size)
            val digest = MessageDigest.getInstance("SHA-256")
            val digesting = java.security.DigestInputStream(bounded, digest)
            val result = sink(BackupEntryHeader(entry, kind, size), digesting)
            if (result is Outcome.Err) return result
            while (digesting.read() >= 0) { /* drain so the framing stays aligned */ }
            if (bounded.remaining != 0L) return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry is shorter than the manifest.")
            if (hex(digest.digest()) != row.second) {
                return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "An entry does not match the manifest hash.")
            }
        }
        if (seen.size != rows.size) return Outcome.Err(BackupFormat.ERR_MISSING_ENTRY, "The backup is missing entries.")
        // Every payload byte must have been consumed: a leftover byte is an unlisted entry.
        if (payload.readByte() != -1) {
            return Outcome.Err(BackupFormat.ERR_UNEXPECTED_ENTRY, "The backup holds data that is not in its manifest.")
        }
        if (payloadDelivered != header.totalPayloadLength) {
            return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "The payload length does not match the header.")
        }
        return readFinal(header)
    }

    private fun readFinal(header: BackupFormat.BackupHeader): Outcome<Unit> {
        val raw = readFully(BackupFormat.CHUNK_HEADER_BYTES) ?: return truncation()
        val chunk = when (val result = BackupFormat.readChunkHeader(raw)) {
            is Outcome.Err -> return result
            is Outcome.Ok -> result.value
        }
        if (chunk.index != BackupFormat.FINAL_INDEX || chunk.flags and BackupFormat.FINAL_FLAG == 0 || chunk.plaintextLength != 0) {
            return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "The backup does not end with a FINAL chunk.")
        }
        val ciphertext = readFully(chunk.ciphertextLength) ?: return truncation()
        val expectedNonce = BackupFormat.chunkNonce(header.noncePrefix, BackupFormat.FINAL_INDEX)
        if (!expectedNonce.contentEquals(chunk.nonce)) return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "The FINAL chunk nonce is invalid.")
        val aad = BackupFormat.chunkAad(header, parsed!!.headerBytes, BackupFormat.FINAL_INDEX, BackupFormat.FINAL_FLAG, 0)
        val plain = BackupCrypto.open(keys.kFile, chunk.nonce, ciphertext, aad)
            ?: return Outcome.Err(BackupFormat.ERR_AUTH_FAILED, "The backup's final tag did not verify.")
        if (plain.isNotEmpty()) return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "The FINAL chunk must be empty.")
        if (input.read() != -1) return Outcome.Err(BackupFormat.ERR_TRAILING_DATA, "Unexpected data after the backup end.")
        return Outcome.Ok(Unit)
    }

    private fun readDataChunk(index: Int, header: BackupFormat.BackupHeader): Outcome<ByteArray> {
        val raw = readFully(BackupFormat.CHUNK_HEADER_BYTES) ?: return truncation()
        val chunk = when (val result = BackupFormat.readChunkHeader(raw)) {
            is Outcome.Err -> return result
            is Outcome.Ok -> result.value
        }
        if (chunk.index != index) return Outcome.Err(BackupFormat.ERR_CHUNK_OUT_OF_ORDER, "The backup chunks are out of order.")
        if (chunk.flags != 0) return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "An unexpected FINAL chunk appeared.")
        if (chunk.plaintextLength > header.chunkSize) return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "A chunk is too large.")
        val expectedNonce = BackupFormat.chunkNonce(header.noncePrefix, index)
        if (!expectedNonce.contentEquals(chunk.nonce)) return Outcome.Err(BackupFormat.ERR_BAD_CHUNK, "A chunk nonce is invalid.")
        val ciphertext = readFully(chunk.ciphertextLength) ?: return truncation()
        val aad = BackupFormat.chunkAad(header, parsed!!.headerBytes, index, 0, chunk.plaintextLength)
        return BackupCrypto.open(keys.kFile, chunk.nonce, ciphertext, aad)
            ?.let { Outcome.Ok(it) }
            ?: Outcome.Err(BackupFormat.ERR_AUTH_FAILED, "A backup chunk failed its integrity check.")
    }

    private inner class PayloadReader(private val header: BackupFormat.BackupHeader) {
        private var buffer: ByteArray = ByteArray(0)
        private var position = 0

        fun readByte(): Int {
            if (position >= buffer.size && !loadNext()) return -1
            return buffer[position++].toInt() and 0xFF
        }

        fun readFully(count: Int): ByteArray? {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                if (position >= buffer.size && !loadNext()) return null
                val take = minOf(count - offset, buffer.size - position)
                System.arraycopy(buffer, position, out, offset, take)
                position += take
                offset += take
            }
            return out
        }

        private fun loadNext(): Boolean {
            if (expectedIndex >= header.totalChunks - 1) return false
            val plain = when (val chunk = readDataChunk(expectedIndex, header)) {
                is Outcome.Err -> throw ArchiveException(chunk)
                is Outcome.Ok -> chunk.value
            }
            expectedIndex++
            payloadDelivered += plain.size
            buffer = plain
            position = 0
            return true
        }
    }

    private class ArchiveException(val error: Outcome.Err) : RuntimeException(error.code)

    private inner class BoundedEntryStream(private val payload: PayloadReader, total: Long) : InputStream() {
        var remaining: Long = total
            private set

        override fun read(): Int {
            if (remaining <= 0) return -1
            val byte = payload.readByte()
            if (byte < 0) return -1
            remaining--
            return byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            if (len == 0) return 0
            val want = minOf(len.toLong(), remaining).toInt()
            var produced = 0
            while (produced < want) {
                val byte = payload.readByte()
                if (byte < 0) break
                b[off + produced] = byte.toByte()
                produced++
            }
            remaining -= produced
            return if (produced == 0) -1 else produced
        }
    }

    private fun readFully(count: Int): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = try {
                input.read(buffer, offset, count - offset)
            } catch (e: EOFException) {
                -1
            }
            if (read < 0) return null
            offset += read
        }
        return buffer
    }

    private fun truncation(): Outcome.Err =
        Outcome.Err(BackupFormat.ERR_TRUNCATED, "This file ends before the backup does.")

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
    }
}

/** Convenience: encodes bytes as unpadded base64url (relay/box helpers share this shape). */
internal fun base64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
