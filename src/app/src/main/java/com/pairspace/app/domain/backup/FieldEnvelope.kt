// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome
import java.security.SecureRandom
import java.util.Base64

/**
 * Portable field-encryption envelope used inside a backup snapshot
 * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.6).
 *
 * `FieldCipher` ciphertext is bound to the Android Keystore alias `pairspace.field.v1` and cannot
 * leave the device, so the snapshot can never carry it. Every field-encrypted cell is rewritten to
 *
 * ```text
 * benc:v1:<b64url(nonce12)>:<b64url(ciphertext+tag)>
 * AAD = "benc:v1|" + table + "|" + column
 * ```
 *
 * The AAD binds a value to its column, so swapping two cells fails to open. Restore decrypts under
 * the archive's `K_field` and re-encrypts under the target device's `FieldCipher`.
 */
object FieldEnvelope {

    const val PREFIX: String = "benc:v1:"
    const val NONCE_BYTES: Int = 12
    const val TAG_BITS: Int = 128

    private val RANDOM = SecureRandom()

    /** Encrypts [plain] for [table].[column]; an empty value stays empty. */
    fun wrap(keys: BackupCrypto.ArchiveKeys, table: String, column: String, plain: String): String {
        if (plain.isEmpty()) return ""
        val nonce = ByteArray(NONCE_BYTES).also { RANDOM.nextBytes(it) }
        val sealed = BackupCrypto.seal(keys.kField, nonce, plain.toByteArray(Charsets.UTF_8), aad(table, column))
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return PREFIX + encoder.encodeToString(nonce) + ":" + encoder.encodeToString(sealed)
    }

    /** Decrypts a `benc:v1` value; empty stays empty; anything else is a typed failure. */
    fun unwrap(keys: BackupCrypto.ArchiveKeys, table: String, column: String, stored: String): Outcome<String> {
        if (stored.isEmpty()) return Outcome.Ok("")
        if (!stored.startsWith(PREFIX)) {
            return Outcome.Err(BackupFormat.ERR_UNSUPPORTED_ENVELOPE, "This backup holds a value it cannot read.")
        }
        val body = stored.substring(PREFIX.length)
        val split = body.indexOf(':')
        if (split <= 0) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A stored value is damaged.")
        return try {
            val decoder = Base64.getUrlDecoder()
            val nonce = decoder.decode(body.substring(0, split))
            val sealed = decoder.decode(body.substring(split + 1))
            if (nonce.size != NONCE_BYTES) return Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A stored value is damaged.")
            val plain = BackupCrypto.open(keys.kField, nonce, sealed, aad(table, column))
                ?: return Outcome.Err(BackupFormat.ERR_ENTRY_HASH_MISMATCH, "A stored value failed its integrity check.")
            Outcome.Ok(String(plain, Charsets.UTF_8))
        } catch (e: Exception) {
            Outcome.Err(BackupFormat.ERR_BAD_ENTRY, "A stored value is damaged.")
        }
    }

    fun isEnvelope(stored: String): Boolean = stored.startsWith(PREFIX)

    fun aad(table: String, column: String): ByteArray =
        "benc:v1|$table|$column".toByteArray(Charsets.UTF_8)
}
