// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

/**
 * The field-encryption column inventory (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.6/§1.12).
 *
 * Every `FieldCipher.encrypt(...)` call site in `data/Db.kt` is listed here, grouped by table, so
 * the Android snapshot can rewrite exactly those cells into the portable `benc:v1` envelope and
 * the restore can put them back under the target Keystore. `BackupFieldColumnsTest` reads
 * `data/Db.kt` and pins the multiset against this list: a new encrypted column cannot be added
 * without updating the backup (which would otherwise restore plaintext holes).
 */
object BackupFieldColumns {

    /** Database entry name of the snapshot. */
    const val SNAPSHOT_ENTRY: String = BackupPaths.DB_ENTRY

    val ALL: List<BackupManifestCodec.FieldColumn> = listOf(
        BackupManifestCodec.FieldColumn("messages", listOf("text")),
        BackupManifestCodec.FieldColumn("memories", listOf("title", "note", "place", "milestone")),
        BackupManifestCodec.FieldColumn("stories", listOf("text")),
        BackupManifestCodec.FieldColumn("checkins", listOf("value")),
        BackupManifestCodec.FieldColumn("inbox", listOf("title", "body")),
        BackupManifestCodec.FieldColumn("trips", listOf("title", "note")),
        BackupManifestCodec.FieldColumn("places", listOf("name")),
        BackupManifestCodec.FieldColumn("pinned_status", listOf("text")),
        BackupManifestCodec.FieldColumn("countdowns", listOf("label")),
        BackupManifestCodec.FieldColumn("cycle_days", listOf("symptoms", "notes")),
        BackupManifestCodec.FieldColumn("recipes", listOf("title", "note", "ingredients", "steps")),
        BackupManifestCodec.FieldColumn("meal_plans", listOf("label")),
        BackupManifestCodec.FieldColumn("gifts", listOf("title", "note", "url", "price_label", "occasion")),
        BackupManifestCodec.FieldColumn("watch_parties", listOf("title", "media_ref")),
        BackupManifestCodec.FieldColumn("watch_events", listOf("payload")),
        BackupManifestCodec.FieldColumn("focus_sessions", listOf("note")),
        BackupManifestCodec.FieldColumn("pet_state", listOf("name")),
        BackupManifestCodec.FieldColumn("pet_events", listOf("note")),
        BackupManifestCodec.FieldColumn("journey_steps", listOf("answer_self", "answer_partner")),
        BackupManifestCodec.FieldColumn("affirmations", listOf("text")),
        BackupManifestCodec.FieldColumn("albums", listOf("title")),
        BackupManifestCodec.FieldColumn("album_items", listOf("caption")),
        BackupManifestCodec.FieldColumn("capsules", listOf("title", "letter")),
        BackupManifestCodec.FieldColumn("songs", listOf("title", "artist", "note", "media_ref")),
        BackupManifestCodec.FieldColumn("postcards", listOf("caption")),
    )

    /** Flat `table.column` names, for tests and diagnostics. */
    fun flat(): List<String> = ALL.flatMap { column -> column.columns.map { "${column.table}.$it" } }

    /** Total number of encrypted columns. */
    fun count(): Int = flat().size
}
