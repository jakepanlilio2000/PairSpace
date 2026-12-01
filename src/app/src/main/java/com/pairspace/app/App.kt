// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import android.app.Application
import com.pairspace.app.core.Logx
import com.pairspace.app.core.SystemClock
import com.pairspace.app.core.TokenCipher
import com.pairspace.app.data.AppDb
import com.pairspace.app.data.Repositories
import com.pairspace.app.data.SettingsStore
import com.pairspace.app.features.beta.BetaStore
import com.pairspace.app.features.backup.BackupController
import com.pairspace.app.features.backup.BackupDocuments
import com.pairspace.app.features.doodle.DoodleStore
import com.pairspace.app.features.system.RestoreGuard
import com.pairspace.app.features.notify.CheckInReminders
import com.pairspace.app.features.notify.CycleReminders
import com.pairspace.app.features.security.AppLock
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.providers.ProviderRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Manual service locator: one database, one settings store, one provider registry.
 * Deliberately free of dependency-injection libraries so the build stays offline-safe.
 */
class App : Application() {

    lateinit var db: AppDb
        private set
    lateinit var settings: SettingsStore
        private set
    lateinit var repos: Repositories
        private set
    lateinit var providers: ProviderRegistry
        private set
    /** Private JSON store behind the beta modules (money, chores, lists, decks, love, games). */
    lateinit var beta: BetaStore
        private set
    /** Preferences-only canvas metadata store (`filesDir/doodles` holds the bytes). */
    lateinit var canvas: DoodleStore
        private set
    lateinit var io: ExecutorService
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        // G §5.2: an interrupted restore swap is completed or undone before the database opens.
        runCatching { RestoreGuard.recover(this) }
            .onFailure { Logx.w("Could not recover an interrupted restore", it) }
        runCatching { BackupDocuments.sweep(this) }
        db = AppDb(this)
        settings = SettingsStore(this)
        beta = BetaStore(this)
        canvas = DoodleStore(this)
        io = Executors.newFixedThreadPool(3)
        repos = Repositories(db, settings, SystemClock)
        providers = ProviderRegistry(settings, repos, SystemClock, File(filesDir, "store"), this)
        // The repository deletes attached photo files through the storage provider (SEC-07).
        repos.storage = providers.storage
        // v3: cold-start / resume-after-30 s app lock. One gate for every screen; screens can
        // additionally call AppLock.requireUnlock(this) in onResume for an inline prompt.
        runCatching { AppLock.installGate(this) }
            .onFailure { Logx.w("Could not install the app-lock gate", it) }
    }

    override fun onTerminate() {
        io.shutdown()
        super.onTerminate()
    }

    /** Refreshes provider bindings after the operator changes configuration. */
    fun refreshProviders() {
        providers = ProviderRegistry(settings, repos, SystemClock, File(filesDir, "store"), this)
        repos.storage = providers.storage
    }

    /**
     * The beta modules' whole private JSON store, grouped as `module -> key -> object`.
     *
     * This is an additive half of [Repositories.exportData] and therefore guarded: a damaged
     * preference must yield an empty object instead of aborting the user's export.
     */
    fun betaExportJson(): JSONObject =
        runCatching { beta.exportAll() }.getOrElse { JSONObject() }

    /** The canvas metadata array attached to the JSON export as the top-level `doodles` key. */
    fun canvasExportArray(): JSONArray =
        runCatching { canvas.exportArray() }.getOrElse { JSONArray() }

    /**
     * Re-opens the database after a restore swapped the file: the old [AppDb] held a connection
     * to the previous inode, so the repository graph is rebuilt around a fresh helper.
     */
    fun reopenDatabase() {
        runCatching { db.close() }
        db = AppDb(this)
        repos = Repositories(db, settings, SystemClock)
        repos.storage = providers.storage
    }

    /**
     * SEC-01: the complete "delete all local data" path.
     *
     * Order matters — every artifact the UI promises to remove is handled:
     * 1. database rows and preferences (preferences include the encrypted bearer token and the
     *    beta modules' `pairspace_beta` JSON store),
     * 2. app-private files: copied/staged photos under `filesDir/store`, the diagnostics log,
     *    any tile cache, and the whole cache directory,
     * 3. the SQLite file itself (close + delete, after `VACUUM` in [AppDb.wipe]) so deleted
     *    rows cannot be carved out of free pages,
     * 4. the Keystore keys, so any ciphertext that somehow survived is undecryptable,
     * 5. the provider bindings and the scheduled alarms, rebuilt/re-armed from the cleared settings,
     * 6. a widget refresh for every provider, so the home-screen widgets drop the couple data
     *    immediately,
     * 7. the app-lock state and its Keystore alias.
     *
     * Each step is individually guarded: a failure is logged and the remaining steps still run,
     * because a partial wipe is worse than a complete one.
     */
    fun wipeAllData() {
        // v1.1: stop an in-flight backup/restore before its files disappear under it.
        runCatching { BackupController.cancel(this) }
            .onFailure { Logx.w("Wipe: could not stop the backup", it) }
        runCatching { RestoreGuard.cancelInProgress(this) }
            .onFailure { Logx.w("Wipe: could not clear the restore marker", it) }
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).cancelAll()
        }
        runCatching { repos.deleteAllLocalData() }
            .onFailure { Logx.w("Wipe: could not clear database rows/preferences", it) }

        // Beta modules own a separate preferences file (`pairspace_beta`), so delete-all has to
        // clear it explicitly: no expense, chore, list, deck or game record may survive.
        runCatching { beta.clearAll() }
            .onFailure { Logx.w("Wipe: could not clear the beta module preferences", it) }

        // v1.1: the canvas metadata store and its media directory.
        runCatching { canvas.clearAll() }
            .onFailure { Logx.w("Wipe: could not clear the canvas preferences", it) }

        runCatching {
            File(filesDir, "store").deleteRecursively()
            File(filesDir, "diagnostics.log").delete()
            File(filesDir, "tiles").deleteRecursively()
            File(cacheDir, "tiles").deleteRecursively()
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            // v6 phase-1 media directories: shared albums, time-capsule media, postcards.
            File(filesDir, "albums").deleteRecursively()
            File(filesDir, "capsules").deleteRecursively()
            File(filesDir, "postcards").deleteRecursively()
            File(filesDir, "doodles").deleteRecursively()
            // v1.1: encrypted-backup staging / pre-restore and the export-share scratch.
            File(filesDir, "backup").deleteRecursively()
            File(cacheDir, "backup").deleteRecursively()
        }.onFailure { Logx.w("Wipe: could not delete app-private files", it) }

        runCatching { db.deleteDatabaseFiles() }
            .onFailure { Logx.w("Wipe: could not delete the database file", it) }

        TokenCipher.deleteKeys()

        // v3: no alarm may fire for a wiped install, and the app lock (plus its Keystore alias)
        // must not survive. Both are guarded so a failure cannot abort the rest of the wipe.
        runCatching { CheckInReminders.cancel(this) }
            .onFailure { Logx.w("Wipe: could not cancel the check-in reminder", it) }
        runCatching { CycleReminders.cancel(this) }
            .onFailure { Logx.w("Wipe: could not cancel the cycle reminder", it) }
        runCatching { AppLock.reset() }
            .onFailure { Logx.w("Wipe: could not reset the app lock", it) }

        runCatching { refreshProviders() }
            .onFailure { Logx.w("Wipe: could not refresh providers", it) }

        // v3: both widget providers (DaysTogether plus the couple-status widget when present).
        runCatching { WidgetRefresh.requestAll(this) }
            .onFailure { Logx.w("Wipe: could not refresh the widgets", it) }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}




