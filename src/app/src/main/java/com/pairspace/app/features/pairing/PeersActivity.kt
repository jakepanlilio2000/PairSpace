// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.pairing

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.pairing.ConflictChoice
import com.pairspace.app.pairing.PairingEnvironmentRegistry
import com.pairspace.app.pairing.PeerInfo
import com.pairspace.app.pairing.SyncConflict
import com.pairspace.app.pairing.SyncReport
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui

/**
 * Paired phones and the manual sync surface (`docs/design/B_SYNC_PAIRING.md` §4.2).
 *
 * v1 pairs exactly one phone, so the list is zero or one row. Everything here is manual on
 * purpose: a refresh on `onResume`, a single-flight "Sync now" and a last-synced line. Nothing
 * polls, and the screen never starts a socket itself - it calls the [SyncController] the data
 * layer installs and renders whatever the run reports.
 *
 * The screen is private: screen capture is observed (and a capture never reveals anything here,
 * but the rule is per-screen), unpairing is behind a confirm dialog and shared content stays on
 * the phone.
 */
class PeersActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var body: LinearLayout
    private lateinit var header: LinearLayout

    private var peers: List<PeerInfo> = emptyList()
    private var syncing: Boolean = false
    private var generation: Int = 0
    private var lastReport: SyncReport? = null
    private var pendingConflicts: List<SyncConflict> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar("Paired phones") { finish() })
        }
        header = ui.vertical(0)
        page.addView(header)
        body = ui.vertical(0)
        page.addView(body)
        setContentView(ui.scroll(page))
        renderLoading()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        refresh()
    }

    // ------------------------------------------------------------------ data

    private fun refresh() {
        val current = ++generation
        val environment = PairingEnvironmentRegistry.get()
        runIo {
            val loaded = runCatching { environment.peers().peers() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || current != generation) return@runOnUi
                peers = loaded
                render()
            }
        }
    }

    private fun syncNow(peer: PeerInfo) {
        if (syncing) return
        val environment = PairingEnvironmentRegistry.get()
        val controller = environment.sync()
        if (controller == null) {
            ui.toast("Sync is not available in this build")
            return
        }
        syncing = true
        render()
        controller.syncNow(peer) { report ->
            runOnUi {
                if (isGone()) return@runOnUi
                syncing = false
                lastReport = report
                pendingConflicts = report.conflicts
                refresh()
                if (report.needsDecision()) showConflictDialog()
            }
        }
    }

    private fun unpair(peer: PeerInfo) {
        ui.confirm(
            "Unpair",
            "Shared content stays on this phone. The pairing keys are removed from both sides.",
            "Unpair",
        ) {
            val environment = PairingEnvironmentRegistry.get()
            runIo {
                runCatching { environment.peers().unpair(peer.deviceId) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    ui.toast("Phone unpaired")
                    refresh()
                }
            }
        }
    }

    private fun pairAgain(peer: PeerInfo) {
        ui.confirm(
            "Pair again",
            "This removes the old pairing first, then starts the code flow again.",
            "Pair again",
        ) {
            val environment = PairingEnvironmentRegistry.get()
            runIo {
                runCatching { environment.peers().unpair(peer.deviceId) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    startActivity(Intent(this, PairingActivity::class.java))
                }
            }
        }
    }

    // ------------------------------------------------------------------ rendering

    private fun renderLoading() {
        header.removeAllViews()
        body.removeAllViews()
        body.addView(ui.empty("Loading your paired phones…"))
    }

    private fun render() {
        if (!::body.isInitialized) return
        header.removeAllViews()
        body.removeAllViews()
        header.addView(Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }.apply {
            addView(ui.text("PAIRED PHONES", 11f, palette.onHero, medium = true))
            addView(ui.space(6))
            addView(
                ui.text(
                    when (peers.size) {
                        0 -> "No phones paired yet"
                        1 -> "1 phone paired"
                        else -> "${peers.size} phones paired"
                    },
                    22f,
                    palette.onHero,
                    light = true,
                ),
            )
            addView(ui.space(4))
            addView(
                ui.text(
                    "Updates travel directly over Wi-Fi. Nothing goes through a server.",
                    12f,
                    palette.onHero,
                ),
            )
        })

        if (peers.isEmpty()) {
            body.addView(ui.empty("No phones paired yet"))
            body.addView(ui.body("Pair the other phone once and both phones will share changes over Wi-Fi."))
            body.addView(ui.space(10))
            body.addView(ui.primaryButton("Pair a phone") {
                startActivity(Intent(this, PairingActivity::class.java))
            })
            return
        }

        for (peer in peers) body.addView(peerCard(peer))

        if (peers.size > 1) {
            body.addView(
                ui.text(
                    "This version pairs one phone at a time. Unpair a phone before pairing another.",
                    12f,
                    palette.inkFaint,
                ),
            )
        }
        body.addView(ui.space(12))
        body.addView(ui.secondaryButton("Pair a new phone") {
            ui.toast("Unpair the current phone first")
        })
        body.addView(ui.space(8))
        body.addView(
            ui.text(
                "Unpairing removes the keys from both phones but keeps the shared content on " +
                    "this phone.",
                12f,
                palette.inkFaint,
            ),
        )
    }

    private fun peerCard(peer: PeerInfo): LinearLayout {
        val warn = PeersCopy.needsRepair(peer.lastSyncStatus)
        val card = if (warn) {
            Colorful.run { ui.tintedCard(palette.accent4, 16) }
        } else {
            ui.card(16)
        }

        val head = ui.horizontal(Gravity.CENTER_VERTICAL)
        head.addView(Colorful.run { ui.tintedIcon("🔗", palette.accent2, 40) })
        val titles = ui.vertical(0)
        titles.addView(ui.text(PeersCopy.labelFor(peer), 17f, palette.ink, medium = true))
        titles.addView(
            ui.text(
                "ID ${peer.shortDeviceId()} · ${PeersCopy.verificationFor(peer.sasVerified)}",
                12f,
                palette.inkFaint,
            ),
        )
        head.addView(
            titles,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(head)
        card.addView(ui.space(8))
        card.addView(
            ui.text(
                PeersCopy.statusFor(peer.lastSyncStatus),
                13f,
                if (warn) palette.primary else palette.inkSoft,
                medium = warn,
            ),
        )
        card.addView(ui.space(3))
        card.addView(
            ui.text(
                PeersCopy.lastSyncLabel(peer, System.currentTimeMillis()),
                12f,
                palette.inkFaint,
            ),
        )

        val report = lastReport
        if (report != null && report.needsDecision() && !syncing) {
            card.addView(ui.space(10))
            card.addView(ui.primaryButton(PeersCopy.conflictTitle(report.conflicts.size)) {
                pendingConflicts = report.conflicts
                showConflictDialog()
            })
        }

        card.addView(ui.space(10))
        if (syncing) {
            val busy = ui.secondaryButton("Syncing…") { }
            busy.isEnabled = false
            busy.alpha = 0.6f
            card.addView(busy)
        } else {
            card.addView(ui.primaryButton("Sync now") { syncNow(peer) })
        }
        if (warn) {
            card.addView(ui.secondaryButton("Pair again") { pairAgain(peer) })
        }
        card.addView(ui.secondaryButton("Unpair") { unpair(peer) })
        return card
    }

    private fun showConflictDialog() {
        val conflicts = pendingConflicts
        if (conflicts.isEmpty() || isGone()) return
        val first = conflicts.first()
        AlertDialog.Builder(this)
            .setTitle(PeersCopy.conflictTitle(conflicts.size))
            .setMessage(
                "${first.summary.ifBlank { PeersCopy.entityLabel(first.entity) }}\n\n" +
                    "Both phones changed this. Pick the version to keep; the other stays in the " +
                    "history until the next sync.",
            )
            .setPositiveButton("Keep this phone's version") { dialog, _ ->
                dialog.dismiss()
                resolve(first, ConflictChoice.MINE)
            }
            .setNeutralButton("Use the partner's version") { dialog, _ ->
                dialog.dismiss()
                resolve(first, ConflictChoice.PARTNER)
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun resolve(conflict: SyncConflict, choice: ConflictChoice) {
        val controller = PairingEnvironmentRegistry.get().sync() ?: return
        syncing = true
        render()
        controller.resolveConflict(conflict, choice) { report ->
            runOnUi {
                if (isGone()) return@runOnUi
                syncing = false
                lastReport = report
                pendingConflicts = report.conflicts
                refresh()
                if (report.needsDecision()) showConflictDialog()
            }
        }
    }
}

/** Pure, testable copy and formatting of the paired-phone screen. */
object PeersCopy {

    /** The label to render; a blank user label means "Partner's phone". */
    fun labelFor(peer: PeerInfo): String =
        if (peer.label.isBlank()) "Partner's phone" else peer.label

    /** "Verified" once both people compared the code, "Not verified yet" before that. */
    fun verificationFor(verified: Boolean): String =
        if (verified) "Verified" else "Not verified yet"

    /** True when the last sync says the pairing needs a human again. */
    fun needsRepair(status: String): Boolean = when (status) {
        "auth", "key_changed" -> true
        else -> status.startsWith("error:") || status == "conflict"
    }

    /** Human copy of the stored `last_sync_status` vocabulary. */
    fun statusFor(status: String): String = when {
        status.isBlank() -> "Ready"
        status == "ok" -> "Ready"
        status == "offline" -> "Sync paused — connect both phones to the same Wi-Fi"
        status == "auth" -> "Key changed — pair again"
        status == "key_changed" -> "Key changed — pair again"
        status == "conflict" -> "Two versions need your choice"
        status.startsWith("error:") -> "The last sync did not finish"
        else -> "Ready"
    }

    /**
     * "Never synced" for the `0` sentinel - never an epoch-0 date - and a relative time otherwise.
     */
    fun lastSyncLabel(peer: PeerInfo, nowMs: Long): String {
        if (!peer.hasSynced()) return "Never synced"
        return "Synced ${TimeFmt.relative(peer.lastSyncAt, nowMs)}"
    }

    /** "1 change needs your choice" / "3 changes need your choice". */
    fun conflictTitle(count: Int): String = when (count) {
        0 -> "Two versions need your choice"
        1 -> "1 change needs your choice"
        else -> "$count changes need your choice"
    }

    /** Readable name of a synced entity for the conflict dialog. */
    fun entityLabel(entity: String): String = when (entity) {
        "chat.message" -> "A chat message"
        "chat.read" -> "A read receipt"
        "checkin" -> "A check-in"
        "location.point" -> "A shared location"
        "story.post" -> "A story"
        "story.reaction" -> "A story reaction"
        "pin.status" -> "The pinned status"
        "cycle.sharing" -> "Cycle sharing"
        "lists.item" -> "A shared list item"
        else -> "A shared item"
    }
}
