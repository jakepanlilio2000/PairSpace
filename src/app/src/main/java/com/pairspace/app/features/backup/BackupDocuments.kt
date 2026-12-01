// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.backup

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.pairspace.app.core.Logx
import java.io.File
import java.time.LocalDate
import java.util.UUID

/**
 * SAF / share plumbing for the encrypted backup (`G §1.11`).
 *
 * The manifest pins **0 FileProviders**, so the archive is streamed straight into an
 * `ACTION_CREATE_DOCUMENT` stream, and the share sheet receives a ciphertext file published
 * through a pending `MediaStore.Downloads` row that belongs to this app (deleted again as soon as
 * the chooser returns).
 */
object BackupDocuments {

    const val MIME = "application/octet-stream"
    const val EXTENSION = "pairspace"
    const val DOWNLOADS_DIR = "PairSpace"

    private val SHARE_INTENT_REQUEST = 7_401

    fun suggestedName(): String = "pairspace-backup-${LocalDate.now()}.$EXTENSION"

    fun createDocumentIntent(): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = MIME
        putExtra(Intent.EXTRA_TITLE, suggestedName())
    }

    fun openDocumentIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(MIME, "application/zip", "application/octet-stream"))
    }

    /** Scratch file for the "Save & share" path (ciphertext only, `cacheDir/backup`). */
    fun shareFile(context: Context): File {
        val directory = File(context.applicationContext.cacheDir, "backup").apply { mkdirs() }
        directory.listFiles()?.forEach { it.delete() }
        return File(directory, "share-${UUID.randomUUID()}.$EXTENSION")
    }

    /** Publishes [file] as a pending Downloads row and returns the content URI. */
    fun publishToDownloads(context: Context, file: File): Uri? = runCatching {
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_DIR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri).use { output ->
            if (output == null) return null
            file.inputStream().use { input -> input.copyTo(output) }
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        uri
    }.getOrElse {
        Logx.w("Backup: could not publish the share file", it)
        null
    }

    /** Removes our own published row and the cache file; safe to call twice. */
    fun deleteShared(context: Context, uri: Uri?, file: File?) {
        if (uri != null) runCatching { context.applicationContext.contentResolver.delete(uri, null, null) }
        file?.delete()
    }

    fun shareIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = MIME
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "PairSpace encrypted backup")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Removes crash leftovers from `cacheDir/backup` (also part of delete-all). */
    fun sweep(context: Context) {
        runCatching {
            File(context.applicationContext.cacheDir, "backup").listFiles()?.forEach { it.deleteRecursively() }
        }
    }
}
