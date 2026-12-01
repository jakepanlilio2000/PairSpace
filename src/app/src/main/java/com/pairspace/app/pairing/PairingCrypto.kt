// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Which side of a LAN link a frame or a key belongs to.
 *
 * The wire spelling (`a2b` / `b2a`) is part of the authenticated data of every frame, so a frame
 * replayed in the other direction fails authentication instead of being accepted.
 */
enum class Direction(val code: Int, val wire: String) {
    A_TO_B(1, "a2b"),
    B_TO_A(2, "b2a"),
    ;

    /** The direction the peer of the same link uses. */
    fun peer(): Direction = if (this == A_TO_B) B_TO_A else A_TO_B

    companion object {
        /** The direction carrying [code] on the wire, or null when the byte is unknown. */
        fun fromCode(code: Int): Direction? = entries.firstOrNull { it.code == code }

        /** The direction spelled [wire], or null when the string is unknown. */
        fun fromWire(wire: String?): Direction? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The two AES-256-GCM transport keys of one endpoint.
 *
 * Both devices run [PairingCrypto.deriveKeys] over the same ECDH secret with opposite
 * [Direction]s, so one side's [sendKey] is the other side's [recvKey].
 */
data class KeyMaterial(val sendKey: ByteArray, val recvKey: ByteArray)

/**
 * Ephemeral ECDH P-256, HKDF-SHA256 and AES-256-GCM for the LAN pairing link.
 *
 * Everything here is plain JVM (no `android.*`, no external dependency) so the whole pairing
 * protocol can be exercised by the JVM unit tests. The primitives follow the v1 design in
 * `docs/LAN_PAIRING.md`:
 *
 *  - ephemeral P-256 key pairs (`KeyPairGenerator("EC")` with `secp256r1`);
 *  - `Z = ECDH(priv, peerPub)`, rejecting peer keys that are not a valid P-256 point;
 *  - HKDF-SHA256 (`extract` then `expand`, implemented over `Mac("HmacSHA256")`) with
 *    `info = "pairspace/pair/v1"` producing one key per direction;
 *  - AES-256-GCM with an explicit 12-byte nonce, a 128-bit tag and caller-supplied AAD.
 *
 * Peer keys are validated before use: the point must be a finite point on the P-256 curve
 * (`y^2 = x^3 - 3x + b mod p`), the derived secret must be exactly 32 bytes, must not be
 * all-zero, and must be reproduced identically by an independent second agreement. That last
 * check is cheap insurance against a provider that silently returns a constant for a bad point.
 */
object PairingCrypto {

    /** Size of a SHA-256 digest and of an HKDF-SHA256 pseudorandom key. */
    const val HASH_BYTES: Int = 32

    /** Size of one AES-256-GCM key. */
    const val KEY_BYTES: Int = 32

    /** Size of the GCM nonce. A 96-bit nonce is the value GCM is defined for. */
    const val NONCE_BYTES: Int = 12

    /** GCM tag size, in bits. */
    const val TAG_BITS: Int = 128

    /** Size of the raw ECDH shared secret for P-256. */
    const val SHARED_SECRET_BYTES: Int = 32

    /** Size of the short public-key fingerprint carried in the invite. */
    const val FINGERPRINT_BYTES: Int = 4

    /** Length of the long (discovery/relay) fingerprint prefix. */
    const val FINGERPRINT_LONG_BYTES: Int = 8

    /** Size of an uncompressed P-256 point: one `0x04` marker plus 32-byte X and Y. */
    const val PUBLIC_KEY_RAW_BYTES: Int = 65

    /** Size of the DER (X.509 SubjectPublicKeyInfo) encoding of a P-256 public key. */
    const val PUBLIC_KEY_X509_BYTES: Int = 91

    /** HKDF `info` of pairing protocol v1. */
    const val DEFAULT_INFO: String = "pairspace/pair/v1"

    private const val CURVE_NAME = "secp256r1"

    private val random: SecureRandom = SecureRandom()

    private val P256_P: BigInteger =
        BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val P256_B: BigInteger =
        BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val P256_A: BigInteger = P256_P.subtract(BigInteger.valueOf(3))

    /** DER prefix of a P-256 SubjectPublicKeyInfo; a raw point is appended to it. */
    private val P256_X509_PREFIX: ByteArray = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D,
        0x02, 0x01, 0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01,
        0x07, 0x03, 0x42, 0x00,
    )

    /** Fresh `SecureRandom` bytes, used for ephemeral nonces. */
    fun randomBytes(size: Int): ByteArray {
        require(size >= 0) { "size must not be negative" }
        val bytes = ByteArray(size)
        random.nextBytes(bytes)
        return bytes
    }

    /** A fresh 12-byte GCM nonce. Never reuse a nonce with the same key. */
    fun randomNonce(): ByteArray = randomBytes(NONCE_BYTES)

    /** True when every byte of [bytes] is zero (the identity-like value that must be rejected). */
    fun isAllZero(bytes: ByteArray): Boolean = bytes.all { it == 0.toByte() }

    /** Length-constant, content-constant comparison; never short-circuits on the first difference. */
    fun constantTimeEquals(a: ByteArray?, b: ByteArray?): Boolean {
        if (a == null || b == null) return false
        if (a.size != b.size) return false
        if (a.isEmpty()) return false
        var diff = 0
        for (index in a.indices) diff = diff or (a[index].toInt() xor b[index].toInt())
        return diff == 0
    }

    /**
     * Is `(x, y)` a finite point on NIST P-256?
     *
     * Coordinates outside `[0, p)` and points that do not satisfy `y^2 = x^3 - 3x + b (mod p)`
     * are rejected. This is the explicit guard against invalid-curve peer keys.
     */
    fun isOnP256Curve(x: BigInteger?, y: BigInteger?): Boolean {
        if (x == null || y == null) return false
        if (x.signum() < 0 || y.signum() < 0) return false
        if (x >= P256_P || y >= P256_P) return false
        val left = y.multiply(y).mod(P256_P)
        val right = x.multiply(x).multiply(x)
            .add(P256_A.multiply(x))
            .add(P256_B)
            .mod(P256_P)
        return left == right
    }

    /** A fresh ephemeral P-256 key pair; both halves are thrown away when pairing ends. */
    fun generateEphemeralKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE_NAME), random)
        return generator.generateKeyPair()
    }

    /** X.509 / SubjectPublicKeyInfo bytes of [publicKey], or null when the key is not EC. */
    fun encodePublicKey(publicKey: PublicKey?): ByteArray? {
        if (publicKey == null || publicKey.algorithm != "EC") return null
        return publicKey.encoded
    }

    /** Parses X.509 bytes and validates that the result is a finite point on P-256. */
    fun decodePublicKey(encoded: ByteArray?): PublicKey? {
        if (encoded == null || encoded.isEmpty()) return null
        return try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
            if (validatePeerPublicKey(key)) key else null
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Uncompressed 65-byte form (`0x04 || X || Y`) of [publicKey]. */
    fun encodeRawPublicKey(publicKey: PublicKey?): ByteArray? {
        val ec = publicKey as? ECPublicKey ?: return null
        val point = ec.w
        if (point == ECPoint.POINT_INFINITY) return null
        val x = fixedWidth(point.affineX)
        val y = fixedWidth(point.affineY)
        return ByteArray(PUBLIC_KEY_RAW_BYTES).also { out ->
            out[0] = 0x04
            x.copyInto(out, 1)
            y.copyInto(out, 1 + 32)
        }
    }

    /** Parses an uncompressed 65-byte point and validates it on the curve. */
    fun decodeRawPublicKey(raw: ByteArray?): PublicKey? {
        if (raw == null || raw.size != PUBLIC_KEY_RAW_BYTES || raw[0] != 0x04.toByte()) return null
        val encoded = ByteArray(P256_X509_PREFIX.size + raw.size)
        P256_X509_PREFIX.copyInto(encoded, 0)
        raw.copyInto(encoded, P256_X509_PREFIX.size)
        return decodePublicKey(encoded)
    }

    /** True when [publicKey] is an EC key whose point is finite and on P-256. */
    fun validatePeerPublicKey(publicKey: PublicKey?): Boolean {
        val ec = publicKey as? ECPublicKey ?: return false
        if (ec.algorithm != "EC") return false
        val point = ec.w
        if (point == ECPoint.POINT_INFINITY) return false
        return isOnP256Curve(point.affineX, point.affineY)
    }

    /**
     * `Z = ECDH(privateKey, peerPublicKey)`.
     *
     * Returns null (never a partial or bogus secret) when the peer key is missing, not an EC
     * key, not a finite P-256 point, all-zero, of the wrong length, or when two independent
     * agreements disagree.
     */
    fun sharedSecret(privateKey: PrivateKey?, peerPublicKey: PublicKey?): ByteArray? {
        if (privateKey == null || peerPublicKey == null) return null
        if (privateKey.algorithm != "EC") return null
        if (!validatePeerPublicKey(peerPublicKey)) return null
        val first = agree(privateKey, peerPublicKey) ?: return null
        val second = agree(privateKey, peerPublicKey) ?: return null
        if (!constantTimeEquals(first, second)) return null
        if (first.size != SHARED_SECRET_BYTES) return null
        if (isAllZero(first)) return null
        return first
    }

    /**
     * HKDF-SHA256 (RFC 5869): extract then expand.
     *
     * An empty [salt] is replaced by [HASH_BYTES] zero bytes as the RFC prescribes. The output
     * is limited to `255 * 32` bytes. This exists so no external HKDF dependency is needed.
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * HASH_BYTES)) { "HKDF length out of range: $length" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_BYTES) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val okm = ByteArray(length)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val input = ByteArray(block.size + info.size + 1)
            block.copyInto(input, 0)
            info.copyInto(input, block.size)
            input[input.size - 1] = counter.toByte()
            block = hmacSha256(prk, input)
            val take = minOf(block.size, length - offset)
            block.copyInto(okm, offset, 0, take)
            offset += take
            counter += 1
        }
        return okm
    }

    /** HMAC-SHA256 of [data] under [key]. */
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * One key per direction from the ECDH secret.
     *
     * `HKDF(Z, salt, info, 64)` yields `k_a2b || k_b2a`. The endpoint that sends `a2b` frames
     * gets `k_a2b` as [KeyMaterial.sendKey]; its peer, which derives with [Direction.B_TO_A],
     * gets the same bytes as [KeyMaterial.recvKey].
     */
    fun deriveKeys(
        sharedSecret: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        direction: Direction,
    ): KeyMaterial {
        require(sharedSecret.isNotEmpty()) { "shared secret must not be empty" }
        require(!isAllZero(sharedSecret)) { "shared secret must not be all zero" }
        val okm = hkdfSha256(sharedSecret, salt, info, KEY_BYTES * 2)
        val a2b = okm.copyOfRange(0, KEY_BYTES)
        val b2a = okm.copyOfRange(KEY_BYTES, KEY_BYTES * 2)
        return when (direction) {
            Direction.A_TO_B -> KeyMaterial(sendKey = a2b, recvKey = b2a)
            Direction.B_TO_A -> KeyMaterial(sendKey = b2a, recvKey = a2b)
        }
    }

    /** [deriveKeys] with the protocol v1 `info` string. */
    fun deriveKeys(sharedSecret: ByteArray, salt: ByteArray, direction: Direction): KeyMaterial =
        deriveKeys(sharedSecret, salt, DEFAULT_INFO.toByteArray(Charsets.UTF_8), direction)

    /**
     * AES-256-GCM encryption with an explicit [nonce] and [aad].
     *
     * The ciphertext already carries the 128-bit tag; [decrypt] is the only way to use it.
     * Callers must never encrypt two messages under the same key with the same nonce.
     */
    fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0),
    ): ByteArray {
        require(key.size == KEY_BYTES) { "AES-256 needs a 32-byte key" }
        require(nonce.size == NONCE_BYTES) { "GCM needs a 12-byte nonce" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /**
     * AES-256-GCM decryption. Returns null for a bad tag, a bad nonce, a bad key or any
     * malformed input; authentication failure is data, not an exception, on this path.
     */
    fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray = ByteArray(0),
    ): ByteArray? {
        if (key.size != KEY_BYTES) return null
        if (nonce.size != NONCE_BYTES) return null
        if (ciphertext.size < TAG_BITS / 8) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce),
            )
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** The 4-byte invite fingerprint: the first bytes of SHA-256 over the X.509 encoding. */
    fun fingerprint(publicKey: PublicKey?): ByteArray? {
        val encoded = encodePublicKey(publicKey) ?: return null
        return fingerprintOf(encoded)
    }

    /** The 4-byte fingerprint of an X.509-encoded public key. */
    fun fingerprintOf(encodedPublicKey: ByteArray?): ByteArray? {
        if (encodedPublicKey == null || encodedPublicKey.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(encodedPublicKey)
        return digest.copyOf(FINGERPRINT_BYTES)
    }

    /**
     * The 8-byte "long" fingerprint used by `_pairspace._tcp.` TXT records and the relay routing
     * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §2.1/§4.2). Same digest, more prefix bytes; the
     * shipped 4-byte [fingerprint] and the eight-character invite are unchanged.
     */
    fun fingerprintLong(publicKey: PublicKey?): ByteArray? {
        val encoded = encodePublicKey(publicKey) ?: return null
        return fingerprintLongOf(encoded)
    }

    fun fingerprintLongOf(encodedPublicKey: ByteArray?): ByteArray? {
        if (encodedPublicKey == null || encodedPublicKey.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(encodedPublicKey)
        return digest.copyOf(FINGERPRINT_LONG_BYTES)
    }

    private fun agree(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray? = try {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey, random)
        agreement.doPhase(peerPublicKey, true)
        agreement.generateSecret()
    } catch (e: GeneralSecurityException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun fixedWidth(value: BigInteger?): ByteArray {
        val raw = value?.toByteArray() ?: ByteArray(32)
        val trimmed = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        val out = ByteArray(32)
        trimmed.copyInto(out, 32 - trimmed.size)
        return out
    }
}
