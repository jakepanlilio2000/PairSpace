// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.pairing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.qr.QrMatrix
import com.pairspace.app.domain.qr.QrPayload
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.pairing.DiscoveryRecord
import com.pairspace.app.pairing.Invite
import com.pairspace.app.pairing.LanConfig
import com.pairspace.app.pairing.LanError
import com.pairspace.app.pairing.LanMode
import com.pairspace.app.pairing.LanTransport
import com.pairspace.app.pairing.PairRole
import com.pairspace.app.pairing.PairingCode
import com.pairspace.app.pairing.PairingCrypto
import com.pairspace.app.pairing.PairingEnvironmentRegistry
import com.pairspace.app.pairing.PeerHandshake
import com.pairspace.app.pairing.PeerInfo
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * LAN pairing, step by step (design `docs/design/B_SYNC_PAIRING.md` §4.1).
 *
 * The screen is a thin renderer around one [LanTransport]: every socket, handshake and crypto
 * operation happens on the transport's own threads or on `App.io`, never on the UI thread. The
 * transport callbacks are delivered on the main executor, so the state machine below cannot race
 * with itself.
 *
 * ```text
 * INVITE ──> CONNECTING ──> COMPARE ──> SUCCESS
 *   │                          │
 *   └──> ENTER_CODE ───────────┴──> FAILED ──> INVITE / ENTER_CODE (retry)
 * ```
 *
 * Rotation restarts the handshake (the link is not retained across recreation, which keeps the
 * transport out of the activity lifecycle) but keeps the code and the chosen step. [`onStop`]
 * closes the link: pairing never continues in the background. A screenshot of this screen aborts
 * the attempt, because the six digits are the only proof that both people compare the same link.
 */
class PairingActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var content: LinearLayout

    private var step: Step = Step.INVITE
    private var hosting: Boolean = true
    private var inviteCode: String = ""
    private var inviteAddress: String = ""
    private var peerInput: String = ""
    private var sasDigits: String = ""
    private var failureCode: String = ""
    private var failureDetail: String = ""
    private var warningCode: String = ""
    private var localIpv4: String? = null

    /** Bumped on every restart so a stale callback from an old transport is ignored. */
    private var generation: Int = 0

    @Volatile
    private var transport: LanTransport? = null

    private var peerField: EditText? = null
    private var validationLabel: TextView? = null

    /** mDNS copies of the phones on this Wi-Fi (convenience only; the code/QR stay authoritative). */
    private var nearbyPeers: List<DiscoveryRecord.DiscoveredPeer> = emptyList()
    private var discovery: NsdDiscovery? = null
    private var qrView: QrView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restore(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar("Pair a phone") { exit() })
        }
        content = ui.vertical(0)
        page.addView(content)
        setContentView(ui.scroll(page))

        render()
        if (step == Step.INVITE && hosting) beginHosting()
        if (step == Step.ENTER_CODE) render()
    }

    override fun onStart() {
        super.onStart()
        // Returning to a link-in-progress screen restarts the handshake with a fresh transport;
        // the displayed code stays the same and a stale attempt never lingers.
        if (step == Step.CONNECTING || step == Step.COMPARE) {
            if (hosting) beginHosting() else joinSavedPeer()
        }
        if (hosting) startDiscovery()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this) { onScreenshotDetected() }
        if (themeChangePending() || isGone()) return
    }

    override fun onStop() {
        closeTransport()
        stopDiscovery()
        if (step == Step.CONNECTING || step == Step.COMPARE) {
            step = if (hosting) Step.INVITE else Step.ENTER_CODE
            sasDigits = ""
        }
        super.onStop()
    }

    override fun onDestroy() {
        closeTransport()
        stopDiscovery()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STEP, step.name)
        outState.putBoolean(KEY_HOSTING, hosting)
        outState.putString(KEY_CODE, inviteCode)
        outState.putString(KEY_ADDRESS, inviteAddress)
        outState.putString(KEY_PEER_INPUT, peerField?.text?.toString() ?: peerInput)
        outState.putString(KEY_SAS, sasDigits)
        outState.putString(KEY_FAILURE, failureCode)
        outState.putString(KEY_FAILURE_DETAIL, failureDetail)
    }

    // ------------------------------------------------------------------ state machine

    private fun restore(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        step = runCatching {
            Step.valueOf(savedInstanceState.getString(KEY_STEP) ?: Step.INVITE.name)
        }.getOrDefault(Step.INVITE)
        hosting = savedInstanceState.getBoolean(KEY_HOSTING, true)
        inviteCode = savedInstanceState.getString(KEY_CODE).orEmpty()
        inviteAddress = savedInstanceState.getString(KEY_ADDRESS).orEmpty()
        peerInput = savedInstanceState.getString(KEY_PEER_INPUT).orEmpty()
        sasDigits = savedInstanceState.getString(KEY_SAS).orEmpty()
        failureCode = savedInstanceState.getString(KEY_FAILURE).orEmpty()
        failureDetail = savedInstanceState.getString(KEY_FAILURE_DETAIL).orEmpty()
        if (step == Step.CONNECTING || step == Step.COMPARE) step = Step.INVITE
    }

    /** Shows the invite and starts listening; the address/code come from the Wi-Fi interface. */
    private fun beginHosting() {
        val current = ++generation
        hosting = true
        step = Step.INVITE
        render()
        runIo {
            val address = LanNetwork.siteLocalIpv4()
            val code = address?.let { host ->
                runCatching {
                    PairingCode.encode(host, PairingCode.DEFAULT_PORT, inviteFingerprint())
                }.getOrNull()
            }
            runOnUi {
                if (isGone() || current != generation) return@runOnUi
                if (address == null || code == null) {
                    fail(LanError.NO_NETWORK, LanError.NO_NETWORK)
                    return@runOnUi
                }
                localIpv4 = address
                inviteAddress = "$address:${PairingCode.DEFAULT_PORT}"
                inviteCode = code
                render()
                startTransport(PairRole.A, peerHost = null, peerPort = PairingCode.DEFAULT_PORT, current)
            }
        }
    }

    /** Joins the phone whose eight-character code is in the field. */
    private fun joinSavedPeer() {
        val invite = PairingCode.decode(peerInput)
        if (invite == null) {
            fail("invite_invalid", "That code does not look right. Check the eight characters.")
            return
        }
        join(invite)
    }

    private fun join(invite: Invite) {
        val current = ++generation
        hosting = false
        step = Step.CONNECTING
        sasDigits = ""
        warningCode = ""
        render()
        startTransport(PairRole.B, peerHost = invite.host, peerPort = invite.port, current)
    }

    private fun startTransport(role: PairRole, peerHost: String?, peerPort: Int, current: Int) {
        val environment = PairingEnvironmentRegistry.get()
        val config = LanConfig(
            role = role,
            deviceId = environment.deviceId(),
            peerHost = peerHost,
            peerPort = peerPort,
            bindAddress = if (peerHost == null) localIpv4 else null,
            mode = LanMode.PAIR,
        )
        val transport = LanTransport(
            config,
            environment.lanKeys(),
            eventsFor(current),
            mainExecutor,
        )
        this.transport = transport
        // Pairing itself carries no sync payload; an unexpected data frame is simply ignored.
        transport.onFrame { }
        runIo {
            val started = transport.start()
            if (started is Outcome.Err) {
                runOnUi {
                    if (isGone() || current != generation) return@runOnUi
                    fail(started.code, started.message)
                }
            }
        }
    }

    private fun eventsFor(current: Int): LanTransport.Events = object : LanTransport.Events {
        override fun onState(state: LanTransport.State) {
            if (isGone() || current != generation) return
            if (state == LanTransport.State.CONNECTING && step == Step.INVITE) {
                step = Step.CONNECTING
                render()
            }
        }

        override fun onSas(digits: String) {
            if (isGone() || current != generation) return
            sasDigits = digits
            step = Step.COMPARE
            render()
        }

        override fun onEstablished(peer: PeerHandshake) {
            if (isGone() || current != generation) return
            step = Step.SUCCESS
            warningCode = ""
            render()
            closeTransport()
        }

        override fun onError(error: LanError) {
            if (isGone() || current != generation) return
            if (!error.terminal) {
                // key_changed: the humans have to compare the new code before the keys are
                // replaced (design §3.6). The handshake keeps going.
                warningCode = error.code
                render()
                return
            }
            fail(error.code, error.message)
        }

        override fun onClosed() {
            if (isGone() || current != generation) return
            if (step == Step.SUCCESS || step == Step.FAILED) return
            fail(LanError.CLOSED, "The connection closed before the phones were paired.")
        }
    }

    private fun confirmSafetyCode() {
        val active = transport ?: return
        val result = active.confirmSas()
        if (result is Outcome.Err) {
            fail(result.code, result.message)
        }
    }

    private fun rejectSafetyCode() {
        val active = transport ?: return
        active.rejectSas("The codes did not match on this phone")
        fail(LanError.SAS_REJECTED, "The codes did not match. Nothing was saved.")
    }

    private fun onScreenshotDetected() {
        closeTransport()
        fail("screenshot", "A screenshot of the safety code stopped this attempt.")
    }

    private fun fail(code: String, detail: String) {
        step = Step.FAILED
        failureCode = code
        failureDetail = detail
        sasDigits = ""
        closeTransport()
        render()
    }

    private fun exit() {
        finish()
    }

    private fun closeTransport() {
        val active = transport ?: return
        transport = null
        runCatching { active.close() }
    }

    private fun retry() {
        failureCode = ""
        failureDetail = ""
        warningCode = ""
        sasDigits = ""
        if (hosting) {
            beginHosting()
        } else {
            step = Step.ENTER_CODE
            render()
        }
    }

    // ------------------------------------------------------------------ rendering

    private fun render() {
        if (!::content.isInitialized) return
        content.removeAllViews()
        when (step) {
            Step.INVITE -> renderInvite()
            Step.ENTER_CODE -> renderEnterCode()
            Step.CONNECTING -> renderConnecting()
            Step.COMPARE -> renderCompare()
            Step.SUCCESS -> renderSuccess()
            Step.FAILED -> renderFailed()
        }
    }

    private fun renderInvite() {
        content.addView(ui.display("Pair with the other phone"))
        content.addView(ui.space(6))
        content.addView(
            ui.body(
                "Both phones have to be on the same Wi-Fi. Read the code out on this screen, " +
                    "or type the code the other phone shows.",
            ),
        )
        content.addView(ui.space(16))

        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text("YOUR PAIRING CODE", 11f, palette.onHero, medium = true))
        card.addView(ui.space(8))
        card.addView(
            ui.text(PairingCopy.formatCode(inviteCode), 30f, palette.onHero, medium = true).apply {
                letterSpacing = 0.18f
                contentDescription = "Pairing code ${PairingCopy.formatCode(inviteCode)}"
            },
        )
        card.addView(ui.space(6))
        card.addView(ui.text(inviteAddress.ifBlank { "Finding this phone's address…" }, 14f, palette.onHero))
        content.addView(card)

        content.addView(
            ui.text(
                "Keep this screen open. The other phone types the code and both phones compare " +
                    "a six-digit safety code.",
                13f,
                palette.inkSoft,
            ),
        )
        content.addView(ui.space(6))
        renderQr()
        content.addView(ui.space(8))
        content.addView(ui.secondaryButton("Enter a code instead") {
            step = Step.ENTER_CODE
            render()
        })
        content.addView(ui.space(10))
        renderNearby()
        content.addView(ui.space(6))
        content.addView(
            ui.text(
                "Not seeing the other phone? Enter its eight-character code instead.",
                12f,
                palette.inkFaint,
            ),
        )
        content.addView(ui.space(16))
        content.addView(
            Colorful.run { ui.tintedCard(palette.accent2, 14) }.apply {
                addView(ui.label("How pairing works"))
                addView(ui.space(6))
                addView(
                    ui.text(
                        "Both phones show the same six digits. If they differ, someone is trying " +
                            "to sit between the two phones: tap “They don't match”.",
                        13f,
                        palette.inkSoft,
                    ),
                )
            },
        )
    }

    /** QR payload: the endpoint, the long-fingerprint hint and the invite code together (G §3.1). */
    private fun renderQr() {
        val payload = buildInvitePayload() ?: return
        val matrix = QrMatrix.encode(payload) ?: return
        val card = ui.card(14)
        card.addView(ui.label(getString(com.pairspace.app.R.string.pair_qr_title)))
        card.addView(ui.space(8))
        val view = QrView(this).apply {
            setPalette(palette.ink, palette.surface)
            setMatrix(matrix)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(240))
            contentDescription = "Pairing QR code, scan it with the other phone"
        }
        qrView = view
        card.addView(view)
        card.addView(ui.space(6))
        card.addView(ui.text(getString(com.pairspace.app.R.string.pair_qr_hint), 12f, palette.inkSoft))
        card.addView(ui.space(6))
        card.addView(ui.submitButton("Copy code") { release ->
            copyCode()
            release()
        })
        content.addView(card)
    }

    /** "Phones on this Wi-Fi": discovery only prefills the invite; the SAS is still the proof. */
    private fun renderNearby() {
        content.addView(ui.sectionLabel(getString(com.pairspace.app.R.string.pair_nearby_title)))
        if (nearbyPeers.isEmpty()) {
            content.addView(ui.text(getString(com.pairspace.app.R.string.pair_nearby_empty), 12f, palette.inkFaint))
            return
        }
        val card = ui.card(4)
        for (peer in nearbyPeers) {
            card.addView(ui.row(peer.label, peerCopy(peer)) {
                val host = peer.host ?: return@row
                if (host.isNotBlank() && peer.port in 1..65535) {
                    join(Invite(host, peer.port))
                } else {
                    ui.toast(getString(com.pairspace.app.R.string.pair_nearby_unresolved))
                }
            })
            card.addView(ui.divider())
        }
        content.addView(card)
    }

    private fun peerCopy(peer: DiscoveryRecord.DiscoveredPeer): String = when (peer.status) {
        DiscoveryRecord.PeerStatus.READY -> "Tap to connect · ${peer.host}:${peer.port}"
        DiscoveryRecord.PeerStatus.RESOLVING -> getString(com.pairspace.app.R.string.pair_nearby_resolving)
        DiscoveryRecord.PeerStatus.UNRESOLVED -> getString(com.pairspace.app.R.string.pair_nearby_unresolved)
        DiscoveryRecord.PeerStatus.UNSUPPORTED -> getString(com.pairspace.app.R.string.pair_nearby_unsupported)
        DiscoveryRecord.PeerStatus.UNREACHABLE -> getString(com.pairspace.app.R.string.pair_nearby_manual_hint)
        DiscoveryRecord.PeerStatus.KEY_CHANGED -> getString(com.pairspace.app.R.string.pair_nearby_key_changed)
        DiscoveryRecord.PeerStatus.SELF -> getString(com.pairspace.app.R.string.pair_nearby_self)
    }

    private fun buildInvitePayload(): String? {
        if (inviteCode.isBlank() || localIpv4 == null) return null
        val prefix = fingerprintPrefix()
        val encoded = QrPayload.encode(
            QrPayload.QrInvite(
                code = inviteCode,
                host = localIpv4 ?: return null,
                port = PairingCode.DEFAULT_PORT,
                fingerprintPrefix = prefix,
            ),
        )
        return (encoded as? Outcome.Ok)?.value
    }

    private fun fingerprintPrefix(): String {
        val encoded = PairingEnvironmentRegistry.get().deviceId().toByteArray(Charsets.UTF_8)
        val long = PairingCrypto.fingerprintLongOf(encoded) ?: PairingCrypto.randomBytes(8)
        return long.joinToString("") { "%02x".format(it) }.take(8)
    }

    private fun startDiscovery() {
        if (discovery != null) return
        val active = NsdDiscovery(this, object : NsdDiscovery.Listener {
            override fun onPeers(peers: List<DiscoveryRecord.DiscoveredPeer>) {
                nearbyPeers = peers
                if (!isGone() && step == Step.INVITE) render()
            }

            override fun onDiscoveryState(state: DiscoveryRecord.DiscoveryState) {
                // Discovery is advisory; the state is only shown through the near-by copy.
            }
        })
        discovery = active
        active.start(
            port = PairingCode.DEFAULT_PORT,
            ownFingerprintPrefix = fingerprintPrefix(),
            inviteCode = inviteCode.ifBlank { null },
            label = "PairSpace",
        )
    }

    private fun stopDiscovery() {
        discovery?.stop()
        discovery = null
    }

    private fun renderEnterCode() {
        content.addView(ui.display("Enter the code"))
        content.addView(ui.space(6))
        content.addView(
            ui.body("Type the eight characters the other phone shows. Dashes and spaces are fine."),
        )
        content.addView(ui.space(16))

        val card = ui.card(18)
        val field = ui.input("e.g. K7M2 QP4X", maxLength = 12).apply {
            setText(peerInput)
            filters = arrayOf(InputFilter.LengthFilter(12))
            setOnEditorActionListener { _, _, _ ->
                submitCode()
                true
            }
        }
        peerField = field
        card.addView(field)
        val validation = ui.text("", 12f, palette.inkFaint)
        validationLabel = validation
        card.addView(validation)
        card.addView(ui.space(10))
        card.addView(ui.primaryButton("Connect") { submitCode() })
        content.addView(card)

        content.addView(ui.secondaryButton("Show my code instead") {
            step = Step.INVITE
            render()
            beginHosting()
        })
        showPeerInputState()
    }

    private fun submitCode() {
        val raw = peerField?.text?.toString() ?: peerInput
        peerInput = raw
        val invite = PairingCode.decode(raw)
        if (invite == null) {
            showPeerInputState(error = true)
            return
        }
        validationLabel?.text = "Looks good: ${invite.address()}"
        validationLabel?.setTextColor(palette.success)
        if (LanNetwork.sameSubnet(invite.host) == false) {
            ui.toast("The other phone looks like it is on a different network. Pairing may fail.")
        }
        join(invite)
    }

    private fun showPeerInputState(error: Boolean = false) {
        val label = validationLabel ?: return
        if (peerInput.isBlank()) {
            label.text = ""
            return
        }
        val invite = PairingCode.decode(peerInput)
        label.text = when {
            invite != null -> "Looks good: ${invite.address()}"
            error -> "That code is not complete yet. It has eight characters."
            else -> "Keep typing: eight characters."
        }
        label.setTextColor(if (invite != null) palette.success else palette.inkFaint)
    }

    private fun renderConnecting() {
        content.addView(ui.display("Waiting for the other phone"))
        content.addView(ui.space(6))
        content.addView(
            ui.body("Keep both phones on the same Wi-Fi and this screen open. This takes a moment."),
        )
        content.addView(ui.space(18))
        val card = Colorful.run { ui.gradientCard(palette.accent2, palette.accent3) }
        card.addView(ui.text("LOOKING FOR", 11f, palette.onHero, medium = true))
        card.addView(ui.space(6))
        card.addView(
            ui.text(
                if (hosting) inviteCode.ifBlank { "another phone" } else peerInput.ifBlank { "the other phone" },
                24f,
                palette.onHero,
                medium = true,
            ),
        )
        content.addView(card)
        content.addView(ui.space(14))
        content.addView(ui.secondaryButton("Cancel") {
            closeTransport()
            generation++
            if (hosting) {
                step = Step.INVITE
                render()
                beginHosting()
            } else {
                step = Step.ENTER_CODE
                render()
            }
        })
    }

    private fun renderCompare() {
        content.addView(ui.display("Compare the codes"))
        content.addView(ui.space(6))
        content.addView(ui.body("Both phones must show the same six digits."))
        content.addView(ui.space(18))

        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text("SAFETY CODE", 11f, palette.onHero, medium = true))
        card.addView(ui.space(8))
        val code = ui.text(PairingCopy.formatSas(sasDigits), 38f, palette.onHero, medium = true).apply {
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
            contentDescription = "Safety code ${PairingCopy.formatSas(sasDigits)}"
        }
        ui.minTarget(code, 64)
        card.addView(code)
        card.addView(ui.space(6))
        card.addView(
            ui.text(
                "This code is never sent anywhere else. Read it out loud and compare.",
                12f,
                palette.onHero,
            ),
        )
        content.addView(card)

        if (warningCode == LanError.KEY_CHANGED) {
            content.addView(ui.space(12))
            content.addView(
                Colorful.run { ui.tintedCard(palette.accent4, 14) }.apply {
                    addView(ui.label("This phone changed its key"))
                    addView(ui.space(6))
                    addView(
                        ui.text(
                            "You paired with this phone before, but its key is different now. " +
                                "Compare the new digits before you continue.",
                            13f,
                            palette.inkSoft,
                        ),
                    )
                },
            )
        }

        content.addView(ui.space(14))
        content.addView(ui.primaryButton("They match") { confirmSafetyCode() })
        content.addView(ui.secondaryButton("They don't match") { rejectSafetyCode() })
        content.addView(ui.space(12))
        content.addView(
            ui.text(
                "If the digits differ, stop: tap “They don't match” and try again on a network " +
                    "you trust. Nothing is saved until both phones agree.",
                12f,
                palette.inkFaint,
            ),
        )
    }

    private fun renderSuccess() {
        val environment = PairingEnvironmentRegistry.get()
        val peer = runCatching { environment.peers().peers().firstOrNull() }.getOrNull()
        val card = Colorful.run { ui.gradientCard(palette.success, palette.accent2) }
        card.addView(ui.text("PAIRED", 11f, palette.onHero, medium = true))
        card.addView(ui.space(6))
        card.addView(ui.text("The phones are paired", 24f, palette.onHero, light = true))
        card.addView(ui.space(6))
        card.addView(
            ui.text(
                if (peer != null) peerLabel(peer) else "This phone",
                13f,
                palette.onHero,
            ),
        )
        content.addView(card)
        content.addView(ui.space(14))
        content.addView(
            ui.body(
                "The phones now share changes directly over Wi-Fi. Nothing goes through a server, " +
                    "and you can unpair at any time.",
            ),
        )
        content.addView(ui.space(12))
        content.addView(ui.primaryButton("Done") {
            startActivity(Intent(this, PeersActivity::class.java))
            finish()
        })
        content.addView(ui.secondaryButton("Back to my phones") { finish() })
    }

    private fun renderFailed() {
        val card = ui.card(18)
        card.addView(ui.text("PAIRING STOPPED", 11f, palette.inkFaint, medium = true))
        card.addView(ui.space(6))
        card.addView(ui.headline(PairingCopy.titleFor(failureCode)))
        card.addView(ui.space(8))
        card.addView(ui.body(PairingCopy.bodyFor(failureCode)))
        content.addView(card)
        content.addView(ui.space(12))
        content.addView(ui.primaryButton("Try again") { retry() })
        content.addView(ui.secondaryButton("Cancel") { exit() })
        content.addView(ui.space(10))
        content.addView(
            ui.text(
                "Nothing was saved. You can pair again whenever both phones are on the same Wi-Fi.",
                12f,
                palette.inkFaint,
            ),
        )
    }

    // ------------------------------------------------------------------ small helpers

    private fun copyCode() {
        if (inviteCode.isBlank()) return
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Pairing code", PairingCopy.formatCode(inviteCode)))
        ui.toast("Pairing code copied")
    }

    private fun inviteFingerprint(): ByteArray {
        val environment = PairingEnvironmentRegistry.get()
        val encoded = environment.deviceId().toByteArray(Charsets.UTF_8)
        // The eight-character code carries the address only (v1): the fingerprint is required by
        // the encoder but is not embedded, and the safety code is the real key check.
        return PairingCrypto.fingerprintOf(encoded) ?: PairingCrypto.randomBytes(4)
    }

    private fun peerLabel(peer: PeerInfo): String =
        if (peer.label.isBlank()) "Partner's phone" else peer.label

    private enum class Step {
        INVITE,
        ENTER_CODE,
        CONNECTING,
        COMPARE,
        SUCCESS,
        FAILED,
    }

    private companion object {
        const val KEY_STEP = "pairing_step"
        const val KEY_HOSTING = "pairing_hosting"
        const val KEY_CODE = "pairing_code"
        const val KEY_ADDRESS = "pairing_address"
        const val KEY_PEER_INPUT = "pairing_peer_input"
        const val KEY_SAS = "pairing_sas"
        const val KEY_FAILURE = "pairing_failure"
        const val KEY_FAILURE_DETAIL = "pairing_failure_detail"
    }
}

/**
 * User-facing copy of the pairing screen, kept pure so it can be asserted on the JVM.
 *
 * No raw exception text ever reaches the screen: the transport's stable `code` is the only input.
 */
object PairingCopy {

    /** Renders the eight-character invite as two groups of four. */
    fun formatCode(code: String): String {
        val normalized = PairingCode.normalize(code) ?: return code
        return normalized.chunked(4).joinToString(" ")
    }

    /** Renders the six safety digits as two groups of three: `123456` becomes `123 456`. */
    fun formatSas(digits: String): String {
        val clean = digits.filter { it in '0'..'9' }
        if (clean.length != 6) return digits
        return clean.substring(0, 3) + " " + clean.substring(3)
    }

    /** Short headline of the failure card. */
    fun titleFor(code: String): String = when (code) {
        LanError.NO_NETWORK -> "No Wi-Fi network"
        LanError.BIND_FAILED -> "That port is busy"
        LanError.CONNECT_FAILED, LanError.CONNECT_TIMEOUT, LanError.HANDSHAKE_TIMEOUT,
        LanError.PEER_CLOSED, LanError.IDLE_TIMEOUT -> "The other phone did not answer"
        LanError.HELLO_INVALID, LanError.VERSION_UNSUPPORTED, LanError.ROLE_CONFLICT,
        LanError.PEER_KEY_INVALID, LanError.MAC_FAILED, LanError.FRAME_INVALID,
        LanError.FRAME_TOO_LARGE, LanError.DIRECTION_MISMATCH, LanError.AUTH_FAILED,
        LanError.REPLAY -> "The other phone sent something unexpected"
        LanError.SAS_REJECTED -> "The safety codes did not match"
        LanError.KEY_CHANGED -> "This phone changed its key"
        LanError.PEER_UNKNOWN -> "That phone is not paired with this one"
        LanError.KEYSTORE_UNAVAILABLE -> "The pairing keys cannot be stored"
        "screenshot" -> "Screenshot detected"
        "invite_invalid" -> "That code is not complete"
        else -> "Pairing did not finish"
    }

    /** One short paragraph of guidance; never blame, always a next step. */
    fun bodyFor(code: String): String = when (code) {
        LanError.NO_NETWORK ->
            "Connect both phones to the same Wi-Fi network, then try again."
        LanError.BIND_FAILED ->
            "Another app is using the pairing port. Close it and try again."
        LanError.CONNECT_FAILED, LanError.CONNECT_TIMEOUT, LanError.HANDSHAKE_TIMEOUT ->
            "Check that both phones are on the same Wi-Fi, that the code is current, and try again."
        LanError.PEER_CLOSED, LanError.IDLE_TIMEOUT ->
            "The other phone closed the connection. Keep both screens open while pairing."
        LanError.SAS_REJECTED ->
            "The two phones did not show the same digits, so nothing was saved. Try again on a " +
                "network you trust."
        LanError.KEY_CHANGED ->
            "Unpair the old entry in Paired phones, then pair again so both phones agree on the " +
                "new key."
        LanError.PEER_UNKNOWN ->
            "The other phone no longer has this pairing. Pair again from scratch."
        LanError.KEYSTORE_UNAVAILABLE ->
            "This phone cannot protect the pairing keys right now. Restart the app and try again."
        LanError.HELLO_INVALID, LanError.VERSION_UNSUPPORTED, LanError.ROLE_CONFLICT,
        LanError.PEER_KEY_INVALID, LanError.MAC_FAILED, LanError.FRAME_INVALID,
        LanError.FRAME_TOO_LARGE, LanError.DIRECTION_MISMATCH, LanError.AUTH_FAILED,
        LanError.REPLAY ->
            "The connection could not be trusted, so it was closed. Try again; if it keeps " +
                "happening, pair on a different network."
        "screenshot" ->
            "A screenshot of a private screen stopped this attempt. Take no screenshots while " +
                "comparing the safety code, then try again."
        "invite_invalid" ->
            "Type all eight characters exactly as the other phone shows them."
        else ->
            "Something interrupted the pairing. Nothing was saved; try again when both phones " +
                "are on the same Wi-Fi."
    }
}

/**
 * Minimal read-only view of the device's IPv4 networking, used by the pairing code and the subnet
 * hint. Pure `java.net`, so it needs no Android permission beyond the ones the app already holds.
 */
private object LanNetwork {

    /** The site-local IPv4 address of the active Wi-Fi interface, or null when there is none. */
    fun siteLocalIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /** True/false when both addresses are known, null when the subnet cannot be determined. */
    fun sameSubnet(peerHost: String): Boolean? {
        val peer = PairingCode.parseIpv4(peerHost) ?: return null
        val local = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses.toList() }
                .firstOrNull { address ->
                    address.address is Inet4Address &&
                        !address.address.isLoopbackAddress &&
                        address.networkPrefixLength in 1..32
                }
        }.getOrNull() ?: return null
        val localAddress = PairingCode.parseIpv4(local.address.hostAddress) ?: return null
        val prefix = local.networkPrefixLength.toInt()
        val mask = if (prefix >= 32) 0xFFFF_FFFFL else (0xFFFF_FFFFL shl (32 - prefix)) and 0xFFFF_FFFFL
        return (peer and mask) == (localAddress and mask)
    }
}
