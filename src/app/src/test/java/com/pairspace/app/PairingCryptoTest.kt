// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.pairing.Direction
import com.pairspace.app.pairing.PairingCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * Primitives of the LAN pairing link: ECDH P-256, HKDF-SHA256, AES-256-GCM and public-key
 * encoding. Every test is pure JVM so the protocol can be rehearsed without two devices.
 */
class PairingCryptoTest {

    private val salt: ByteArray = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
    private val info: ByteArray = PairingCrypto.DEFAULT_INFO.toByteArray(Charsets.UTF_8)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ ECDH + key derivation

    @Test
    fun `both devices derive the same keys with opposite directions`() {
        val deviceA = PairingCrypto.generateEphemeralKeyPair()
        val deviceB = PairingCrypto.generateEphemeralKeyPair()

        val secretA = PairingCrypto.sharedSecret(deviceA.private, deviceB.public)!!
        val secretB = PairingCrypto.sharedSecret(deviceB.private, deviceA.public)!!
        assertArrayEquals(secretA, secretB)
        assertEquals(PairingCrypto.SHARED_SECRET_BYTES, secretA.size)
        assertFalse("an ECDH secret must never be all zero", PairingCrypto.isAllZero(secretA))

        val keysA = PairingCrypto.deriveKeys(secretA, salt, info, Direction.A_TO_B)
        val keysB = PairingCrypto.deriveKeys(secretB, salt, info, Direction.B_TO_A)
        assertArrayEquals(keysA.sendKey, keysB.recvKey)
        assertArrayEquals(keysA.recvKey, keysB.sendKey)
        assertEquals(PairingCrypto.KEY_BYTES, keysA.sendKey.size)
        assertEquals(PairingCrypto.KEY_BYTES, keysA.recvKey.size)
        assertFalse("the two directions must not share a key", keysA.sendKey.contentEquals(keysA.recvKey))
    }

    @Test
    fun `a different key pair yields a different secret and different keys`() {
        val deviceA = PairingCrypto.generateEphemeralKeyPair()
        val deviceB = PairingCrypto.generateEphemeralKeyPair()
        val deviceC = PairingCrypto.generateEphemeralKeyPair()

        val secretAB = PairingCrypto.sharedSecret(deviceA.private, deviceB.public)!!
        val secretAC = PairingCrypto.sharedSecret(deviceA.private, deviceC.public)!!
        assertFalse("two peers must not agree on the same secret", secretAB.contentEquals(secretAC))

        val keysAB = PairingCrypto.deriveKeys(secretAB, salt, info, Direction.A_TO_B)
        val keysAC = PairingCrypto.deriveKeys(secretAC, salt, info, Direction.A_TO_B)
        assertFalse(keysAB.sendKey.contentEquals(keysAC.sendKey))
        assertFalse(keysAB.recvKey.contentEquals(keysAC.recvKey))
    }

    @Test
    fun `salt and info are bound into the derived keys`() {
        val secret = ByteArray(32) { (it + 3).toByte() }
        val base = PairingCrypto.deriveKeys(secret, salt, info, Direction.A_TO_B)
        val otherSalt = PairingCrypto.deriveKeys(secret, ByteArray(12) { 9 }, info, Direction.A_TO_B)
        val otherInfo = PairingCrypto.deriveKeys(
            secret,
            salt,
            "pairspace/other/v1".toByteArray(Charsets.UTF_8),
            Direction.A_TO_B,
        )
        assertFalse(base.sendKey.contentEquals(otherSalt.sendKey))
        assertFalse(base.sendKey.contentEquals(otherInfo.sendKey))
    }

    @Test
    fun `deriveKeys refuses an all-zero shared secret`() {
        assertThrows(IllegalArgumentException::class.java) {
            PairingCrypto.deriveKeys(ByteArray(PairingCrypto.SHARED_SECRET_BYTES), salt, info, Direction.A_TO_B)
        }
    }

    // ------------------------------------------------------------------------------------ HKDF

    @Test
    fun `hkdf matches the rfc 5869 sha256 test vector`() {
        // RFC 5869, appendix A.1 (HKDF-SHA-256, basic test case):
        //   IKM  = 0x0b * 22
        //   salt = 0x00 0x01 ... 0x0c (13 bytes)
        //   info = 0xf0 0xf1 ... 0xf9 (10 bytes)
        //   L    = 42
        //   PRK  = 077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5
        //   OKM  = 3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf
        //          34007208d5b887185865
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = PairingCrypto.hkdfSha256(ikm, salt, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(okm),
        )
    }

    @Test
    fun `hkdf pins the 64-byte output used for the two direction keys`() {
        // Same IKM/salt/info shape the pair key derivation uses; the expected bytes were produced
        // by an independent SHA-256 HMAC implementation so a refactor cannot drift silently.
        val secret = ByteArray(32) { 0x07 }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        assertEquals(
            "2dc3f6f7e65e978e4baf5d890b965bd5bfa7fa18abb0d7f425e51d749ed874cd" +
                "9027bb512f4b374b74554ef6dc811e36252fd7359b32a858bbd576e2c030534d",
            hex(PairingCrypto.hkdfSha256(secret, salt, info, 64)),
        )
    }

    @Test
    fun `hkdf treats an empty salt as a zero salt and keeps the output prefix-stable`() {
        val ikm = ByteArray(22) { 0x0b }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        assertEquals(
            "abbafb13f5c1bc489d4203135817956d",
            hex(PairingCrypto.hkdfSha256(ikm, ByteArray(0), info, 16)),
        )
        val long = PairingCrypto.hkdfSha256(ikm, ByteArray(13) { it.toByte() }, info, 96)
        val short = PairingCrypto.hkdfSha256(ikm, ByteArray(13) { it.toByte() }, info, 32)
        assertArrayEquals(short, long.copyOfRange(0, 32))
        assertEquals(96, long.size)
    }

    @Test
    fun `hkdf rejects lengths outside the hmac block limit`() {
        val ikm = ByteArray(8) { 1 }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCrypto.hkdfSha256(ikm, ByteArray(0), ByteArray(0), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCrypto.hkdfSha256(ikm, ByteArray(0), ByteArray(0), 255 * PairingCrypto.HASH_BYTES + 1)
        }
        assertEquals(255 * PairingCrypto.HASH_BYTES, PairingCrypto.hkdfSha256(ikm, ByteArray(0), ByteArray(0), 255 * 32).size)
    }

    // --------------------------------------------------------------------------------- AES-GCM

    @Test
    fun `gcm round trips plaintext with and without aad`() {
        val key = ByteArray(PairingCrypto.KEY_BYTES) { (it * 3).toByte() }
        val nonce = ByteArray(PairingCrypto.NONCE_BYTES) { (it + 1).toByte() }
        val plaintext = "hello partner".toByteArray(Charsets.UTF_8)
        val aad = "1|a2b|7".toByteArray(Charsets.UTF_8)

        val sealedWithAad = PairingCrypto.encrypt(key, nonce, plaintext, aad)
        assertEquals(plaintext.size + PairingCrypto.TAG_BITS / 8, sealedWithAad.size)
        assertArrayEquals(plaintext, PairingCrypto.decrypt(key, nonce, sealedWithAad, aad))

        val sealedPlain = PairingCrypto.encrypt(key, nonce, plaintext)
        assertArrayEquals(plaintext, PairingCrypto.decrypt(key, nonce, sealedPlain))
    }

    @Test
    fun `gcm round trips empty and large plaintexts`() {
        val key = ByteArray(PairingCrypto.KEY_BYTES) { 0x42 }
        val nonce = ByteArray(PairingCrypto.NONCE_BYTES) { 0x24 }
        val empty = PairingCrypto.encrypt(key, nonce, ByteArray(0))
        assertEquals(PairingCrypto.TAG_BITS / 8, empty.size)
        assertEquals(0, PairingCrypto.decrypt(key, nonce, empty)!!.size)

        val large = ByteArray(200_000) { (it and 0xFF).toByte() }
        assertArrayEquals(large, PairingCrypto.decrypt(key, nonce, PairingCrypto.encrypt(key, nonce, large)))
    }

    @Test
    fun `gcm rejects a tampered ciphertext`() {
        val key = ByteArray(PairingCrypto.KEY_BYTES) { 7 }
        val nonce = ByteArray(PairingCrypto.NONCE_BYTES) { 8 }
        val sealed = PairingCrypto.encrypt(key, nonce, "body".toByteArray(), "aad".toByteArray())

        val flippedBody = sealed.copyOf()
        flippedBody[0] = (flippedBody[0].toInt() xor 1).toByte()
        assertNull(PairingCrypto.decrypt(key, nonce, flippedBody, "aad".toByteArray()))

        val flippedTag = sealed.copyOf()
        flippedTag[flippedTag.size - 1] = (flippedTag[flippedTag.size - 1].toInt() xor 1).toByte()
        assertNull(PairingCrypto.decrypt(key, nonce, flippedTag, "aad".toByteArray()))

        val truncated = sealed.copyOfRange(0, sealed.size - 1)
        assertNull(PairingCrypto.decrypt(key, nonce, truncated, "aad".toByteArray()))
    }

    @Test
    fun `gcm rejects a wrong aad nonce or key`() {
        val key = ByteArray(PairingCrypto.KEY_BYTES) { 1 }
        val nonce = ByteArray(PairingCrypto.NONCE_BYTES) { 2 }
        val sealed = PairingCrypto.encrypt(key, nonce, "secret".toByteArray(), "1|a2b|1".toByteArray())

        assertNull(PairingCrypto.decrypt(key, nonce, sealed, "1|a2b|2".toByteArray()))
        assertNull(PairingCrypto.decrypt(key, nonce, sealed))

        val otherNonce = ByteArray(PairingCrypto.NONCE_BYTES) { 3 }
        assertNull(PairingCrypto.decrypt(key, otherNonce, sealed, "1|a2b|1".toByteArray()))

        val otherKey = ByteArray(PairingCrypto.KEY_BYTES) { 4 }
        assertNull(PairingCrypto.decrypt(otherKey, nonce, sealed, "1|a2b|1".toByteArray()))
    }

    @Test
    fun `gcm rejects malformed key and nonce sizes`() {
        assertThrows(IllegalArgumentException::class.java) {
            PairingCrypto.encrypt(ByteArray(16), ByteArray(PairingCrypto.NONCE_BYTES), "x".toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingCrypto.encrypt(ByteArray(PairingCrypto.KEY_BYTES), ByteArray(8), "x".toByteArray())
        }
        assertNull(PairingCrypto.decrypt(ByteArray(16), ByteArray(PairingCrypto.NONCE_BYTES), ByteArray(32)))
        assertNull(PairingCrypto.decrypt(ByteArray(PairingCrypto.KEY_BYTES), ByteArray(8), ByteArray(32)))
    }

    @Test
    fun `nonces are twelve fresh bytes every time`() {
        val seen = HashSet<String>()
        repeat(500) {
            val nonce = PairingCrypto.randomNonce()
            assertEquals(PairingCrypto.NONCE_BYTES, nonce.size)
            assertTrue("a nonce repeated within 500 draws", seen.add(hex(nonce)))
        }
        assertFalse("randomBytes(0) must be empty", PairingCrypto.randomBytes(0).isNotEmpty())
    }

    // ----------------------------------------------------------------------------- public keys

    @Test
    fun `public keys round trip through x509 and raw encodings`() {
        val keyPair = PairingCrypto.generateEphemeralKeyPair()

        val x509 = PairingCrypto.encodePublicKey(keyPair.public)!!
        assertEquals(PairingCrypto.PUBLIC_KEY_X509_BYTES, x509.size)
        assertArrayEquals(x509, PairingCrypto.decodePublicKey(x509)!!.encoded)

        val raw = PairingCrypto.encodeRawPublicKey(keyPair.public)!!
        assertEquals(PairingCrypto.PUBLIC_KEY_RAW_BYTES, raw.size)
        assertEquals(0x04.toByte(), raw[0])
        assertArrayEquals(x509, PairingCrypto.decodeRawPublicKey(raw)!!.encoded)
    }

    @Test
    fun `invalid peer public keys are rejected`() {
        val device = PairingCrypto.generateEphemeralKeyPair()

        assertNull(PairingCrypto.encodePublicKey(null))
        assertNull(PairingCrypto.decodePublicKey(null))
        assertNull(PairingCrypto.decodePublicKey(ByteArray(0)))
        assertNull(PairingCrypto.decodePublicKey(ByteArray(PairingCrypto.PUBLIC_KEY_X509_BYTES)))
        assertNull(PairingCrypto.decodeRawPublicKey(null))
        assertNull(PairingCrypto.decodeRawPublicKey(ByteArray(64)))
        assertNull(PairingCrypto.decodeRawPublicKey(ByteArray(PairingCrypto.PUBLIC_KEY_RAW_BYTES)))
        assertNull("all-zero point", PairingCrypto.decodeRawPublicKey(ByteArray(65)))

        val offCurve = ByteArray(PairingCrypto.PUBLIC_KEY_RAW_BYTES) { 0x01 }
        offCurve[0] = 0x04
        assertNull("a point that is not on P-256", PairingCrypto.decodeRawPublicKey(offCurve))

        assertNull(PairingCrypto.sharedSecret(null, device.public))
        assertNull(PairingCrypto.sharedSecret(device.private, null))

        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertFalse(PairingCrypto.validatePeerPublicKey(rsa.public))
        assertNull(PairingCrypto.sharedSecret(device.private, rsa.public))
    }

    @Test
    fun `a peer key from another curve is rejected`() {
        val device = PairingCrypto.generateEphemeralKeyPair()
        val other = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()

        assertFalse(PairingCrypto.validatePeerPublicKey(other.public))
        assertNull(PairingCrypto.sharedSecret(device.private, other.public))
        assertNull(PairingCrypto.sharedSecret(other.private, device.public))
    }

    @Test
    fun `the p256 curve guard accepts the standard base point and rejects nearby points`() {
        // NIST P-256 base point, a public known-answer vector for the curve equation.
        val gx = BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16)
        val gy = BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16)
        assertTrue(PairingCrypto.isOnP256Curve(gx, gy))
        assertFalse(PairingCrypto.isOnP256Curve(gx, gy.add(BigInteger.ONE)))
        assertFalse(PairingCrypto.isOnP256Curve(BigInteger.ZERO, BigInteger.ZERO))
        assertFalse(PairingCrypto.isOnP256Curve(gx.negate(), gy))
        assertFalse(PairingCrypto.isOnP256Curve(null, gy))
        assertFalse(
            "coordinates at or above the field prime must be rejected",
            PairingCrypto.isOnP256Curve(
                BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16),
                gy,
            ),
        )
    }

    @Test
    fun `fingerprints are four bytes and depend on the key`() {
        val first = PairingCrypto.generateEphemeralKeyPair()
        val second = PairingCrypto.generateEphemeralKeyPair()

        val fingerprint = PairingCrypto.fingerprint(first.public)
        assertNotNull(fingerprint)
        assertEquals(PairingCrypto.FINGERPRINT_BYTES, fingerprint!!.size)
        assertArrayEquals(fingerprint, PairingCrypto.fingerprintOf(first.public.encoded))
        assertFalse("two keys must not share a fingerprint", fingerprint.contentEquals(PairingCrypto.fingerprint(second.public)))
        assertNull(PairingCrypto.fingerprint(null))
        assertNull(PairingCrypto.fingerprintOf(null))
    }

    @Test
    fun `constant time compare never shortcuts on length or content`() {
        assertTrue(PairingCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(PairingCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(PairingCrypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2)))
        assertFalse(PairingCrypto.constantTimeEquals(ByteArray(0), ByteArray(0)))
        assertFalse(PairingCrypto.constantTimeEquals(null, byteArrayOf(1)))
        assertFalse(PairingCrypto.constantTimeEquals(byteArrayOf(1), null))
    }
}
