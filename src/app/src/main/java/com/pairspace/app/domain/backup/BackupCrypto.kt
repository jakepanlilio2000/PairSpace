// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Key schedule, header authentication and AES-256-GCM primitives for the `.pairspace` archive
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.2–§1.3).
 *
 * ```text
 * K_pass   = PBKDF2-HMAC-SHA256(passphraseNfcUtf8, salt, iterations, 32)
 * K_header = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.header.v1", 32)
 * K_file   = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.file.v1",   32)
 * K_field  = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.field.v1",  32)
 * headerTag = HMAC-SHA256(K_header, headerBody[0..87))[0..16)
 * ```
 */
object BackupCrypto {

    const val HEADER_TAG_BYTES: Int = 16
    const val TAG_BITS: Int = 128
    const val HKDF_LEN: Int = 32

    /** The four derived keys; [wipe] zeroes them when an operation ends. */
    class ArchiveKeys(
        val kPass: ByteArray,
        val kHeader: ByteArray,
        val kFile: ByteArray,
        val kField: ByteArray,
    ) {
        fun wipe() {
            kPass.fill(0)
            kHeader.fill(0)
            kFile.fill(0)
            kField.fill(0)
        }
    }

    /** Derives the four keys from a normalized passphrase. */
    fun deriveKeys(passphrase: CharArray, salt: ByteArray, iterations: Int): ArchiveKeys {
        require(iterations in BackupFormat.MIN_ITERATIONS..BackupFormat.MAX_ITERATIONS)
        val pass = pbkdf2(passphrase, salt, iterations, 32)
        val kHeader = hkdfSha256(pass, salt, "pairspace.backup.header.v1".toByteArray(Charsets.UTF_8), HKDF_LEN)
        val kFile = hkdfSha256(pass, salt, "pairspace.backup.file.v1".toByteArray(Charsets.UTF_8), HKDF_LEN)
        val kField = hkdfSha256(pass, salt, "pairspace.backup.field.v1".toByteArray(Charsets.UTF_8), HKDF_LEN)
        return ArchiveKeys(pass, kHeader, kFile, kField)
    }

    /** PBKDF2-HMAC-SHA256 (RFC 8018); public so the known-answer test can pin the primitive. */
    fun pbkdf2(passphrase: CharArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        require(iterations >= 1)
        val spec = PBEKeySpec(passphrase, salt, iterations, length * 8)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    /** RFC 5869 HKDF-SHA256. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            previous.copyInto(output, offset, 0, take)
            offset += take
            counter++
        }
        return output
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** 16-byte header tag over the first 87 header bytes. */
    fun headerTag(keys: ArchiveKeys, headerBody: ByteArray): ByteArray =
        hmacSha256(keys.kHeader, headerBody).copyOf(HEADER_TAG_BYTES)

    /** AES-256-GCM seal; returns ciphertext followed by the 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** AES-256-GCM open; null when the tag does not verify (wrong key, nonce, AAD or tampering). */
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        cipher.doFinal(ciphertext)
    } catch (e: Exception) {
        null
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** Applies NFC normalisation to the raw passphrase code points, returning UTF-8 bytes. */
    fun passphraseBytes(raw: CharArray): ByteArray =
        java.text.Normalizer.normalize(String(raw), java.text.Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)

    /** Parses a header and verifies the header tag, mapping the failure to the stable codes. */
    fun verifyHeader(bytes: ByteArray, keys: ArchiveKeys): Outcome<BackupFormat.ParsedHeader> {
        val parsed = when (val result = BackupFormat.readHeader(bytes)) {
            is Outcome.Ok -> result.value
            is Outcome.Err -> return result
        }
        val expected = headerTag(keys, parsed.bodyBytes)
        if (!constantTimeEquals(expected, parsed.tag)) {
            return Outcome.Err(
                BackupFormat.ERR_WRONG_PASSPHRASE,
                "Wrong passphrase, or the file was damaged.",
            )
        }
        return Outcome.Ok(parsed)
    }
}
