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
 * `inbox.title/body`, `checkins.value`, and (v6 phase 1) `recipes.title/note/ingredients/steps`,
 * `meal_plans.label`, `gifts.title/note/url/price_label/occasion`, `watch_parties.title/media_ref`,
 * `watch_events.payload`, `focus_sessions.note`, `pet_state.name`, `pet_events.note`,
 * `journey_steps.answer_self/answer_partner`, `affirmations.text`, `albums.title`,
 * `album_items.caption`, `capsules.title/letter`, `songs.title/artist/note/media_ref`,
 * `postcards.caption`.
 *
 * Deliberately NOT encrypted (documented limitation): identifiers, timestamps, coordinates
 * (`locations.lat/lon`, `places.lat/lon`), enum/flag columns, numbers, ISO dates, waveform strings
 * and file paths. Those are either needed for `ORDER BY`/`WHERE`/indexes or are not user-authored
 * text; the file itself remains in app-private, credential-encrypted storage.
 */
object FieldCipher {

    fun encrypt(plain: String): String = TokenCipher.encryptField(plain)

    fun decrypt(stored: String): String = TokenCipher.decryptField(stored)

    fun isEncrypted(stored: String): Boolean = TokenCipher.isEncrypted(stored)

    /**
     * Strict classification for the encrypted-backup pipeline
     * (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.6): an empty value stays empty, a legacy
     * plaintext value is [FieldValue.Plain], an `enc:v1:` value that opens is
     * [FieldValue.Encrypted], and an `enc:v1:` value whose Keystore key is gone is
     * [FieldValue.Undecryptable] instead of silently becoming "".
     */
    fun decryptStrict(stored: String): FieldValue = TokenCipher.decryptFieldStrict(stored)
}

/** Result of [FieldCipher.decryptStrict]. */
sealed interface FieldValue {
    data class Plain(val text: String) : FieldValue
    data class Encrypted(val text: String) : FieldValue
    data object Undecryptable : FieldValue
}


