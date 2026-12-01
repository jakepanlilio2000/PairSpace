// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

/**
 * Length-prefixed frame codec for the pairing TCP link (v1).
 *
 * ```text
 * offset 0   u32 big-endian payload length (everything after this field)
 * offset 4   u8  protocol version (1)
 * offset 5   u8  direction (1 = a2b, 2 = b2a)
 * offset 6   u32 big-endian sequence number
 * offset 10  u8  nonce length (12)
 * offset 11  nonce bytes
 * offset ..  AES-256-GCM ciphertext (plaintext body plus the 16-byte tag)
 * ```
 *
 * The length prefix lets a reader take exactly one frame off the stream, and [decode] is
 * deliberately strict: the declared length must match the buffer byte for byte, so a truncated
 * frame, a frame with trailing bytes, an oversized frame, an unknown version or direction, a
 * bad nonce length or a missing tag are all rejected with null instead of being trimmed.
 *
 * [seal] and [open] are the only blessed way to build and read a frame's body: the AAD is
 * `"1|dir|seq"`, so the version, the direction and the sequence number are authenticated and a
 * frame cannot be moved to another position or direction without failing the tag.
 */
object FrameCodec {

    /** Protocol version carried in every frame. */
    const val VERSION: Int = 1

    /** Largest accepted frame, length prefix included. */
    const val MAX_FRAME_BYTES: Int = 64 * 1024

    /** Largest accepted payload, i.e. [MAX_FRAME_BYTES] without the four-byte prefix. */
    const val MAX_PAYLOAD_BYTES: Int = MAX_FRAME_BYTES - 4

    /** Size of the fixed header inside the payload. */
    const val HEADER_BYTES: Int = 1 + 1 + 4 + 1

    /** Size of the length prefix in front of the payload. */
    const val PREFIX_BYTES: Int = 4

    /** Smallest accepted ciphertext: a GCM ciphertext is never shorter than its 16-byte tag. */
    const val MIN_CIPHERTEXT_BYTES: Int = PairingCrypto.TAG_BITS / 8

    /** Smallest accepted encoded frame. */
    const val MIN_FRAME_BYTES: Int =
        PREFIX_BYTES + HEADER_BYTES + PairingCrypto.NONCE_BYTES + MIN_CIPHERTEXT_BYTES

    /** Highest sequence number representable in the u32 field without its sign bit. */
    const val MAX_SEQ: Int = Int.MAX_VALUE

    /** One authenticated frame on the wire. */
    data class Frame(
        val dir: Direction,
        val seq: Int,
        val nonce: ByteArray,
        val ciphertext: ByteArray,
    )

    /**
     * Serialises [frame] into its length-prefixed wire form.
     *
     * @throws IllegalArgumentException for a negative or too-large sequence number, a nonce of
     *   the wrong size, an empty/short ciphertext or a frame above [MAX_FRAME_BYTES].
     */
    fun encode(frame: Frame): ByteArray {
        require(frame.seq in 0..MAX_SEQ) { "frame sequence out of range: ${frame.seq}" }
        require(frame.nonce.size == PairingCrypto.NONCE_BYTES) {
            "frame nonce must be ${PairingCrypto.NONCE_BYTES} bytes"
        }
        require(frame.ciphertext.size >= MIN_CIPHERTEXT_BYTES) {
            "frame ciphertext must carry the GCM tag"
        }
        val payloadSize = HEADER_BYTES + frame.nonce.size + frame.ciphertext.size
        require(payloadSize <= MAX_PAYLOAD_BYTES) { "frame payload too large: $payloadSize bytes" }
        val out = ByteArray(PREFIX_BYTES + payloadSize)
        writeU32(out, 0, payloadSize.toLong())
        out[4] = VERSION.toByte()
        out[5] = frame.dir.code.toByte()
        writeU32(out, 6, frame.seq.toLong())
        out[10] = frame.nonce.size.toByte()
        frame.nonce.copyInto(out, 11)
        frame.ciphertext.copyInto(out, 11 + frame.nonce.size)
        return out
    }

    /**
     * Parses a single frame, or returns null when the buffer is not exactly one valid frame.
     *
     * Strictness matters: accepting trailing or missing bytes would let an attacker flip the
     * length field and have a reader silently mis-split the stream.
     */
    fun decode(bytes: ByteArray?): Frame? {
        if (bytes == null || bytes.size < MIN_FRAME_BYTES) return null
        if (bytes.size > MAX_FRAME_BYTES) return null
        val declared = readU32(bytes, 0)
        if (declared != (bytes.size - PREFIX_BYTES).toLong()) return null
        if (declared > MAX_PAYLOAD_BYTES) return null
        if ((bytes[4].toInt() and 0xFF) != VERSION) return null
        val dir = Direction.fromCode(bytes[5].toInt() and 0xFF) ?: return null
        val seq = readU32(bytes, 6)
        if (seq < 0L || seq > MAX_SEQ.toLong()) return null
        val nonceLength = bytes[10].toInt() and 0xFF
        if (nonceLength != PairingCrypto.NONCE_BYTES) return null
        val bodyStart = PREFIX_BYTES + HEADER_BYTES
        val nonceEnd = bodyStart + nonceLength
        if (bytes.size - nonceEnd < MIN_CIPHERTEXT_BYTES) return null
        val nonce = bytes.copyOfRange(bodyStart, nonceEnd)
        val ciphertext = bytes.copyOfRange(nonceEnd, bytes.size)
        return Frame(dir, seq.toInt(), nonce, ciphertext)
    }

    /** Authenticated data of a frame: `"1|dir|seq"` in UTF-8, e.g. `1|a2b|7`. */
    fun aad(dir: Direction, seq: Int): ByteArray =
        "$VERSION|${dir.wire}|$seq".toByteArray(Charsets.UTF_8)

    /**
     * Encrypts [plaintext] and wraps it in a frame addressed to [dir] / [seq].
     *
     * [nonce] must be unique for [key]; the default is a fresh random 12-byte nonce.
     */
    fun seal(
        dir: Direction,
        seq: Int,
        key: ByteArray,
        plaintext: ByteArray,
        nonce: ByteArray = PairingCrypto.randomNonce(),
    ): Frame {
        require(seq in 0..MAX_SEQ) { "frame sequence out of range: $seq" }
        require(nonce.size == PairingCrypto.NONCE_BYTES) {
            "frame nonce must be ${PairingCrypto.NONCE_BYTES} bytes"
        }
        return Frame(dir, seq, nonce, PairingCrypto.encrypt(key, nonce, plaintext, aad(dir, seq)))
    }

    /** Verifies and decrypts a frame body; null when the key, AAD or ciphertext does not match. */
    fun open(frame: Frame, key: ByteArray): ByteArray? {
        if (frame.seq < 0) return null
        if (frame.nonce.size != PairingCrypto.NONCE_BYTES) return null
        return PairingCrypto.decrypt(key, frame.nonce, frame.ciphertext, aad(frame.dir, frame.seq))
    }

    private fun writeU32(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun readU32(source: ByteArray, offset: Int): Long =
        ((source[offset].toLong() and 0xFF) shl 24) or
            ((source[offset + 1].toLong() and 0xFF) shl 16) or
            ((source[offset + 2].toLong() and 0xFF) shl 8) or
            (source[offset + 3].toLong() and 0xFF)
}
