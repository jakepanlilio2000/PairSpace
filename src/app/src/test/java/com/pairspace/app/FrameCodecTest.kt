// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.pairing.Direction
import com.pairspace.app.pairing.FrameCodec
import com.pairspace.app.pairing.PairingCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The length-prefixed frame codec: exact framing, strict bounds and the authenticated
 * `"1|dir|seq"` AAD.
 */
class FrameCodecTest {

    private val key: ByteArray = ByteArray(PairingCrypto.KEY_BYTES) { (it * 5 + 3).toByte() }
    private val payload: ByteArray = "sync event body".toByteArray(Charsets.UTF_8)

    private fun sealedFrame(seq: Int = 7, dir: Direction = Direction.A_TO_B): FrameCodec.Frame =
        FrameCodec.seal(dir, seq, key, payload)

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    @Test
    fun `seal encode decode open round trips`() {
        val frame = sealedFrame()
        val encoded = FrameCodec.encode(frame)
        assertEquals(
            FrameCodec.PREFIX_BYTES + FrameCodec.HEADER_BYTES +
                PairingCrypto.NONCE_BYTES + payload.size + FrameCodec.MIN_CIPHERTEXT_BYTES,
            encoded.size,
        )

        val decoded = FrameCodec.decode(encoded)!!
        assertEquals(Direction.A_TO_B, decoded.dir)
        assertEquals(7, decoded.seq)
        assertArrayEquals(frame.nonce, decoded.nonce)
        assertArrayEquals(frame.ciphertext, decoded.ciphertext)
        assertArrayEquals(payload, FrameCodec.open(decoded, key))
        assertEquals("the opposite direction has its own key material", Direction.B_TO_A, Direction.A_TO_B.peer())
    }

    @Test
    fun `the length prefix is big endian and exact`() {
        val encoded = FrameCodec.encode(sealedFrame())
        assertEquals((encoded.size - FrameCodec.PREFIX_BYTES).toLong(), readU32(encoded, 0))
        assertEquals(FrameCodec.VERSION, encoded[4].toInt() and 0xFF)
        assertEquals(Direction.A_TO_B.code, encoded[5].toInt() and 0xFF)
        assertEquals(7L, readU32(encoded, 6))
        assertEquals(PairingCrypto.NONCE_BYTES, encoded[10].toInt() and 0xFF)
    }

    @Test
    fun `an empty payload round trips as an empty body`() {
        val frame = FrameCodec.seal(Direction.B_TO_A, 0, key, ByteArray(0))
        assertEquals(FrameCodec.MIN_CIPHERTEXT_BYTES, frame.ciphertext.size)
        val encoded = FrameCodec.encode(frame)
        assertEquals(
            FrameCodec.PREFIX_BYTES + FrameCodec.HEADER_BYTES + PairingCrypto.NONCE_BYTES +
                FrameCodec.MIN_CIPHERTEXT_BYTES,
            encoded.size,
        )
        val body = FrameCodec.open(FrameCodec.decode(encoded)!!, key)!!
        assertEquals(0, body.size)
    }

    @Test
    fun `the largest frame fits and one byte more is rejected`() {
        val maxPlaintext = FrameCodec.MAX_PAYLOAD_BYTES - FrameCodec.HEADER_BYTES -
            PairingCrypto.NONCE_BYTES - FrameCodec.MIN_CIPHERTEXT_BYTES
        val frame = FrameCodec.seal(Direction.A_TO_B, 0, key, ByteArray(maxPlaintext))
        val encoded = FrameCodec.encode(frame)
        assertEquals(FrameCodec.MAX_FRAME_BYTES, encoded.size)
        assertArrayEquals(ByteArray(maxPlaintext), FrameCodec.open(FrameCodec.decode(encoded)!!, key))

        val tooBig = FrameCodec.seal(Direction.A_TO_B, 0, key, ByteArray(maxPlaintext + 1))
        assertThrows(IllegalArgumentException::class.java) { FrameCodec.encode(tooBig) }
        assertNull(FrameCodec.decode(ByteArray(FrameCodec.MAX_FRAME_BYTES + 1)))
        assertNull(FrameCodec.decode(ByteArray(FrameCodec.MAX_FRAME_BYTES)))
    }

    @Test
    fun `truncated buffers are rejected`() {
        val encoded = FrameCodec.encode(sealedFrame())
        assertNull(FrameCodec.decode(null))
        assertNull(FrameCodec.decode(ByteArray(0)))
        assertNull(FrameCodec.decode(encoded.copyOf(FrameCodec.PREFIX_BYTES)))
        assertNull(FrameCodec.decode(encoded.copyOf(10)))
        assertNull(FrameCodec.decode(encoded.copyOf(FrameCodec.MIN_FRAME_BYTES - 1)))
        assertNull(FrameCodec.decode(encoded.copyOf(encoded.size - 1)))
        assertNull(FrameCodec.decode(encoded.copyOf(encoded.size - FrameCodec.MIN_CIPHERTEXT_BYTES)))
    }

    @Test
    fun `trailing bytes are rejected instead of trimmed`() {
        val encoded = FrameCodec.encode(sealedFrame())
        assertNull(FrameCodec.decode(encoded + byteArrayOf(0)))
        assertNull(FrameCodec.decode(encoded + ByteArray(64)))
        val wrongLength = encoded.copyOf()
        wrongLength[3] = (encoded[3].toInt() + 1).toByte()
        assertNull(FrameCodec.decode(wrongLength))
    }

    @Test
    fun `unknown version direction and nonce length are rejected`() {
        val encoded = FrameCodec.encode(sealedFrame())

        val badVersion = encoded.copyOf()
        badVersion[4] = 2
        assertNull(FrameCodec.decode(badVersion))

        val badDirection = encoded.copyOf()
        badDirection[5] = 3
        assertNull(FrameCodec.decode(badDirection))

        val zeroDirection = encoded.copyOf()
        zeroDirection[5] = 0
        assertNull(FrameCodec.decode(zeroDirection))

        val badNonceLength = encoded.copyOf()
        badNonceLength[10] = (PairingCrypto.NONCE_BYTES - 1).toByte()
        assertNull(FrameCodec.decode(badNonceLength))
    }

    @Test
    fun `sequence bounds are enforced on both sides`() {
        val frame = sealedFrame()
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.encode(frame.copy(seq = -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.seal(Direction.A_TO_B, -5, key, payload)
        }

        val highest = FrameCodec.encode(FrameCodec.seal(Direction.A_TO_B, FrameCodec.MAX_SEQ, key, payload))
        assertEquals(FrameCodec.MAX_SEQ, FrameCodec.decode(highest)!!.seq)

        val signBit = FrameCodec.encode(frame).copyOf()
        for (index in 6..9) signBit[index] = 0xFF.toByte()
        assertNull("a u32 sequence above the signed range must be rejected", FrameCodec.decode(signBit))
    }

    @Test
    fun `encode rejects malformed frame fields`() {
        val frame = sealedFrame()
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.encode(frame.copy(nonce = ByteArray(PairingCrypto.NONCE_BYTES - 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.encode(frame.copy(ciphertext = ByteArray(FrameCodec.MIN_CIPHERTEXT_BYTES - 1)))
        }
    }

    @Test
    fun `open rejects a wrong key a tampered body or a moved frame`() {
        val decoded = FrameCodec.decode(FrameCodec.encode(sealedFrame()))!!
        assertArrayEquals(payload, FrameCodec.open(decoded, key))

        val wrongKey = ByteArray(PairingCrypto.KEY_BYTES) { 0x7F }
        assertNull(FrameCodec.open(decoded, wrongKey))

        val flipped = decoded.copy(
            ciphertext = decoded.ciphertext.copyOf().also {
                it[0] = (it[0].toInt() xor 0x01).toByte()
            },
        )
        assertNull(FrameCodec.open(flipped, key))

        assertNull("moving a frame to another sequence must fail", FrameCodec.open(decoded.copy(seq = decoded.seq + 1), key))
        assertNull("moving a frame to the other direction must fail", FrameCodec.open(decoded.copy(dir = Direction.B_TO_A), key))
        assertNull(
            "replacing the nonce must fail",
            FrameCodec.open(decoded.copy(nonce = ByteArray(PairingCrypto.NONCE_BYTES) { 0x5A }), key),
        )
    }

    @Test
    fun `the aad binds the version the direction and the sequence`() {
        assertEquals("1|a2b|7", String(FrameCodec.aad(Direction.A_TO_B, 7), Charsets.UTF_8))
        assertEquals("1|b2a|0", String(FrameCodec.aad(Direction.B_TO_A, 0), Charsets.UTF_8))
        assertEquals("1|a2b|2147483647", String(FrameCodec.aad(Direction.A_TO_B, FrameCodec.MAX_SEQ), Charsets.UTF_8))
        assertTrue(FrameCodec.aad(Direction.A_TO_B, 1).size < 32)
    }
}
