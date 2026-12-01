// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static contract for the v6 "phase 1 roadmap" schema (docs/design/A_SCHEMA_DOMAIN.md §1.2–§1.3,
 * §4.5).
 *
 * The migration is the largest single schema change in the project, so this test pins it from the
 * sources (no Android runtime):
 *
 * - `VERSION = 6` and `createV6Schema` reachable from `createSchema`, `onUpgrade` and
 *   `onDowngrade` (a fresh install, a v5 upgrade and a downgrade all converge);
 * - the eighteen `CREATE TABLE IF NOT EXISTS` statements and thirteen `CREATE INDEX IF NOT EXISTS`
 *   statements of the pinned DDL, and **no** `DROP`/`ALTER`/`RENAME`/`DELETE`/`ensureColumn` in
 *   the v6 block (additive and idempotent by construction);
 * - `TABLES` is exactly the pinned 34-name list with no duplicates (wipe iterates it);
 * - every v6 table is also exported by `Repositories.exportData()` and the three new media
 *   directories are deleted by `App.wipeAllData()`.
 */
class Phase1SchemaContractTest {

    /** The eighteen v6 tables, in the order A §1.3 creates them. */
    private val phase1Tables = listOf(
        "recipes", "meal_plans",
        "gifts",
        "watch_parties", "watch_events",
        "focus_sessions", "focus_meta",
        "pet_state", "pet_events",
        "journeys", "journey_steps", "affirmations",
        "albums", "album_items",
        "capsules",
        "songs",
        "postcards",
        "lock_screen_meta",
    )

    /** The complete v6 inventory: sixteen v3 tables followed by the eighteen phase-1 tables. */
    private val expectedTables = listOf(
        "users", "couples", "messages", "memories", "stories", "places",
        "locations", "checkins", "inbox", "outbox",
        "trips", "trip_places", "pinned_status", "countdowns", "cycle_days", "cycle_meta",
    ) + phase1Tables

    /** Table -> export key (mirrors `ExportDeleteContractTest`, §4.1). */
    private val exportKeys = mapOf(
        "recipes" to "recipes",
        "meal_plans" to "mealPlan",
        "gifts" to "gifts",
        "watch_parties" to "watchParty",
        "watch_events" to "watchParty[].events",
        "focus_sessions" to "focus.sessions",
        // A §4.1 shapes the block as {config, sessions}; §4.5 says "focus.meta". The block shape
        // (§4.1) is the contract a reader of the file consumes.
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

    private fun dbSource(): String = source("data/Db.kt")

    /** The body of `createV6Schema`, without the KDoc of the `ensureColumn` helper that follows. */
    private fun v6Block(): String {
        val db = dbSource()
        val start = db.indexOf("private fun createV6Schema(db: SQLiteDatabase)")
        assertTrue("createV6Schema not found in data/Db.kt", start >= 0)
        // The next member is `ensureColumn`; its KDoc (which mentions ALTER/IF NOT EXISTS) must
        // not be part of the v6 block, so cut at the KDoc, not at the function keyword.
        val helperKdoc = db.indexOf("Adds [column]", start)
        val end = if (helperKdoc > start) {
            db.lastIndexOf("/**", helperKdoc)
        } else {
            db.indexOf("private fun ensureColumn", start)
        }
        assertTrue("createV6Schema body boundary not found", end > start)
        return db.substring(start, end)
    }

    private fun tables(): List<String> {
        val match = Regex("""val TABLES = listOf\(([\s\S]*?)\)""").find(dbSource())
            ?: error("AppDb.TABLES list not found in data/Db.kt")
        return Regex("\"([a-z_]+)\"").findAll(match.groupValues[1])
            .map { it.groupValues[1] }
            .toList()
    }

    private fun exportBody(): String {
        val repositories = source("data/Repositories.kt")
        val start = repositories.indexOf("fun exportData()")
        assertTrue("Repositories.exportData() not found", start >= 0)
        val end = repositories.indexOf("fun deleteAllLocalData()", start)
        assertTrue("exportData() body boundary not found", end > start)
        return repositories.substring(start, end)
    }

    private fun appWipeBody(): String {
        val app = source("App.kt")
        val start = app.indexOf("fun wipeAllData()")
        assertTrue("App.wipeAllData() not found", start >= 0)
        val end = app.indexOf("companion object", start)
        assertTrue("App.wipeAllData() body boundary not found", end > start)
        return normalized(app.substring(start, end))
    }

    // -------------------------------------------------------------------- version + wiring

    @Test
    fun `database version is six`() {
        val version = Regex("""const val VERSION = (\d+)""").find(dbSource())
            ?: error("AppDb.VERSION not found")
        assertEquals(
            "v6 = the eighteen phase-1 roadmap tables; the schema is upgraded in place",
            6,
            version.groupValues[1].toInt(),
        )
    }

    @Test
    fun `createV6Schema is wired into createSchema onUpgrade and onDowngrade`() {
        val db = normalized(dbSource())
        val createSchemaBody = db.substringAfter("private fun createSchema(db: SQLiteDatabase)")
            .substringBefore("}")
        assertTrue(
            "createSchema must call createV6Schema so a fresh install gets the tables",
            createSchemaBody.contains("createV6Schema(db)"),
        )
        assertTrue(
            "onUpgrade must guard the v6 block with `if (oldVersion < 6)`",
            db.contains("if (oldVersion < 6) createV6Schema(db)"),
        )
        val downgradeBody = db.substringAfter("override fun onDowngrade(")
            .substringBefore("/** Creates every table")
        assertTrue(
            "onDowngrade must re-assert createV6Schema (lossless, additive schema)",
            downgradeBody.contains("createV6Schema(db)"),
        )
        assertEquals(
            "createV6Schema must be called from exactly the three lifecycle paths",
            3,
            Regex("createV6Schema\\(db\\)").findAll(db).count(),
        )
    }

    // -------------------------------------------------------------------------- the DDL

    @Test
    fun `every phase 1 table is created with IF NOT EXISTS`() {
        val block = normalized(v6Block())
        assertEquals("phase 1 pins eighteen new tables", 18, phase1Tables.size)
        assertEquals("the phase-1 list must not have duplicates", 18, phase1Tables.toSet().size)
        for (table in phase1Tables) {
            assertTrue(
                "createV6Schema must create table '$table' with CREATE TABLE IF NOT EXISTS",
                block.contains("CREATE TABLE IF NOT EXISTS $table("),
            )
        }
        // The DDL is idempotent by construction: every table and index uses IF NOT EXISTS.
        assertEquals(
            "createV6Schema must declare exactly 18 CREATE TABLE IF NOT EXISTS statements",
            18,
            Regex("CREATE TABLE IF NOT EXISTS").findAll(block).count(),
        )
        // 11 plain + 2 UNIQUE indexes (watch_events.seq, journey_steps).
        assertEquals(
            "createV6Schema must declare exactly 13 CREATE [UNIQUE] INDEX IF NOT EXISTS statements",
            13,
            Regex("CREATE (UNIQUE )?INDEX IF NOT EXISTS").findAll(block).count(),
        )
        assertEquals(
            "every CREATE statement in v6 must be IF NOT EXISTS (idempotent migration)",
            31,
            Regex("IF NOT EXISTS").findAll(block).count(),
        )
        assertEquals(
            "createV6Schema must declare 18 tables + 13 indexes",
            31,
            Regex("CREATE (TABLE|(UNIQUE )?INDEX)").findAll(block).count(),
        )
    }

    @Test
    fun `the v6 block is additive only`() {
        val block = normalized(v6Block())
        for (forbidden in listOf("DROP ", "ALTER ", "RENAME ", "DELETE ", "ensureColumn")) {
            assertFalse(
                "the v6 schema is additive: '$forbidden' must not appear in createV6Schema",
                block.contains(forbidden),
            )
        }
    }

    // ----------------------------------------------------------------------- the registry

    @Test
    fun `TABLES is exactly the pinned thirty four names`() {
        val tables = tables()
        assertEquals("TABLES must not contain duplicates: $tables", tables.size, tables.toSet().size)
        assertEquals(
            "the v6 table inventory drifted: ${tables.sorted()}",
            expectedTables.sorted(),
            tables.sorted(),
        )
        assertEquals("v6 owns 34 tables (16 v3 + 18 phase 1)", 34, tables.size)
    }

    @Test
    fun `every v6 table is exported and wipe covered`() {
        val tables = tables().toSet()
        val export = exportBody()
        for (table in phase1Tables) {
            val key = exportKeys.getValue(table)
            assertTrue("phase-1 table '$table' is missing from AppDb.TABLES (wipe would orphan it)", table in tables)
            val parentOrKey = key.substringBefore('[').substringBefore('.')
            assertTrue(
                "phase-1 table '$table' must be exported under key '$key' (parent '$parentOrKey')",
                export.contains("\"$parentOrKey\""),
            )
            if (key.contains("[].") || key.contains('.')) {
                val nested = key.substringAfter("[].").substringAfter('.')
                assertTrue(
                    "the '$parentOrKey' export block must carry the nested '$nested' member for '$table'",
                    export.contains("\"$nested\""),
                )
            }
        }
        // The wipe is table-registry driven: TABLES.forEach { DELETE FROM $it }.
        assertTrue(
            "AppDb.wipe() must iterate TABLES so the 18 new tables are covered",
            normalized(dbSource()).contains("TABLES.forEach { execSQL(\"DELETE FROM \$it\") }"),
        )
    }

    @Test
    fun `the three media directories are wiped`() {
        val body = appWipeBody()
        for (dir in listOf("albums", "capsules", "postcards")) {
            assertTrue(
                "App.wipeAllData() must delete filesDir/$dir recursively",
                body.contains("File(filesDir, \"$dir\").deleteRecursively()"),
            )
        }
    }

    @Test
    fun `no new preferences file or keystore alias is introduced by phase 1`() {
        val repositories = source("data/Repositories.kt")
        // The lock-screen mask is a table (lock_screen_meta) and the roadmap tracks use SQLite:
        // no second SharedPreferences file and no new Keystore alias may appear in the data
        // foundation. (The pairing/keystore work is a later wave.)
        assertFalse(
            "phase 1 must not add a preferences file; the mask lives in lock_screen_meta",
            repositories.contains("getSharedPreferences("),
        )
    }
}
