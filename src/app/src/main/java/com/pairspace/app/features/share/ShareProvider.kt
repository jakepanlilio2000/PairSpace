// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.share

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * A minimal framework content provider for sharing a generated PNG
 * (`docs/design/H_WIDGET_WRAPPED.md` §4.7). AndroidX `FileProvider` is unavailable (no runtime
 * libraries), so this implements the same read-only contract by hand:
 *
 * `content://<applicationId>.share/wrapped/<name>` → `cacheDir/wrapped/<name>`
 *
 * Not exported; the sending activity grants one read URI per `ACTION_SEND`. Paths are
 * canonicalised and required to stay inside `cacheDir/wrapped`, so `../` traversal cannot escape.
 */
class ShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/png"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolve(uri) ?: return null
        val name = file.name
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns, 1)
        cursor.addRow(arrayOf<Any?>(name, file.length()))
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("ShareProvider is read-only")
        val file = resolve(uri) ?: throw FileNotFoundException("Unknown share path")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("ShareProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("ShareProvider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("ShareProvider is read-only")

    private fun resolve(uri: Uri): File? {
        val context = context ?: return null
        if (uri.pathSegments.size != 2 || uri.pathSegments[0] != "wrapped") return null
        val name = uri.pathSegments[1]
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "..") return null
        val root = cacheDir(context).canonicalFile
        val candidate = File(root, name).canonicalFile
        if (!candidate.path.startsWith(root.path + File.separator)) return null
        return candidate.takeIf { it.isFile }
    }

    companion object {
        const val AUTHORITY_SUFFIX = ".share"

        fun cacheDir(context: Context): File =
            File(context.applicationContext.cacheDir, "wrapped").apply { mkdirs() }

        fun authority(context: Context): String =
            context.applicationContext.packageName + AUTHORITY_SUFFIX

        fun uriFor(context: Context, file: File): Uri =
            Uri.parse("content://${authority(context)}/wrapped/${file.name}")
    }
}
