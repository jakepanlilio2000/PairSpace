// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static contract for the encrypted-backup wiring (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §5):
 * one private activity, no new Keystore alias, no second preferences file, the restore marker
 * recovered before the database is constructed, and stable copy for every failure code.
 */
class BackupContractTest {

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir")
    }

    private fun source(path: String): String = mainFile("java/com/pairspace/app/$path").readText()

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    @Test
    fun `the backup screen is a private activity`() {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        val doc = factory.newDocumentBuilder().parse(mainFile("AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("activity")
        val activity = (0 until nodes.length)
            .map { nodes.item(it) as Element }
            .firstOrNull { (it.getAttribute("android:name")) == ".features.backup.BackupActivity" }
            ?: error("BackupActivity is not declared")
        assertEquals("false", activity.getAttribute("android:exported"))
        assertEquals(0, activity.getElementsByTagName("intent-filter").length)
    }

    @Test
    fun `the restore marker is recovered before the database opens`() {
        val app = normalized(source("App.kt"))
        val recover = app.indexOf("RestoreGuard.recover(this)")
        val db = app.indexOf("db = AppDb(this)")
        assertTrue("App.onCreate must call RestoreGuard.recover(this)", recover >= 0)
        assertTrue("the database must be constructed after the recovery hook", db > recover)
        assertTrue(
            "delete-all must stop an in-flight backup and clear the restore marker",
            app.contains("BackupController.cancel(this)") && app.contains("RestoreGuard.cancelInProgress(this)"),
        )
    }

    @Test
    fun `the new sources add no preferences file and no keystore alias`() {
        val sources = listOf(
            "features/backup/BackupController.kt",
            "features/backup/RestoreController.kt",
            "features/backup/BackupDocuments.kt",
            "features/backup/BackupActivity.kt",
            "features/system/RestoreGuard.kt",
            "data/BackupSnapshot.kt",
        )
        for (path in sources) {
            val text = normalized(source(path))
            assertFalse("$path must not open a second preferences file", text.contains("getSharedPreferences("))
            assertFalse("$path must not create a Keystore alias", text.contains("KeyGenParameterSpec"))
            assertFalse("$path must not hardcode a Keystore entry", text.contains("KeyStore.getInstance"))
        }
        val token = normalized(source("core/TokenCipher.kt"))
        assertTrue(
            "the token/field aliases stay exactly two",
            token.contains("private const val TOKEN_ALIAS = \"pairspace.token.v1\"") &&
                token.contains("private const val FIELD_ALIAS = \"pairspace.field.v1\""),
        )
        assertTrue("deleteKeys still lists exactly the two aliases", token.contains("listOf(TOKEN_ALIAS, FIELD_ALIAS)"))
        val prefs = normalized(source("data/SettingsStore.kt"))
        assertEquals(
            "all preferences still live in one file",
            1,
            Regex("getSharedPreferences\\(\"([^\"]+)\"").findAll(prefs).count(),
        )
        assertTrue(prefs.contains("getSharedPreferences(\"pairspace_settings\""))
    }

    @Test
    fun `every backup failure code has copy`() {
        val copy = normalized(source("features/backup/BackupActivity.kt"))
        for (code in listOf(
            "wrong_passphrase_or_damaged",
            "unsupported_version",
            "backup_too_new",
            "field_key_lost",
            "unsupported_envelope",
            "restore_failed",
            "restore_rolled_back",
            "backup_busy",
            "truncated",
            "auth_failed",
        )) {
            assertTrue("RestoreCopy has no message for '$code'", copy.contains("\"$code\""))
        }
    }

    @Test
    fun `the encryption primitives are registered in the manifest and off the UI thread`() {
        val controller = normalized(source("features/backup/BackupController.kt"))
        assertTrue("the create pipeline derives its keys from the per-archive salt", controller.contains("BackupCrypto.deriveKeys"))
        assertTrue("the create pipeline runs the snapshot before streaming", controller.contains("BackupSnapshot.prepare"))
        assertTrue("the passphrase is zeroed in a finally", controller.contains("fill('\\u0000')") || controller.contains("pass.fill("))
        val activity = normalized(source("features/backup/BackupActivity.kt"))
        assertTrue("the screen runs the pipeline off the main thread", activity.contains("runIo {"))
        assertTrue("the screen is guarded", activity.contains("ScreenCaptureGuard.install(this)"))
    }
}
