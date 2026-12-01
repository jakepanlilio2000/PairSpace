// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.backup

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.io.File

/**
 * Encrypted backup screen (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.11).
 *
 * "Create": SAF `ACTION_CREATE_DOCUMENT` streams the sealed archive in place. "Save & share":
 * the ciphertext archive is written to `cacheDir/backup`, published through a pending
 * `MediaStore.Downloads` row and sent with `ACTION_SEND`; the row and file are deleted as soon as
 * the chooser returns. "Restore": SAF `ACTION_OPEN_DOCUMENT` streams the archive straight into the
 * restore pipeline (stage → verify → atomic swap). Everything expensive runs on `App.io`.
 */
class BackupActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var status: android.widget.TextView
    private var busy = false

    private var pendingShareUri: Uri? = null
    private var pendingShareFile: File? = null
    private var lastStatus: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        lastStatus = savedInstanceState?.getString(KEY_STATUS).orEmpty()

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar("Encrypted backup") { finish() })
        }
        page.addView(ui.display("A backup only you can open"))
        page.addView(ui.space(8))
        page.addView(
            ui.body(
                "The file is encrypted with a passphrase that is never stored. Keep the passphrase " +
                    "somewhere safe: without it the backup cannot be restored, by us or by anyone.",
            ),
        )
        page.addView(ui.space(14))

        val warning = Colorful.run { ui.tintedCard(palette.accent4, 14) }
        warning.addView(ui.label("Before you start"))
        warning.addView(ui.space(6))
        warning.addView(
            ui.text(
                "Restoring replaces this phone's data with the backup. If this phone cannot read " +
                    "some encrypted values, the backup stops instead of saving holes.",
                13f,
                palette.inkSoft,
            ),
        )
        page.addView(warning)
        page.addView(ui.space(14))

        page.addView(ui.primaryButton("Create encrypted backup") { startCreate(share = false) })
        page.addView(ui.secondaryButton("Save & share") { startCreate(share = true) })
        page.addView(ui.secondaryButton("Restore from backup") { startRestore() })

        status = ui.text(lastStatus, 13f, palette.inkSoft).apply { setPadding(0, ui.dp(14), 0, 0) }
        page.addView(status)
        page.addView(ui.space(12))
        page.addView(
            ui.text(
                "Nothing is uploaded: the archive is written where you chose it. Delete-all removes " +
                    "the staging copies this screen creates; the file you saved is yours to delete.",
                11f,
                palette.inkFaint,
            ),
        )
        setContentView(ui.scroll(page))

        if (intent?.getStringExtra(EXTRA_MODE) == MODE_RESTORE) startRestore()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STATUS, lastStatus)
    }

    // ------------------------------------------------------------------ create

    private fun startCreate(share: Boolean) {
        if (busy) return
        askPassphrase(confirm = true) { passphrase ->
            if (share) shareCreated(passphrase) else launchCreateDocument(passphrase)
        }
    }

    private fun launchCreateDocument(passphrase: String) {
        pendingPassphrase = passphrase
        runCatching { startActivityForResult(BackupDocuments.createDocumentIntent(), RC_CREATE) }
            .onFailure { ui.toast("No app on this phone can save a file.") }
    }

    private fun shareCreated(passphrase: String) {
        setBusy(true, "Encrypting…")
        val pass = passphrase.toCharArray()
        runIo {
            var file: File? = null
            val result = runCatching {
                file = BackupDocuments.shareFile(this)
                file!!.outputStream().use { output ->
                    BackupController.create(this, pass, output) { message -> runOnUi { updateStatus(message) } }
                }
            }.getOrElse { com.pairspace.app.core.Outcome.Err("io_error", "Could not create the backup.") }
            val fileRef = file
            runOnUi {
                setBusy(false, "")
                when (result) {
                    is com.pairspace.app.core.Outcome.Err -> {
                        fileRef?.delete()
                        ui.toast("Could not create the backup.")
                    }
                    is com.pairspace.app.core.Outcome.Ok -> {
                        val uri = BackupDocuments.publishToDownloads(this, fileRef!!)
                        if (uri == null) {
                            fileRef.delete()
                            ui.toast("Could not prepare the share file.")
                        } else {
                            pendingShareUri = uri
                            pendingShareFile = fileRef
                            runCatching {
                                startActivityForResult(
                                    Intent.createChooser(BackupDocuments.shareIntent(uri), "Share backup"),
                                    RC_SHARE,
                                )
                            }.onFailure {
                                BackupDocuments.deleteShared(this, uri, fileRef)
                                ui.toast("No app on this phone can share files.")
                            }
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ restore

    private fun startRestore() {
        if (busy) return
        askPassphrase(confirm = false) { passphrase ->
            pendingPassphrase = passphrase
            runCatching { startActivityForResult(BackupDocuments.openDocumentIntent(), RC_OPEN) }
                .onFailure { ui.toast("No app on this phone can open a file.") }
        }
    }

    // ------------------------------------------------------------ passphrase

    private var pendingPassphrase: String = ""

    private fun askPassphrase(confirm: Boolean, onPassphrase: (String) -> Unit) {
        val first = ui.input("Passphrase", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val second = ui.input("Repeat passphrase", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
            addView(first)
            if (confirm) addView(second)
        }
        ui.confirmWithView(
            title = if (confirm) "Choose a passphrase" else "Enter the passphrase",
            content = container,
            positive = if (confirm) "Continue" else "Restore",
            onConfirm = {
                val value = first.text?.toString().orEmpty()
                if (confirm && value != second.text?.toString()) {
                    ui.toast("The two passphrases do not match.")
                } else {
                    onPassphrase(value)
                }
            },
            validate = {
                if (!confirm) {
                    valueOk(value = first.text?.toString().orEmpty())
                } else {
                    val check = com.pairspace.app.domain.backup.BackupPolicy.validate(first.text?.toString()?.toCharArray() ?: CharArray(0))
                    when (check) {
                        is com.pairspace.app.core.Outcome.Err -> {
                            ui.toast(check.message)
                            false
                        }
                        is com.pairspace.app.core.Outcome.Ok -> true
                    }
                }
            },
        )
    }

    private fun valueOk(value: String): Boolean {
        if (value.isBlank()) {
            ui.toast("Enter the backup passphrase.")
            return false
        }
        return true
    }

    // -------------------------------------------------------- activity results

    @Deprecated("Framework result callback; no AndroidX ActivityResult API is available.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            RC_CREATE -> {
                if (resultCode != RESULT_OK || data?.data == null) {
                    pendingPassphrase = ""
                    return
                }
                val uri = data.data!!
                val pass = pendingPassphrase.toCharArray()
                pendingPassphrase = ""
                setBusy(true, "Encrypting…")
                runIo {
                    val result = runCatching {
                        contentResolver.openOutputStream(uri)?.use { output ->
                            BackupController.create(this, pass, output) { message -> runOnUi { updateStatus(message) } }
                        } ?: com.pairspace.app.core.Outcome.Err("io_error", "Could not open the chosen file.")
                    }.getOrElse { com.pairspace.app.core.Outcome.Err("io_error", "Could not write the backup.") }
                    runOnUi {
                        setBusy(false, "")
                        when (result) {
                            is com.pairspace.app.core.Outcome.Ok ->
                                ui.toast("Backup created. Keep the passphrase safe.")
                            is com.pairspace.app.core.Outcome.Err ->
                                ui.toast("The backup did not finish: ${result.code}")
                        }
                    }
                }
            }
            RC_OPEN -> {
                if (resultCode != RESULT_OK || data?.data == null) {
                    pendingPassphrase = ""
                    return
                }
                val uri = data.data!!
                val pass = pendingPassphrase.toCharArray()
                pendingPassphrase = ""
                setBusy(true, "Reading the archive…")
                runIo {
                    val result = runCatching {
                        contentResolver.openInputStream(uri)?.use { input ->
                            RestoreController.restore(this, input, pass) { message -> runOnUi { updateStatus(message) } }
                        } ?: com.pairspace.app.core.Outcome.Err("io_error", "Could not read the chosen file.")
                    }.getOrElse { com.pairspace.app.core.Outcome.Err("restore_failed", "The restore did not finish.") }
                    runOnUi {
                        setBusy(false, "")
                        when (result) {
                            is com.pairspace.app.core.Outcome.Ok -> {
                                ui.toast("Restored. Your data is back on this phone.")
                                com.pairspace.app.features.system.WidgetRefresh.requestAll(this)
                            }
                            is com.pairspace.app.core.Outcome.Err -> {
                                updateStatus(RestoreCopy.message(result.code))
                                ui.toast(RestoreCopy.message(result.code))
                            }
                        }
                    }
                }
            }
            RC_SHARE -> {
                BackupDocuments.deleteShared(this, pendingShareUri, pendingShareFile)
                pendingShareUri = null
                pendingShareFile = null
            }
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun setBusy(value: Boolean, message: String) {
        busy = value
        updateStatus(message)
    }

    private fun updateStatus(message: String) {
        if (message.isNotBlank()) lastStatus = message
        if (::status.isInitialized) {
            status.text = lastStatus
            status.visibility = if (lastStatus.isBlank()) View.GONE else View.VISIBLE
        }
    }

    override fun onDestroy() {
        BackupDocuments.deleteShared(this, pendingShareUri, pendingShareFile)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val MODE_RESTORE = "restore"
        private const val KEY_STATUS = "backup_status"
        private const val RC_CREATE = 7_402
        private const val RC_OPEN = 7_403
        private const val RC_SHARE = 7_404
    }
}

/** Stable copy for the restore failure codes (never raw exception text). */
object RestoreCopy {
    fun message(code: String): String = when (code) {
        "wrong_passphrase_or_damaged" -> "Wrong passphrase, or the file was damaged."
        "unsupported_version", "unsupported_kdf", "unsupported_cipher" ->
            "This backup was made by a version of the app that cannot be read here."
        "backup_too_new" -> "This backup comes from a newer version of the app."
        "field_key_lost" -> "This phone cannot read some encrypted values, so nothing was replaced."
        "unsupported_envelope" -> "This file was not made by PairSpace, so nothing was replaced."
        "low_storage" -> "There is not enough free space to restore this backup."
        "backup_busy" -> "Another backup or restore is already running."
        "restore_failed", "restore_rolled_back" -> "The restore did not finish; your previous data is intact."
        "truncated", "trailing_data", "bad_header", "bad_chunk", "auth_failed", "chunk_out_of_order" ->
            "This backup file is incomplete or damaged."
        else -> "The restore did not finish; your previous data is intact."
    }
}
