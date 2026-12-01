// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.system

import android.content.Context
import com.pairspace.app.core.Logx
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Durable restore marker (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.10).
 *
 * A restore replaces the live database and media directories by `rename()` inside `filesDir`.
 * Between those renames the process can die, so a marker is written (and fsynced) first and read
 * by [recover] as the **first statement of `App.onCreate`**:
 *
 * - phase ≤ 3 (staging only): delete the staging tree, keep the live data;
 * - phase ≥ 4 (live tree moved aside): complete the rollback from `pre-restore-*`.
 *
 * "When the evidence is ambiguous, keep the bytes that are already installed."
 */
object RestoreGuard {

    const val MARKER_NAME: String = "RESTORE_IN_PROGRESS"
    const val STAGING_PREFIX: String = "staging-"
    const val PRE_RESTORE_PREFIX: String = "pre-restore-"

    const val PHASE_STAGED: Int = 2
    const val PHASE_VERIFIED: Int = 3
    const val PHASE_SWAPPING: Int = 4
    const val PHASE_DONE: Int = 5

    private fun backupRoot(context: Context): File =
        File(context.applicationContext.filesDir, "backup").apply { mkdirs() }

    private fun marker(context: Context): File = File(backupRoot(context), MARKER_NAME)

    /** Writes/refreshes the marker at a phase. Each write is fsynced. */
    fun mark(context: Context, stagingName: String, preRestoreName: String, phase: Int) {
        runCatching {
            val json = JSONObject()
                .put("staging", stagingName)
                .put("preRestore", preRestoreName)
                .put("phase", phase)
                .put("atMs", System.currentTimeMillis())
            FileOutputStream(marker(context), false).use { stream ->
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
        }.onFailure { Logx.w("Restore: could not write the marker", it) }
    }

    fun begin(context: Context, stagingName: String, preRestoreName: String): Boolean {
        val root = backupRoot(context)
        if (marker(context).exists()) return false
        return runCatching {
            val json = JSONObject()
                .put("staging", stagingName)
                .put("preRestore", preRestoreName)
                .put("phase", 1)
                .put("atMs", System.currentTimeMillis())
            FileOutputStream(marker(context), false).use { stream ->
                stream.write(json.toString().toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
            root.isDirectory
        }.getOrDefault(false)
    }

    fun phase(context: Context): Int {
        val file = marker(context)
        if (!file.isFile) return 0
        return runCatching { JSONObject(file.readText()).optInt("phase", 0) }.getOrDefault(0)
    }

    fun stagingName(context: Context): String? =
        readString(context, "staging")

    fun preRestoreName(context: Context): String? =
        readString(context, "preRestore")

    private fun readString(context: Context, key: String): String? {
        val file = marker(context)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()).optString(key).takeIf { it.isNotBlank() } }.getOrNull()
    }

    fun clear(context: Context) {
        runCatching { marker(context).delete() }
    }

    /** Called by delete-all: no marker must survive into a wiped install. */
    fun cancelInProgress(context: Context) {
        clear(context)
        runCatching {
            backupRoot(context).listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /**
     * Startup recovery. Runs before `AppDb` is constructed, so it only moves files and preferences
     * back; the normal database open then reads the restored (or preserved) tree.
     */
    fun recover(context: Context) {
        val root = backupRoot(context)
        val file = marker(context)
        // Sweep leftovers even when no marker survived (a crash before the first write).
        runCatching {
            File(context.applicationContext.cacheDir, "backup").listFiles()?.forEach { it.deleteRecursively() }
        }
        if (!file.isFile) {
            runCatching {
                root.listFiles()
                    ?.filter { it.isDirectory && (it.name.startsWith(STAGING_PREFIX) || it.name.startsWith(PRE_RESTORE_PREFIX)) }
                    ?.forEach { it.deleteRecursively() }
            }
            return
        }
        val phase = phase(context)
        val staging = stagingName(context)
        val preRestore = preRestoreName(context)
        if (phase <= PHASE_VERIFIED) {
            staging?.let { File(root, it).deleteRecursively() }
            clear(context)
            return
        }
        // Phase 4/5: the live tree may have been moved aside; put it back.
        if (preRestore != null) {
            val kept = File(root, preRestore)
            if (kept.isDirectory) {
                runCatching { restorePreferences(context, kept) }
                runCatching { swapBack(context, kept) }
            }
        }
        staging?.let { File(root, it).deleteRecursively() }
        preRestore?.let { File(root, it).deleteRecursively() }
        clear(context)
        Logx.d("Restore: rolled back an interrupted swap")
    }

    private fun restorePreferences(context: Context, kept: File) {
        val file = File(kept, "prefs.json")
        if (!file.isFile) return
        val json = JSONObject(file.readText())
        val app = context.applicationContext as com.pairspace.app.App
        json.optJSONObject("settings")?.let {
            app.settings.restoreBackupJson(it, appLockAvailable = com.pairspace.app.features.security.AppLock.isAvailable(context))
        }
        json.optJSONObject("beta")?.let { app.beta.importAll(it) }
    }

    private fun swapBack(context: Context, kept: File) {
        val filesDir = context.applicationContext.filesDir
        val liveDb = File(filesDir, com.pairspace.app.data.AppDb.NAME)
        val keptDb = File(kept, com.pairspace.app.data.AppDb.NAME)
        if (keptDb.isFile) {
            liveDb.delete()
            keptDb.renameTo(liveDb)
        }
        for (root in listOf("store/photos", "albums", "capsules", "postcards", "doodles")) {
            val live = File(filesDir, root)
            val saved = File(kept, root.replace('/', '_'))
            if (saved.exists()) {
                live.deleteRecursively()
                live.parentFile?.mkdirs()
                saved.renameTo(live)
            }
        }
    }
}
