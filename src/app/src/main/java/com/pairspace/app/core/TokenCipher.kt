// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES/GCM encryption at rest keyed by the Android Keystore (hardware-backed where available).
 *
 * Storage format: `enc:v1:<base64(iv)>:<base64(ciphertext+tag)>`.
 *
 * Contract (SEC-03/SEC-04):
 * - [encrypt] never throws. If the Keystore is unavailable (no provider, key generation denied)
 *   it logs one warning and returns the value unchanged, so the caller keeps working; a legacy
 *   plaintext value therefore remains readable after the fallback path has been taken.
 * - [decrypt] is idempotent with legacy plaintext: anything without the `enc:v1:` prefix is
 *   returned unchanged. A value that cannot be decrypted (key destroyed/wiped) yields an empty
 *   string rather than the ciphertext or an exception, so a database read never crashes a screen.
 * - Empty strings are never encrypted and never prefixed.
 *
 * Encryption is randomized (a fresh IV per value), so the same plaintext produces different
 * ciphertext. Values are only ever compared after decryption, never at the SQL level.
 */
object TokenCipher {

    private const val PREFIX = "enc:v1:"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TOKEN_ALIAS = "pairspace.token.v1"
    private const val FIELD_ALIAS = "pairspace.field.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val SEPARATOR = ':'

    /**
     * Keystore lookups are comparatively expensive and every database read decrypts several
     * columns, so the (process-lifetime) keys are cached. Deleting the keys clears the cache.
     */
    private val keyCache = ConcurrentHashMap<String, SecretKey>()

    /** Encrypts the operator's backend token with its own Keystore alias. */
    fun encrypt(value: String): String = encryptWith(TOKEN_ALIAS, value)

    /** Decrypts a stored token; plaintext (legacy) values are returned unchanged. */
    fun decrypt(value: String): String = decryptWith(TOKEN_ALIAS, value)

    /** Encrypts a sensitive database column with a Keystore alias separate from the token key. */
    internal fun encryptField(value: String): String = encryptWith(FIELD_ALIAS, value)

    /** Decrypts a database column; plaintext (legacy rows) values are returned unchanged. */
    internal fun decryptField(value: String): String = decryptWith(FIELD_ALIAS, value)

    /**
     * Strict decryption for the backup pipeline: distinguishes "no ciphertext" from "ciphertext
     * we cannot read" so a backup cannot silently write holes (G §1.6).
     */
    internal fun decryptFieldStrict(value: String): com.pairspace.app.core.FieldValue {
        if (value.isEmpty()) return com.pairspace.app.core.FieldValue.Plain("")
        if (!value.startsWith(PREFIX)) return com.pairspace.app.core.FieldValue.Plain(value)
        return try {
            val body = value.substring(PREFIX.length)
            val split = body.indexOf(SEPARATOR)
            if (split <= 0) return com.pairspace.app.core.FieldValue.Undecryptable
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(body.substring(0, split))
            val payload = decoder.decode(body.substring(split + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(FIELD_ALIAS), GCMParameterSpec(GCM_TAG_BITS, iv))
            com.pairspace.app.core.FieldValue.Encrypted(String(cipher.doFinal(payload), Charsets.UTF_8))
        } catch (e: Exception) {
            com.pairspace.app.core.FieldValue.Undecryptable
        }
    }

    /** True when the value carries the encryption prefix (exposed for tests/diagnostics). */
    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    /**
     * Removes both Keystore entries. Called only from the full-wipe path: any remaining
     * ciphertext becomes undecryptable, which is the intended outcome of "delete everything".
     */
    fun deleteKeys() {
        keyCache.clear()
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            listOf(TOKEN_ALIAS, FIELD_ALIAS).forEach { alias ->
                if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            }
        }.onFailure { Logx.w("Could not delete Keystore keys", it) }
    }

    private fun encryptWith(alias: String, value: String): String {
        if (value.isEmpty() || value.startsWith(PREFIX)) return value
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(alias))
            val iv = cipher.iv
            val payload = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val encoder = Base64.getEncoder()
            buildString {
                append(PREFIX)
                append(encoder.encodeToString(iv))
                append(SEPARATOR)
                append(encoder.encodeToString(payload))
            }
        } catch (e: Exception) {
            // Keystore unavailable: keep the app usable and never crash. Stored in the clear,
            // which is strictly better than losing the operator's configuration.
            Logx.w("Keystore unavailable; value stored without encryption", e)
            value
        }
    }

    private fun decryptWith(alias: String, value: String): String {
        if (!value.startsWith(PREFIX)) return value
        return try {
            val body = value.substring(PREFIX.length)
            val split = body.indexOf(SEPARATOR)
            if (split <= 0) return ""
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(body.substring(0, split))
            val payload = decoder.decode(body.substring(split + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(alias), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(payload), Charsets.UTF_8)
        } catch (e: Exception) {
            // Ciphertext without a key (e.g. Keystore cleared) must not crash a read path.
            Logx.w("Could not decrypt a stored value; treating it as empty", e)
            ""
        }
    }

    private fun secretKey(alias: String): SecretKey {
        keyCache[alias]?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(alias, null)
        val key = if (existing is KeyStore.SecretKeyEntry) {
            existing.secretKey
        } else {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generator.generateKey()
        }
        keyCache[alias] = key
        return key
    }
}



