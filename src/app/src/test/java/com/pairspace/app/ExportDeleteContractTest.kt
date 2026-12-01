// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static "zero-orphan" contract for the data lifecycle (audit C §3, D_FIXES §6).
 *
 * The lifecycle rule is: every table that is created must be **wiped**, and every table holding
 * user data must be **exported**; every file directory and Keystore alias must be deleted by
 * `App.wipeAllData()`; the check-in alarm and both widgets must be reconciled on wipe.
 *
 * This test reads the sources (no Android runtime needed) and pins the exact lists. It is
 * deliberately strict: adding a table without adding it to `TABLES`/`exportData()` turns this
 * red, which is the whole point of the audit's "binding contract for any new table".
 *
 * Known-open findings are pinned as *documented exclusions* rather than silently ignored:
 * - `outbox` is a schema-only dead table, written and read nowhere (audit O-3); it stays
 *   excluded because it is an internal delivery queue, not user data.
 * `inbox` was an exclusion until the H/I fix pass (L-1) added it to `exportData()`; the pin is
 * now "exported" and turns red if the key is ever dropped again.
 */
class ExportDeleteContractTest {

    /** Table -> JSON key that carries it in `Repositories.exportData()`. */
    private val tableExportKeys = mapOf(
        "users" to "user",
        "couples" to "couple",
        "messages" to "messages",
        "memories" to "memories",
        "stories" to "stories",
        "places" to "places",
        "locations" to "locations",
        "checkins" to "checkins",
        "trips" to "trips",
        "trip_places" to "trips[].places",
        "pinned_status" to "pinnedStatus",
        "countdowns" to "countdowns",
        "cycle_days" to "cycleDays",
        "cycle_meta" to "cycleMeta",
        // L-1: exported since the fix pass.
        "inbox" to "inbox",
        // Documented exclusion (see the class comment above).
        "outbox" to "[excluded: O-3 dead table]",
        // v6 phase 1 (docs/design/A_SCHEMA_DOMAIN.md §4.1): thirteen new top-level keys; the
        // nested ones live under a parent block, exactly like `trips[].places`.
        "recipes" to "recipes",
        "meal_plans" to "mealPlan",
        "gifts" to "gifts",
        "watch_parties" to "watchParty",
        "watch_events" to "watchParty[].events",
        "focus_sessions" to "focus.sessions",
        // A §4.1 shapes the block as {config, sessions}; §4.5 calls the member "meta" — the
        // export shape (§4.1) wins because it is what a reader of the file consumes.
        "focus_meta" to "focus.config",
        "pet_state" to "pet.state",
        "pet_events" to "pet.events",
        "journeys" to "journeys",
        "journey_steps" to "journeys[].steps",
        "affirmations" to "affirmations",
        "albums" to "albums",
        "album_items" to "albums[].items",
        "capsules" to "capsules",
        "songs" to "songs",
        "postcards" to "postcards",
        "lock_screen_meta" to "lockScreen",
    )

    private val v3Tables = listOf(
        "trips",
        "trip_places",
        "pinned_status",
        "countdowns",
        "cycle_days",
        "cycle_meta",
    )

    /** The eighteen v6 phase-1 tables (A §1.3); each must be in TABLES, exported and wiped. */
    private val phase1Tables = listOf(
        "recipes", "meal_plans", "gifts", "watch_parties", "watch_events",
        "focus_sessions", "focus_meta", "pet_state", "pet_events",
        "journeys", "journey_steps", "affirmations",
        "albums", "album_items", "capsules", "songs", "postcards", "lock_screen_meta",
    )

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(path: String): String = mainFile("java/com/pairspace/app/$path").readText()

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    // ------------------------------------------------------------------------- Db.kt

    private fun dbSource(): String = source("data/Db.kt")

    private fun tables(): List<String> {
        val match = Regex("""val TABLES = listOf\(([\s\S]*?)\)""").find(dbSource())
            ?: error("AppDb.TABLES list not found in data/Db.kt")
        return Regex("\"([a-z_]+)\"").findAll(match.groupValues[1])
            .map { it.groupValues[1] }
            .toList()
    }

    @Test
    fun `database version is six`() {
        val version = Regex("""const val VERSION = (\d+)""").find(dbSource())
            ?: error("AppDb.VERSION not found")
        assertEquals(
            "v3 = cycle tables, v4 = cycle_meta.period_end, v5 = users.avatar_uri, " +
                "v6 = the eighteen phase-1 roadmap tables; the schema must be upgraded in place, " +
                "never downgraded",
            6,
            version.groupValues[1].toInt(),
        )
    }

    @Test
    fun `table list is pinned exactly`() {
        val tables = tables()
        assertEquals("TABLES must not contain duplicates: $tables", tables.size, tables.toSet().size)
        assertEquals(
            "table inventory drifted: ${tables.sorted()}",
            tableExportKeys.keys.sorted(),
            tables.sorted(),
        )
        assertEquals("v6 adds eighteen tables to the sixteen v3 tables", 34, tables.size)
    }

    @Test
    fun `wipe deletes exactly the pinned table list`() {
        val wipe = Regex("""fun wipe\(\) \{([\s\S]*?)\n    \}""").find(dbSource())
            ?: error("AppDb.wipe() not found")
        assertTrue(
            "wipe must iterate AppDb.TABLES so no table is orphaned",
            normalized(wipe.groupValues[1]).contains("TABLES.forEach { execSQL(\"DELETE FROM \$it\") }"),
        )
        assertTrue(
            "wipe must enable secure_delete before deleting rows",
            normalized(wipe.groupValues[1]).contains("PRAGMA secure_delete=ON"),
        )
    }

    @Test
    fun `all six v3 tables are in the wipe list`() {
        val tables = tables().toSet()
        for (table in v3Tables) {
            assertTrue("v3 table '$table' is missing from AppDb.TABLES (wipe would orphan it)", table in tables)
        }
    }

    @Test
    fun `all eighteen phase 1 tables are in the wipe list`() {
        val tables = tables().toSet()
        assertEquals("phase 1 pins eighteen new tables", 18, phase1Tables.size)
        assertEquals("the phase-1 list must not have duplicates", 18, phase1Tables.toSet().size)
        for (table in phase1Tables) {
            assertTrue(
                "phase-1 table '$table' is missing from AppDb.TABLES (wipe would orphan it)",
                table in tables,
            )
        }
    }

    // --------------------------------------------------------------- Repositories.kt

    private fun repositoriesSource(): String = source("data/Repositories.kt")

    /** Top-level `root.put("<key>", ...)` blocks of `exportData()`, key -> block source. */
    private fun exportBlocks(): Map<String, String> {
        val export = repositoriesSource()
        val start = export.indexOf("fun exportData()")
        assertTrue("Repositories.exportData() not found", start >= 0)
        val body = export.substring(start)
        val blocks = mutableMapOf<String, String>()
        for (chunk in body.split("root.put(").drop(1)) {
            val key = Regex("^\\s*\"([^\"]+)").find(chunk)?.groupValues?.get(1) ?: continue
            blocks[key] = chunk
        }
        return blocks
    }

    @Test
    fun `export top level keys are pinned exactly`() {
        val expected = setOf(
            "app", "format", "exportedAt", "unencrypted",
            "user", "couple", "messages", "memories", "stories", "places", "locations", "checkins",
            "cycleShared", "cycleMeta", "cycleDays", "trips", "pinnedStatus", "countdowns", "inbox",
            // Beta modules: money, chores, lists, decks, love languages, game night.
            "beta",
            // v6 phase 1: recipes/meal plan, gift vault, watch party, co-working, pet,
            // journeys/affirmations, albums, capsules, song of the day, postcards, lock screen.
            "recipes", "mealPlan", "gifts", "watchParty", "focus", "pet", "journeys",
            "affirmations", "albums", "capsules", "songs", "postcards", "lockScreen",
            // v1.1: the doodle canvas metadata (paths only; the bytes stay in filesDir/doodles).
            "doodles",
        )
        val actual = exportBlocks().keys
        assertEquals("export key inventory drifted: ${actual.sorted()}", expected.sorted(), actual.sorted())
        assertEquals("v1.1 export must declare 34 top-level keys", 34, actual.size)
    }

    @Test
    fun `every table maps to an export key`() {
        val blocks = exportBlocks()
        for ((table, key) in tableExportKeys) {
            if (key.startsWith("[")) continue // documented exclusion
            if (key.contains("[].")) {
                // Nested child rows live under a parent block, like `trips[].places`.
                val parent = key.substringBefore("[")
                val nested = key.substringAfter("[].")
                assertTrue(
                    "table '$table' must be exported under parent key '$parent'; keys=${blocks.keys.sorted()}",
                    parent in blocks,
                )
                assertTrue(
                    "the '$parent' block must carry the nested '$nested' array (table '$table')",
                    normalized(blocks.getValue(parent)).contains("\"$nested\""),
                )
                continue
            }
            if (key.contains('.')) {
                // A sub-object of a top-level block, e.g. `focus.sessions` or `pet.state`.
                val parent = key.substringBefore('.')
                val nested = key.substringAfter('.')
                assertTrue(
                    "table '$table' must be exported under parent key '$parent'; keys=${blocks.keys.sorted()}",
                    parent in blocks,
                )
                assertTrue(
                    "the '$parent' block must carry the nested '$nested' member (table '$table')",
                    normalized(blocks.getValue(parent)).contains("\"$nested\""),
                )
                continue
            }
            assertTrue(
                "table '$table' must be exported as key '$key'; keys=${blocks.keys.sorted()}",
                key in blocks,
            )
        }
    }

    @Test
    fun `beta module store is exported as one top-level object`() {
        val block = exportBlocks()["beta"]
            ?: error("exportData() lost the beta key; keys=${exportBlocks().keys.sorted()}")
        assertTrue(
            "the export must attach App.betaExportJson() (whole module store): $block",
            normalized(block).contains("App.instance.betaExportJson()"),
        )
        assertTrue(
            "a damaged beta preference must degrade to {} instead of aborting the export: $block",
            normalized(block).contains("runCatching"),
        )
        val store = normalized(source("features/beta/BetaStore.kt"))
        assertTrue(
            "the beta store owns exactly one preferences file, pairspace_beta",
            store.contains("const val PREFS_NAME = \"pairspace_beta\""),
        )
        assertTrue(
            "exportAll() must serialise every module for that top-level object",
            store.contains("fun exportAll(): JSONObject"),
        )
    }

    @Test
    fun `wipe clears the beta module preferences`() {
        val body = appWipeBody()
        assertTrue("delete-all must clear the beta preferences: $body", body.contains("beta.clearAll()"))
        val store = normalized(source("features/beta/BetaStore.kt"))
        assertTrue(
            "BetaStore.clearAll() must empty the whole pairspace_beta file",
            store.contains("fun clearAll() { prefs.edit().clear().apply() }"),
        )
    }

    @Test
    fun `inbox is exported and outbox is the only documented exclusion`() {
        val tables = tables().toSet()
        val blocks = exportBlocks()
        assertTrue("inbox table must exist (wiped)", "inbox" in tables)
        assertTrue("L-1: inbox must now be exported", "inbox" in blocks)
        assertTrue("outbox table must exist (wiped)", "outbox" in tables)
        assertFalse("audit O-3: outbox is a dead table; update this pin when dropped", "outbox" in blocks)
    }

    @Test
    fun `locations export carries the v3 activity label`() {
        val block = exportBlocks().getValue("locations")
        assertTrue(
            "L-1: the locations export must include the guarded activity column",
            block.contains("\"activity\""),
        )
        assertTrue(
            "the activity values must come from LocationDao.activitiesById()",
            hasActivityLookup(),
        )
    }

    private fun hasActivityLookup(): Boolean =
        normalized(repositoriesSource()).contains("locations.activitiesById(")

    @Test
    fun `export is the documented unencrypted v1 format`() {
        val blocks = exportBlocks()
        assertTrue(
            "format id must stay pairspace.export.v1 (additive v3 keys), was " +
                normalized(blocks.getValue("format")),
            normalized(blocks.getValue("format"))
                .startsWith("\"format\", \"pairspace.export.v1\""),
        )
        assertTrue(
            "the export must keep the unencrypted warning flag",
            normalized(blocks.getValue("unencrypted")).startsWith("\"unencrypted\", true"),
        )
        assertTrue(
            "cycleShared must be false: the export is user-initiated, not a partner share",
            normalized(blocks.getValue("cycleShared")).startsWith("\"cycleShared\", false"),
        )
    }

    @Test
    fun `cycle export carries meta and days`() {
        val blocks = exportBlocks()
        val meta = normalized(blocks.getValue("cycleMeta"))
        // v4: `periodEnd` is part of the user's logged cycle state (cycle_meta.period_end).
        for (field in listOf("lastStart", "cycleLength", "periodLength", "sharingPaused", "periodEnd")) {
            assertTrue("cycleMeta must export '$field'", meta.contains("\"$field\""))
        }
        val days = normalized(blocks.getValue("cycleDays"))
        for (field in listOf("date", "flow", "symptoms", "notes")) {
            assertTrue("cycleDays must export '$field'", days.contains("\"$field\""))
        }
    }

    @Test
    fun `memories export the v3 milestone`() {
        val block = normalized(exportBlocks().getValue("memories"))
        assertTrue("v3 adds a journal milestone per memory", block.contains("\"milestone\""))
    }

    @Test
    fun `delete all local data clears rows and preferences`() {
        val export = repositoriesSource()
        val start = export.indexOf("fun deleteAllLocalData()")
        assertTrue("Repositories.deleteAllLocalData() not found", start >= 0)
        val body = normalized(export.substring(start))
        assertTrue("the wipe must empty the database tables", body.contains("db.wipe()"))
        assertTrue("the wipe must clear every preference", body.contains("settings.clearAll()"))
        // Preferences are cleared even when the database step fails.
        val wipeCall = body.indexOf("db.wipe()")
        val clearCall = body.indexOf("settings.clearAll()")
        assertTrue("settings must be cleared after the guarded db.wipe()", clearCall > wipeCall)
    }

    // --------------------------------------------------------------------------- App.kt

    private fun appWipeBody(): String {
        val app = source("App.kt")
        val start = app.indexOf("fun wipeAllData()")
        assertTrue("App.wipeAllData() not found", start >= 0)
        val end = app.indexOf("companion object", start)
        assertTrue("App.wipeAllData() body boundary not found", end > start)
        return normalized(app.substring(start, end))
    }

    @Test
    fun `wipe deletes every media and cache directory`() {
        val body = appWipeBody()
        // Media/photos and the diagnostics log live under filesDir/store.
        assertTrue(
            "the wipe must delete filesDir/store recursively (photos + diagnostics)",
            body.contains("File(filesDir, \"store\").deleteRecursively()"),
        )
        assertTrue(
            "the wipe must delete the filesDir diagnostics log",
            body.contains("File(filesDir, \"diagnostics.log\").delete()"),
        )
        assertTrue(
            "the wipe must delete the tile cache under filesDir",
            body.contains("File(filesDir, \"tiles\").deleteRecursively()"),
        )
        assertTrue(
            "the wipe must delete the tile cache under cacheDir",
            body.contains("File(cacheDir, \"tiles\").deleteRecursively()"),
        )
        assertTrue(
            "the wipe must delete every remaining cacheDir entry",
            body.contains("cacheDir.listFiles()?.forEach { it.deleteRecursively() }"),
        )
        // v6 phase 1: the three new app-private media directories (A §4.2).
        for (dir in listOf("albums", "capsules", "postcards", "doodles")) {
            assertTrue(
                "the wipe must delete filesDir/$dir recursively (MediaKind.$dir export paths)",
                body.contains("File(filesDir, \"$dir\").deleteRecursively()"),
            )
        }
    }

    @Test
    fun `wipe removes database files keystore keys and the app lock`() {
        val body = appWipeBody()
        assertTrue("the wipe must delete the SQLite file", body.contains("db.deleteDatabaseFiles()"))
        assertTrue("the wipe must delete the token/field Keystore keys", body.contains("TokenCipher.deleteKeys()"))
        assertTrue("v3: the wipe must reset the app lock", body.contains("AppLock.reset()"))
    }

    @Test
    fun `wipe cancels alarms and refreshes both widgets`() {
        val body = appWipeBody()
        assertTrue(
            "v3 / audit O-1: the wipe must cancel the check-in reminder alarm",
            body.contains("CheckInReminders.cancel(this)"),
        )
        assertTrue(
            "v3: the wipe must refresh both widget providers so the home screen drops the data",
            body.contains("WidgetRefresh.requestAll(this)"),
        )
    }

    @Test
    fun `app lock reset deletes its keystore alias`() {
        val lock = normalized(source("features/security/AppLock.kt"))
        assertTrue(
            "the app lock owns a dedicated Keystore alias",
            lock.contains("private const val KEY_ALIAS = \"pairspace.applock.v1\""),
        )
        assertTrue("reset() must delete the Keystore alias", lock.contains("fun reset() { deleteKeyAlias()"))
        assertTrue(
            "deleteKeyAlias() must call KeyStore.deleteEntry",
            lock.contains("keyStore.deleteEntry(KEY_ALIAS)"),
        )
    }

    @Test
    fun `preferences live in one file that clearAll empties`() {
        val settings = normalized(source("data/SettingsStore.kt"))
        val prefsFiles = Regex("getSharedPreferences\\(\"([^\"]+)\"").findAll(settings)
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("all preferences must live in one prefs file", setOf("pairspace_settings"), prefsFiles)
        assertTrue("clearAll() must clear the whole prefs file", settings.contains("fun clearAll() { prefs.edit().clear().apply() }"))
    }

    @Test
    fun `canvas store and backup staging are exported and wiped`() {
        val doodles = exportBlocks()["doodles"]
            ?: error("exportData() lost the top-level doodles key; keys=${exportBlocks().keys.sorted()}")
        assertTrue(
            "the doodles export must attach App.instance.canvasExportArray(): $doodles",
            normalized(doodles).contains("App.instance.canvasExportArray()"),
        )
        assertTrue("the canvas export must be guarded: $doodles", normalized(doodles).contains("runCatching"))
        val body = appWipeBody()
        assertTrue("delete-all must clear the canvas preferences: $body", body.contains("canvas.clearAll()"))
        assertTrue(
            "delete-all must remove the doodle media directory: $body",
            body.contains("File(filesDir, \"doodles\").deleteRecursively()"),
        )
        assertTrue(
            "delete-all must remove the restore staging/marker tree: $body",
            body.contains("File(filesDir, \"backup\").deleteRecursively()"),
        )
        assertTrue(
            "delete-all must remove the export share scratch: $body",
            body.contains("File(cacheDir, \"backup\").deleteRecursively()"),
        )
        assertTrue("delete-all must cancel an in-flight backup: $body", body.contains("BackupController.cancel(this)"))
        assertTrue(
            "delete-all must clear an in-flight restore marker: $body",
            body.contains("RestoreGuard.cancelInProgress(this)"),
        )
        val store = normalized(source("features/doodle/DoodleStore.kt"))
        assertTrue("the canvas store owns one preferences file", store.contains("const val PREFS_NAME = \"pairspace_canvas\""))
        assertTrue("the canvas store can be wiped", store.contains("fun clearAll()"))
        val app = normalized(source("App.kt"))
        assertTrue("a restore swap is recovered on the next start", app.contains("RestoreGuard.recover(this)"))
    }
}
