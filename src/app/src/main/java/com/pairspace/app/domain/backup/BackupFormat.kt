// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome

/**
 * Byte-exact `.pairspace` container format (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.1–§1.3).
 *
 * Header (103 bytes, big-endian, plaintext but authenticated by [BackupCrypto.headerTag]):
 * magic `PSBK1`, format/kdf/cipher/framing ids, iteration count, 32-byte salt, 8-byte nonce prefix,
 * chunk size, flags, manifest length, total payload length, total chunk count, creation time,
 * header length, 16-byte header tag. Chunks are
 * `u32 index | u8 flags | u32 plaintextLength | nonce(8-byte prefix ‖ u32 index) | u32 cipherLength | ciphertext+tag`,
 * and the stream always ends with the FINAL chunk (index `0xFFFF_FFFF`, empty plaintext) whose tag
 * closes the archive: truncation, reordering and splicing all fail authentication.
 */
object BackupFormat {

    const val MAGIC: String = "PSBK1"
    const val FORMAT_VERSION: Int = 1
    const val KDF_ID: Int = 1
    const val CIPHER_ID: Int = 1
    const val FRAMING_ID: Int = 1
    const val HEADER_BYTES: Int = 103
    const val CHUNK_HEADER_BYTES: Int = 25
    const val FINAL_INDEX: Int = 0xFFFF_FFFF.toInt()
    const val FINAL_FLAG: Int = 1
    const val MANIFEST_FLAG: Int = 1

    const val SALT_BYTES: Int = 32
    const val NONCE_PREFIX_BYTES: Int = 8
    const val NONCE_BYTES: Int = 12
    const val TAG_BYTES: Int = 16
    const val CHUNK_SIZE: Int = 1_048_576

    const val MIN_ITERATIONS: Int = 100_000
    const val MAX_ITERATIONS: Int = 2_000_000
    const val WRITE_ITERATIONS: Int = 600_000

    const val MAX_CHUNKS: Int = 131_072
    const val MAX_MANIFEST_BYTES: Int = 1_048_576
    const val MIN_CHUNK_SIZE: Int = 64 * 1024
    const val MAX_CHUNK_SIZE: Int = 4 * 1024 * 1024

    /** Documented whole-archive caps (§1.3 `BackupLimits`). */
    const val MAX_ARCHIVE_BYTES: Long = 4L * 1024L * 1024L * 1024L
    const val MAX_ENTRIES: Int = 1_500
    const val MAX_SINGLE_ENTRY_BYTES: Long = 256L * 1024L * 1024L
    const val MAX_DB_BYTES: Long = 512L * 1024L * 1024L

    /** Stable failure codes (§1.13). */
    const val ERR_MANIFEST_TOO_LARGE: String = "manifest_too_large"
    const val ERR_MANIFEST_INVALID: String = "manifest_invalid"
    const val ERR_WRONG_PASSPHRASE: String = "wrong_passphrase_or_damaged"
    const val ERR_UNSUPPORTED_VERSION: String = "unsupported_version"
    const val ERR_UNSUPPORTED_KDF: String = "unsupported_kdf"
    const val ERR_UNSUPPORTED_CIPHER: String = "unsupported_cipher"
    const val ERR_BAD_HEADER: String = "bad_header"
    const val ERR_TRUNCATED: String = "truncated"
    const val ERR_TRAILING_DATA: String = "trailing_data"
    const val ERR_AUTH_FAILED: String = "auth_failed"
    const val ERR_CHUNK_OUT_OF_ORDER: String = "chunk_out_of_order"
    const val ERR_BAD_CHUNK: String = "bad_chunk"
    const val ERR_UNEXPECTED_ENTRY: String = "unexpected_entry"
    const val ERR_MISSING_ENTRY: String = "missing_entry"
    const val ERR_DUPLICATE_ENTRY: String = "duplicate_entry"
    const val ERR_BAD_ENTRY: String = "bad_entry"
    const val ERR_ENTRY_HASH_MISMATCH: String = "entry_hash_mismatch"
    const val ERR_HASH_MISMATCH: String = "hash_mismatch"
    const val ERR_FIELD_KEY_LOST: String = "field_key_lost"
    const val ERR_UNSUPPORTED_ENVELOPE: String = "unsupported_envelope"
    const val ERR_BACKUP_TOO_NEW: String = "backup_too_new"
    const val ERR_IO: String = "io_error"

    /** The authenticated header fields (the tag is carried separately on the wire). */
    data class BackupHeader(
        val iterations: Int,
        val salt: ByteArray,
        val noncePrefix: ByteArray,
        val chunkSize: Int,
        val flags: Int,
        val manifestLength: Int,
        val totalPayloadLength: Long,
        val totalChunks: Int,
        val createdAtMs: Long,
    ) {
        val sha: String
            get() = "${iterations}/${salt.size}/${chunkSize}/${manifestLength}/${totalPayloadLength}/${totalChunks}"
    }

    /** A parsed header together with the exact plaintext bytes the tag covers and the tag itself. */
    data class ParsedHeader(
        val header: BackupHeader,
        val headerBytes: ByteArray,
        val bodyBytes: ByteArray,
        val tag: ByteArray,
    )

    fun totalChunks(manifestLength: Int, totalPayloadLength: Long, chunkSize: Int): Int {
        require(manifestLength > 0)
        require(totalPayloadLength >= 0)
        require(chunkSize > 0)
        val manifestChunks = (manifestLength + chunkSize - 1) / chunkSize
        val payloadChunks = ((totalPayloadLength + chunkSize - 1) / chunkSize).toInt()
        // FINAL (1) + manifest chunks + payload chunks
        return 1 + manifestChunks + payloadChunks
    }

    /** Encodes the header; [headerTag] must be 16 bytes (see [BackupCrypto.headerTag]). */
    fun encodeHeader(header: BackupHeader, headerTag: ByteArray): ByteArray {
        require(header.salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
        require(header.noncePrefix.size == NONCE_PREFIX_BYTES) { "nonce prefix must be $NONCE_PREFIX_BYTES bytes" }
        require(headerTag.size == TAG_BYTES) { "header tag must be $TAG_BYTES bytes" }
        val out = ByteArray(HEADER_BYTES)
        MAGIC.toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[5] = FORMAT_VERSION.toByte()
        out[6] = KDF_ID.toByte()
        putU32(out, 7, header.iterations)
        out[11] = SALT_BYTES.toByte()
        header.salt.copyInto(out, 12)
        out[44] = NONCE_PREFIX_BYTES.toByte()
        header.noncePrefix.copyInto(out, 45)
        out[53] = CIPHER_ID.toByte()
        out[54] = FRAMING_ID.toByte()
        putU32(out, 55, header.chunkSize)
        putU16(out, 59, header.flags)
        putU32(out, 61, header.manifestLength)
        putU64(out, 65, header.totalPayloadLength)
        putU32(out, 73, header.totalChunks)
        putU64(out, 77, header.createdAtMs)
        putU16(out, 85, HEADER_BYTES)
        headerTag.copyInto(out, 87)
        return out
    }

    /** Parses and cross-checks a header; the tag itself is verified by [BackupCrypto]. */
    fun readHeader(bytes: ByteArray): Outcome<ParsedHeader> {
        if (bytes.size < HEADER_BYTES) return Outcome.Err(ERR_TRUNCATED, "This file is too short to be a backup.")
        if (!String(bytes, 0, 5, Charsets.US_ASCII).equals(MAGIC)) {
            return Outcome.Err(ERR_BAD_HEADER, "This file is not a PairSpace backup.")
        }
        if (bytes[5].toInt() != FORMAT_VERSION) {
            return Outcome.Err(ERR_UNSUPPORTED_VERSION, "This backup was made by a newer version of the app.")
        }
        if (bytes[6].toInt() != KDF_ID) return Outcome.Err(ERR_UNSUPPORTED_KDF, "Unsupported key derivation.")
        val iterations = readU32(bytes, 7)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            return Outcome.Err(ERR_BAD_HEADER, "The key derivation strength is out of range.")
        }
        if (bytes[11].toInt() != SALT_BYTES) return Outcome.Err(ERR_BAD_HEADER, "The salt length is invalid.")
        val salt = bytes.copyOfRange(12, 12 + SALT_BYTES)
        if (bytes[44].toInt() != NONCE_PREFIX_BYTES) {
            return Outcome.Err(ERR_BAD_HEADER, "The nonce prefix length is invalid.")
        }
        val noncePrefix = bytes.copyOfRange(45, 45 + NONCE_PREFIX_BYTES)
        if (bytes[53].toInt() != CIPHER_ID) return Outcome.Err(ERR_UNSUPPORTED_CIPHER, "Unsupported cipher.")
        if (bytes[54].toInt() != FRAMING_ID) return Outcome.Err(ERR_BAD_HEADER, "Unsupported chunk framing.")
        val chunkSize = readU32(bytes, 55)
        if (chunkSize !in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) return Outcome.Err(ERR_BAD_HEADER, "The chunk size is out of range.")
        val flags = readU16(bytes, 59)
        if (flags and 0xFFFE != 0) return Outcome.Err(ERR_BAD_HEADER, "Unknown header flags.")
        if (flags and MANIFEST_FLAG == 0) return Outcome.Err(ERR_BAD_HEADER, "The manifest flag is missing.")
        val manifestLength = readU32(bytes, 61)
        if (manifestLength < 1) return Outcome.Err(ERR_BAD_HEADER, "The manifest length is invalid.")
        if (manifestLength > MAX_MANIFEST_BYTES) {
            return Outcome.Err(ERR_MANIFEST_TOO_LARGE, "The backup manifest is too large.")
        }
        val totalPayloadLength = readU64(bytes, 65)
        if (totalPayloadLength < 0 || totalPayloadLength > MAX_ARCHIVE_BYTES) {
            return Outcome.Err(ERR_BAD_HEADER, "The payload length is out of range.")
        }
        val totalChunks = readU32(bytes, 73)
        if (totalChunks < 2 || totalChunks > MAX_CHUNKS) return Outcome.Err(ERR_BAD_HEADER, "The chunk count is out of range.")
        val expected = totalChunks(manifestLength, totalPayloadLength, chunkSize)
        if (totalChunks != expected) return Outcome.Err(ERR_BAD_HEADER, "The header contradicts itself (chunk count).")
        if (totalChunks.toLong() * chunkSize < totalPayloadLength) {
            return Outcome.Err(ERR_BAD_HEADER, "The header contradicts itself (payload does not fit).")
        }
        val createdAtMs = readU64(bytes, 77)
        if (readU16(bytes, 85) != HEADER_BYTES) return Outcome.Err(ERR_BAD_HEADER, "The header length is invalid.")
        val headerBytes = bytes.copyOfRange(0, HEADER_BYTES)
        val bodyBytes = bytes.copyOfRange(0, 87)
        val tag = bytes.copyOfRange(87, HEADER_BYTES)
        return Outcome.Ok(
            ParsedHeader(
                header = BackupHeader(
                    iterations = iterations,
                    salt = salt,
                    noncePrefix = noncePrefix,
                    chunkSize = chunkSize,
                    flags = flags,
                    manifestLength = manifestLength,
                    totalPayloadLength = totalPayloadLength,
                    totalChunks = totalChunks,
                    createdAtMs = createdAtMs,
                ),
                headerBytes = headerBytes,
                bodyBytes = bodyBytes,
                tag = tag,
            ),
        )
    }

    /** Encodes one chunk frame (the caller supplies the ciphertext with its 16-byte tag). */
    fun encodeChunk(index: Int, flags: Int, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        require(nonce.size == NONCE_BYTES)
        require(flags in 0..1)
        val plaintextLength = ciphertext.size - TAG_BYTES
        require(plaintextLength >= 0)
        val out = ByteArray(CHUNK_HEADER_BYTES + ciphertext.size)
        putU32(out, 0, index)
        out[4] = flags.toByte()
        putU32(out, 5, plaintextLength)
        nonce.copyInto(out, 9)
        putU32(out, 21, ciphertext.size)
        ciphertext.copyInto(out, CHUNK_HEADER_BYTES)
        return out
    }

    /** One decoded chunk header plus the ciphertext bytes that follow it. */
    data class ChunkHeader(val index: Int, val flags: Int, val plaintextLength: Int, val nonce: ByteArray, val ciphertextLength: Int)

    fun readChunkHeader(bytes: ByteArray): Outcome<ChunkHeader> {
        if (bytes.size < CHUNK_HEADER_BYTES) return Outcome.Err(ERR_TRUNCATED, "This file ends inside a chunk header.")
        val index = readU32(bytes, 0)
        val flags = bytes[4].toInt() and 0xFF
        if (flags and 0xFE != 0) return Outcome.Err(ERR_BAD_CHUNK, "Unknown chunk flags.")
        val plaintextLength = readU32(bytes, 5)
        val nonce = bytes.copyOfRange(9, 21)
        val ciphertextLength = readU32(bytes, 21)
        if (ciphertextLength != plaintextLength + TAG_BYTES) {
            return Outcome.Err(ERR_BAD_CHUNK, "The chunk length does not match its plaintext length.")
        }
        return Outcome.Ok(ChunkHeader(index, flags, plaintextLength, nonce, ciphertextLength))
    }

    /** The uniform authenticated data for a chunk (§1.3). */
    fun chunkAad(
        header: BackupHeader,
        headerBytes: ByteArray,
        index: Int,
        flags: Int,
        plaintextLength: Int,
    ): ByteArray {
        val out = ByteArray(HEADER_BYTES + 4 + 1 + 4 + 4 + 8)
        headerBytes.copyInto(out, 0, 0, HEADER_BYTES)
        var offset = HEADER_BYTES
        putU32(out, offset, index); offset += 4
        out[offset] = flags.toByte(); offset += 1
        putU32(out, offset, plaintextLength); offset += 4
        putU32(out, offset, header.totalChunks); offset += 4
        putU64(out, offset, header.totalPayloadLength)
        return out
    }

    /** Nonce = 8-byte archive prefix ‖ u32 big-endian chunk index (structural uniqueness). */
    fun chunkNonce(noncePrefix: ByteArray, index: Int): ByteArray {
        require(noncePrefix.size == NONCE_PREFIX_BYTES)
        val nonce = ByteArray(NONCE_BYTES)
        noncePrefix.copyInto(nonce, 0)
        putU32(nonce, NONCE_PREFIX_BYTES, index)
        return nonce
    }

    // ------------------------------------------------------------------ byte helpers

    fun putU16(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }

    fun putU32(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = ((value ushr 24) and 0xFF).toByte()
        buffer[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buffer[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buffer[offset + 3] = (value and 0xFF).toByte()
    }

    fun putU64(buffer: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) buffer[offset + index] = ((value ushr (56 - index * 8)) and 0xFF).toByte()
    }

    fun readU16(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    fun readU32(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 24) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
            (buffer[offset + 3].toInt() and 0xFF)

    fun readU64(buffer: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) value = (value shl 8) or (buffer[offset + index].toLong() and 0xFF)
        return value
    }
}
