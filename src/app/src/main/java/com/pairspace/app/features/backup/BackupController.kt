// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.backup

import android.content.Context
import com.pairspace.app.App
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.data.AppDb
import com.pairspace.app.data.BackupSnapshot
import com.pairspace.app.domain.backup.BackupArchiveWriter
import com.pairspace.app.domain.backup.BackupCrypto
import com.pairspace.app.domain.backup.BackupFormat
import com.pairspace.app.domain.backup.BackupManifestCodec
import com.pairspace.app.domain.backup.BackupPolicy
import java.io.File
import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * Create pipeline for the encrypted backup (`G §1.6`, §1.11).
 *
 * Pass 1 (hash + snapshot) runs entirely in `cacheDir/backup/staging-<uuid>`; pass 2 streams the
 * archive straight into the caller's `OutputStream` (a SAF document) or to a share scratch file.
 * The staging tree and the derived keys are erased in a `finally`.
 */
object BackupController {

    @Volatile
    private var cancelled = false

    fun cancel(context: Context) {
        cancelled = true
        runCatching {
            File(context.applicationContext.cacheDir, "backup").listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    fun create(
        context: Context,
        passphrase: CharArray,
        output: OutputStream,
        onProgress: (String) -> Unit = {},
    ): Outcome<BackupManifestCodec.BackupManifest> {
        cancelled = false
        val validated = BackupPolicy.validate(passphrase)
        if (validated is Outcome.Err) return validated
        val pass = (validated as Outcome.Ok).value
        val app = context.applicationContext as App
        val staging = File(File(context.applicationContext.cacheDir, "backup"), "staging-${UUID.randomUUID()}")
        val salt = ByteArray(BackupFormat.SALT_BYTES).also { SecureRandom().nextBytes(it) }
        var keys: BackupCrypto.ArchiveKeys? = null
        return try {
            onProgress("Reading your data…")
            val derived = BackupCrypto.deriveKeys(pass, salt, BackupFormat.WRITE_ITERATIONS)
            keys = derived
            val snapshot = when (val prepared = BackupSnapshot.prepare(context, app, staging, derived)) {
                is Outcome.Err -> return prepared
                is Outcome.Ok -> prepared.value
            }
            if (cancelled) return Outcome.Err("backup_busy", "The backup was cancelled.")
            onProgress("Encrypting ${snapshot.entries.size} files…")
            val writer = BackupArchiveWriter(output, pass, salt)
            when (val written = writer.write(snapshot.manifest, snapshot.entries)) {
                is Outcome.Err -> written
                is Outcome.Ok -> Outcome.Ok(snapshot.manifest)
            }
        } catch (t: Throwable) {
            Logx.w("Backup: create pipeline failed", t)
            Outcome.Err(BackupFormat.ERR_IO, "Could not create the backup.")
        } finally {
            pass.fill('\u0000')
            keys?.wipe()
            runCatching { staging.deleteRecursively() }
            runCatching { File(context.applicationContext.cacheDir, "backup").listFiles()?.forEach { it.deleteRecursively() } }
        }
    }

    /** True while the database lock/schema still matches, used before an export is offered. */
    fun schemaVersion(): Int = AppDb.VERSION
}
