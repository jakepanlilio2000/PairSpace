// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.core

/**
 * Field-level encryption for user-authored text in SQLite (SEC-04).
 *
 * Wraps [TokenCipher] with a Keystore alias distinct from the backend token so that rotating
 * or deleting one key cannot silently corrupt the other. Stored values keep the `enc:v1:`
 * prefix; legacy plaintext rows read back unchanged and are re-encrypted on their next write.
 *
 * Encrypted columns: `messages.text`, `memories.title/note/place`, `stories.text`,
 * `inbox.title/body`, `checkins.value`.
 *
 * Deliberately NOT encrypted (documented limitation): identifiers, timestamps, coordinates
 * (`locations.lat/lon`, `places.lat/lon`), enum/flag columns and photo file paths. Those are
 * either needed for `ORDER BY`/`WHERE`/indexes or are not user-authored text; the file itself
 * remains in app-private, credential-encrypted storage.
 */
object FieldCipher {

    fun encrypt(plain: String): String = TokenCipher.encryptField(plain)

    fun decrypt(stored: String): String = TokenCipher.decryptField(stored)

    fun isEncrypted(stored: String): Boolean = TokenCipher.isEncrypted(stored)
}


