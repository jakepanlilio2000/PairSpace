// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Gap-2 data-lifecycle contract after the cycle/reminder/widget batch (v4 schema, v5 avatar
 * column). Complements [ExportDeleteContractTest] with the *new* keys and alarm hooks instead of
 * re-pinning the whole export:
 *
 * - the export must carry the logged `periodEnd` (v4) next to the cycle meta/days it already had,
 *   and the v5 `users.avatarUri`/`avatarHue` avatar state (the cropped profile photo);
 * - `App.wipeAllData()` must cancel **both** daily alarms (check-in and cycle), drop the
 *   notification shade and refresh the widgets — a wiped install can never be reminded of data it
 *   no longer has;
 * - the table inventory stays pinned at thirty-four (v6 phase 1) and still contains every cycle
 *   table;
 * - the boot receiver re-arms both daily reminders (otherwise the first reboot silently disables
 *   the feature).
 *
 * Static/file-reading test: no Android runtime, no Android imports.
 */
class ExportDeleteGapTest {

    /** Tables the cycle feature owns; both must be wiped and exported. */
    private val cycleTables = listOf("cycle_days", "cycle_meta")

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

    private fun dbSource(): String = normalized(source("data/Db.kt"))

    private fun repositoriesSource(): String = normalized(source("data/Repositories.kt"))

    private fun appSource(): String = normalized(source("App.kt"))

    private fun bootReceiverSource(): String = normalized(source("features/system/BootReceiver.kt"))

    /** Top-level `root.put("<key>", ...)` blocks of `exportData()`, key -> block source. */
    private fun exportBlocks(): Map<String, String> {
        val export = repositoriesSource()
        val start = export.indexOf("fun exportData()")
        assertTrue("Repositories.exportData() not found", start >= 0)
        val blocks = mutableMapOf<String, String>()
        for (chunk in export.substring(start).split("root.put(").drop(1)) {
            val key = Regex("^\\s*\"([^\"]+)").find(chunk)?.groupValues?.get(1) ?: continue
            blocks[key] = chunk
        }
        return blocks
    }

    /** Body of a function, up to the next top-level `fun ` at the same level. */
    private fun functionBody(source: String, signature: String, boundary: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val end = source.indexOf(boundary, start)
        assertTrue("body boundary '$boundary' not found after $signature", end > start)
        return source.substring(start, end)
    }

    private fun tables(): List<String> {
        val match = Regex("""val TABLES = listOf\(([\s\S]*?)\)""").find(dbSource())
            ?: error("AppDb.TABLES list not found in data/Db.kt")
        return Regex("\"([a-z_]+)\"").findAll(match.groupValues[1])
            .map { it.groupValues[1] }
            .toList()
    }

    // ------------------------------------------------------------------------ export

    @Test
    fun `cycle meta export carries the logged period end`() {
        val meta = exportBlocks()["cycleMeta"]
            ?: error("exportData() lost the cycleMeta key; keys=${exportBlocks().keys.sorted()}")
        for (field in listOf("lastStart", "cycleLength", "periodLength", "sharingPaused", "periodEnd")) {
            assertTrue("v4 cycleMeta must export '$field': $meta", meta.contains("\"$field\""))
        }
        assertTrue(
            "the period end is optional: it must be exported as an explicit JSON null when absent",
            meta.contains("meta.periodEnd?.toString() ?: JSONObject.NULL"),
        )
    }

    @Test
    fun `cycle day export still carries every user field`() {
        val days = exportBlocks()["cycleDays"]
            ?: error("exportData() lost the cycleDays key")
        for (field in listOf("date", "flow", "symptoms", "notes")) {
            assertTrue("cycleDays must export '$field': $days", days.contains("\"$field\""))
        }
    }

    @Test
    fun `user export carries the v5 avatar state`() {
        val user = exportBlocks()["user"]
            ?: error("exportData() lost the user key")
        assertTrue(
            "v5 adds users.avatar_uri; the user export must carry 'avatarUri': $user",
            user.contains("\"avatarUri\""),
        )
        assertTrue(
            "the avatar hue is part of the same state and must not regress: $user",
            user.contains("\"avatarHue\""),
        )
        assertTrue(
            "an absent avatar path is exported as an explicit JSON null",
            user.contains("u.avatarUri ?: JSONObject.NULL"),
        )
    }

    @Test
    fun `beta modules are exported whole and wiped with the rest`() {
        val beta = exportBlocks()["beta"]
            ?: error("exportData() lost the beta key; keys=${exportBlocks().keys.sorted()}")
        assertTrue(
            "the beta modules export must come from App.betaExportJson(): $beta",
            beta.contains("App.instance.betaExportJson()"),
        )
        assertTrue(
            "the beta export must be guarded so it can never abort the user export: $beta",
            beta.contains("runCatching"),
        )
        val wipe = functionBody(appSource(), "fun wipeAllData()", "companion object")
        assertTrue(
            "a wiped install must not keep beta money/chore/deck records: $wipe",
            wipe.contains("beta.clearAll()"),
        )
    }

    // -------------------------------------------------------------------------- wipe

    @Test
    fun `wipe cancels the check in and the cycle alarm`() {
        val body = functionBody(appSource(), "fun wipeAllData()", "companion object")
        assertTrue(
            "a wiped install must not keep the check-in alarm: $body",
            body.contains("CheckInReminders.cancel(this)"),
        )
        assertTrue(
            "a wiped install must not keep the cycle/period alarm: $body",
            body.contains("CycleReminders.cancel(this)"),
        )
        val cycleCancel = body.indexOf("CycleReminders.cancel(this)")
        val refresh = body.indexOf("WidgetRefresh.requestAll(this)")
        assertTrue(
            "the widget refresh must run after the alarms are cancelled so the home screen drops the data",
            refresh > cycleCancel,
        )
    }

    @Test
    fun `wipe drops the notification shade before deleting rows`() {
        val body = functionBody(appSource(), "fun wipeAllData()", "companion object")
        val cancelAll = body.indexOf("NotificationManager).cancelAll()")
        val wipeRows = body.indexOf("repos.deleteAllLocalData()")
        assertTrue("the wipe must cancel every posted notification: $body", cancelAll >= 0)
        assertTrue("the database wipe must still run: $body", wipeRows >= 0)
        assertTrue(
            "the notification shade is cleared first, before the data it referred to is deleted",
            cancelAll < wipeRows,
        )
    }

    @Test
    fun `tables list is pinned at thirty four and keeps both cycle tables`() {
        val tables = tables()
        assertEquals("TABLES must not contain duplicates: $tables", tables.size, tables.toSet().size)
        assertEquals(
            "the v6 table inventory must not drift: ${tables.sorted()}",
            34,
            tables.size,
        )
        for (table in cycleTables) {
            assertTrue("cycle table '$table' is missing from AppDb.TABLES (wipe would orphan it)", table in tables)
        }
    }

    // ---------------------------------------------------------------------- boot arm

    @Test
    fun `the boot receiver re-arms both daily reminders`() {
        val source = bootReceiverSource()
        assertTrue(
            "a reboot must not silently disable the check-in reminder",
            source.contains("CheckInReminders.sync(app)"),
        )
        assertTrue(
            "a reboot must not silently disable the cycle reminder",
            source.contains("CycleReminders.sync(app)"),
        )
        assertFalse(
            "the boot receiver must stay exported=false (manifest contract) but still re-arm both alarms",
            source.contains("exported=true"),
        )
    }
}


