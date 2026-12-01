// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.settings

import android.content.Intent
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.data.AppLockGrace
import com.pairspace.app.data.ThemeMode
import com.pairspace.app.features.backup.BackupActivity
import com.pairspace.app.features.chores.ChoresActivity
import com.pairspace.app.features.cycle.CycleCareActivity
import com.pairspace.app.features.cycle.CycleTrackerActivity
import com.pairspace.app.features.decks.QuestionDeckActivity
import com.pairspace.app.features.games.GameNightActivity
import com.pairspace.app.features.hub.RoadmapHubActivity
import com.pairspace.app.features.lists.ListsActivity
import com.pairspace.app.features.lovelang.LoveLanguageActivity
import com.pairspace.app.features.money.ExpensesActivity
import com.pairspace.app.features.notify.CycleReminders
import com.pairspace.app.features.onboarding.WelcomeActivity
import com.pairspace.app.features.pairing.PairingActivity
import com.pairspace.app.features.pairing.PeersActivity
import com.pairspace.app.features.security.AppLock
import com.pairspace.app.features.splash.SplashActivity
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui

class SettingsActivity : BaseActivity() {

    private lateinit var ui: Ui

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val user = repos.currentUser()
        val couple = repos.currentCouple()

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.settings)) { finish() })
            addView(ui.space(10))
        }

        val header = ui.card(18)
        val headerRow = ui.horizontal()
        headerRow.addView(ui.avatar(user?.nickname ?: "?", user?.avatarHue ?: 12, 52))
        headerRow.addView(
            ui.vertical(0).apply {
                addView(ui.text(user?.nickname ?: "Guest", 18f, palette.ink, medium = true))
                addView(ui.space(3))
                addView(ui.text(user?.email ?: "", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(headerRow)
        header.isClickable = true
        header.setOnClickListener { startActivity(Intent(this, ProfileActivity::class.java)) }
        page.addView(header)

        page.addView(ui.sectionLabel(getString(R.string.settings_appearance)))
        val themeCard = ui.card(14)
        themeCard.addView(ui.text(getString(R.string.settings_dark_mode), 16f, palette.ink, medium = true))
        themeCard.addView(ui.space(10))
        val themeRow = ui.horizontal()
        val options = listOf(
            ThemeMode.SYSTEM to getString(R.string.settings_theme_system),
            ThemeMode.LIGHT to "Light",
            ThemeMode.DARK to "Dark",
        )
        options.forEach { (mode, label) ->
            themeRow.addView(ui.chip(label, settings.themeMode == mode) {
                settings.themeMode = mode
                recreate()
            })
        }
        themeCard.addView(themeRow)
        page.addView(themeCard)

        page.addView(ui.sectionLabel(getString(R.string.settings_notifications)))
        val notifyCard = ui.card(6)
        notifyCard.addView(toggleRow(getString(R.string.settings_notify_checkin), settings.notifyCheckIn) { checked ->
            settings.notifyCheckIn = checked
        })
        notifyCard.addView(ui.divider())
        notifyCard.addView(toggleRow(getString(R.string.settings_notify_places), settings.notifyPlaces) { checked ->
            settings.notifyPlaces = checked
        })
        page.addView(notifyCard)

        // v3: cycle tracking lives here (the tracker and care screens are D's), and the app lock
        // toggle gates cold start through AppLock's central lifecycle gate.
        page.addView(ui.sectionLabel("Cycle"))
        page.addView(ui.card(4).apply {
            addView(ui.row("Cycle tracker", "Log flow, symptoms and notes") {
                startActivity(Intent(this@SettingsActivity, CycleTrackerActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Partner care view", "Phase tips · pause sharing") {
                startActivity(Intent(this@SettingsActivity, CycleCareActivity::class.java))
            })
            addView(ui.divider())
            // Gap C1.7: local period/care reminders; disabled until a start date exists.
            addView(cycleReminderRow())
        })

        // Beta modules: six local-only screens backed by one private JSON store. They are
        // listed here (rather than on the home screen) while the set is still beta; every row is
        // a 48 dp target and the whole store is included in export and delete-all.
        page.addView(Colorful.run { ui.coloredSection(getString(R.string.settings_modules), palette.accent3) })
        page.addView(ui.card(4).apply {
            addView(ui.row("Expenses", "Split costs, monthly cap, savings goals") {
                startActivity(Intent(this@SettingsActivity, ExpensesActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Chores", "Rotating chores and whose turn is next") {
                startActivity(Intent(this@SettingsActivity, ChoresActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Lists", "Shared grocery and wish lists") {
                startActivity(Intent(this@SettingsActivity, ListsActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Question decks", "Daily questions, answers and reveals") {
                startActivity(Intent(this@SettingsActivity, QuestionDeckActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Love languages", "Quiz, love tanks and a weekly goal") {
                startActivity(Intent(this@SettingsActivity, LoveLanguageActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row("Game night", "Truth or dare, would you rather, deep talk") {
                startActivity(Intent(this@SettingsActivity, GameNightActivity::class.java))
            })
        })
        page.addView(ui.space(6))
        page.addView(ui.text(getString(R.string.modules_beta_footer), 11f, palette.inkFaint))

        // Roadmap hub entry (C §1.2/§1.6): one section and one row directly under the Modules card.
        page.addView(Colorful.run { ui.coloredSection(getString(R.string.hub_entry_home), palette.accent2) })
        page.addView(ui.card(4).apply {
            addView(ui.row(getString(R.string.hub_entry_settings), getString(R.string.hub_entry_settings_subtitle)) {
                startActivity(Intent(this@SettingsActivity, RoadmapHubActivity::class.java))
            })
        })

        page.addView(ui.sectionLabel("Security"))
        // H-1: turning the lock *off* now requires a fresh authentication; H-3/M-4: the re-lock
        // grace is a user-visible choice (30 s / 1 min / 5 min) instead of a fixed constant.
        page.addView(ui.card(6).apply {
            addView(appLockRow())
            if (settings.appLockEnabled) {
                addView(ui.divider())
                addView(graceRow())
            }
            // Pairing is a security task users look for in Settings, so it is reachable from the
            // hub's Connection group **and** here (the one deliberate dual entry, C §1.2).
            addView(ui.divider())
            addView(ui.row(getString(R.string.pair_title), getString(R.string.pair_subtitle)) {
                startActivity(Intent(this@SettingsActivity, PairingActivity::class.java))
            })
            addView(ui.divider())
            addView(ui.row(getString(R.string.peers_title), getString(R.string.peers_subtitle)) {
                startActivity(Intent(this@SettingsActivity, PeersActivity::class.java))
            })
        })

        page.addView(ui.sectionLabel(getString(R.string.settings_providers)))
        page.addView(ui.card(4).apply {
            addView(ui.row(
                getString(R.string.settings_providers),
                "${providers.backend.displayName} · map ${if (providers.map.isConfigured()) "configured" else "offline grid"}",
            ) { startActivity(Intent(this@SettingsActivity, ProviderSettingsActivity::class.java)) })
        })

        page.addView(ui.sectionLabel(getString(R.string.settings_privacy)))
        val privacyCard = ui.card(4)
        privacyCard.addView(ui.row(getString(R.string.settings_export), "Unencrypted JSON copy of your data") {
            // SEC-09: a real export (user, couple, messages, memories, stories, places,
            // locations, check-ins), not just a counts summary.
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, "PairSpace data export")
                putExtra(Intent.EXTRA_TEXT, repos.exportData())
            }
            startActivity(Intent.createChooser(intent, getString(R.string.settings_export)))
        })
        privacyCard.addView(ui.divider())
        // v1.1: the encrypted, passphrase-protected backup (a separate artefact from the JSON export).
        privacyCard.addView(ui.row("Encrypted backup", "A file only your passphrase can open") {
            startActivity(Intent(this@SettingsActivity, BackupActivity::class.java))
        })
        privacyCard.addView(ui.divider())
        privacyCard.addView(ui.row(getString(R.string.settings_delete_data), "Irreversible on this device") {
            ui.confirm(getString(R.string.settings_delete_data), getString(R.string.settings_delete_confirm), getString(R.string.delete)) {
                // SEC-01: database rows + DB file + photos + diagnostics log + preferences +
                // Keystore keys + widget state, not just the rows.
                (application as App).wipeAllData()
                startActivity(Intent(this@SettingsActivity, SplashActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                })
            }
        })
        page.addView(privacyCard)

        page.addView(ui.sectionLabel(getString(R.string.settings_about)))
        page.addView(ui.card(4).apply {
            addView(ui.row(getString(R.string.settings_about), "Version ${com.pairspace.app.BuildConfig.VERSION_NAME}") {
                startActivity(Intent(this@SettingsActivity, AboutActivity::class.java))
            })
        })

        if (couple?.partner != null) {
            page.addView(ui.space(16))
            page.addView(ui.ghostButton("Disconnect from ${couple.partner.nickname}") {
                ui.confirm("Disconnect", "Messages and memories stay on this device.", "Disconnect") {
                    repos.unbindPartner()
                    recreate()
                }
            })
        }

        page.addView(ui.space(12))
        page.addView(ui.ghostButton(getString(R.string.settings_signout)) {
            repos.signOut()
            startActivity(Intent(this, WelcomeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
        })
        page.addView(ui.space(14))
        page.addView(ui.text(getString(R.string.settings_ads_note), 11f, palette.inkFaint))

        setContentView(ui.scroll(page))
    }

    /**
     * "App lock" toggle. Turning it on is refused (with an explanation and a link to system
     * security settings) when the device has no enrolled biometric or screen lock, so the user
     * can never lock themselves out of data there is no way to authenticate past.
     *
     * H-1: turning it **off** requires the same authentication. The switch snaps back ON while
     * the prompt runs; [AppLock.disable] is only called from the authenticated success path, and
     * a cancelled prompt (or a device with no credential enrolled) leaves the lock ON.
     */
    private fun appLockRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("App lock", 15f, palette.ink))
                addView(ui.text("Fingerprint or screen lock when the app opens", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        var updating = false
        val toggle = Switch(this).apply {
            isChecked = settings.appLockEnabled
        }
        fun setToggleState(value: Boolean) {
            updating = true
            toggle.isChecked = value
            updating = false
        }
        toggle.setOnCheckedChangeListener { _, checked ->
            if (updating) return@setOnCheckedChangeListener
            if (!checked) {
                if (!settings.appLockEnabled) return@setOnCheckedChangeListener
                // Hold the switch ON while the credential proves who is turning it off.
                setToggleState(true)
                val canAuthenticate = AppLock.confirmAction(
                    this,
                    onSuccess = {
                        AppLock.disable(this)
                        // The widgets drop/restore private content the moment the lock flips.
                        WidgetRefresh.requestAll(this)
                        setToggleState(false)
                        ui.toast("App lock off")
                        recreate()
                    },
                    onFailure = {
                        // Cancelled, or no credential is enrolled: the lock must stay ON.
                        setToggleState(true)
                        ui.toast("App lock stays on — authentication was not completed.")
                        if (!AppLock.isAvailable(this)) {
                            ui.confirm("App lock", AppLock.unavailableMessage(), "Open settings") {
                                runCatching { startActivity(Intent(AndroidSettings.ACTION_SECURITY_SETTINGS)) }
                            }
                        }
                    },
                )
                if (!canAuthenticate) {
                    // Nothing on this device can authenticate: keep the lock ON and explain.
                    setToggleState(true)
                    ui.confirm("App lock", AppLock.unavailableMessage(), "Open settings") {
                        runCatching { startActivity(Intent(AndroidSettings.ACTION_SECURITY_SETTINGS)) }
                    }
                }
                return@setOnCheckedChangeListener
            }
            if (!AppLock.isAvailable(this)) {
                setToggleState(false)
                ui.confirm("App lock", AppLock.unavailableMessage(), "Open settings") {
                    runCatching { startActivity(Intent(AndroidSettings.ACTION_SECURITY_SETTINGS)) }
                }
                return@setOnCheckedChangeListener
            }
            if (!AppLock.enable(this)) {
                setToggleState(false)
                ui.toast("App lock could not be turned on.")
                return@setOnCheckedChangeListener
            }
            // H-4: repaint both widgets immediately so private content disappears now, not after
            // the next 30-minute platform update.
            WidgetRefresh.requestAll(this)
            ui.toast("App lock on — re-locks after ${AppLockGrace.label(settings.appLockGraceSeconds)} in the background")
            recreate()
        }
        row.addView(toggle)
        return row
    }

    /** H-3/M-4: the only supported re-lock windows; persisted in [SettingsStore]. */
    private fun graceRow(): LinearLayout {
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("Re-lock after", 15f, palette.ink))
                addView(ui.text("Time in the background before the lock returns", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val chips = ui.horizontal()
        AppLockGrace.OPTIONS_SECONDS.forEach { seconds ->
            chips.addView(ui.chip(AppLockGrace.label(seconds), settings.appLockGraceSeconds == seconds) {
                settings.appLockGraceSeconds = seconds
                recreate()
            })
        }
        row.addView(chips)
        return row
    }

    /**
     * Gap C1.7: "Cycle reminders" switch (default on). The reminder itself is local and
     * phase-neutral (a heads-up the day before and on the predicted start day). The row is
     * disabled until a period start has been logged, because with no data there is no
     * prediction to remind about; the choice is still persisted for when data arrives.
     */
    private fun cycleReminderRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        val hint = ui.text("", 12f, palette.inkFaint)
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text(getString(R.string.settings_notify_cycle), 15f, palette.ink))
                addView(hint)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val toggle = Switch(this).apply {
            isChecked = settings.notifyCycle
            // Enabled only after the (off-main) cycle-meta read says a prediction exists.
            isEnabled = false
            setOnCheckedChangeListener { _, checked -> onCycleRemindersToggled(checked) }
        }
        row.addView(toggle)
        runIo {
            val hasCycleData = runCatching { repos.cycleMeta().lastStart != null }.getOrDefault(false)
            runOnUi {
                if (isGone()) return@runOnUi
                toggle.isEnabled = hasCycleData
                hint.text = if (hasCycleData) {
                    "Heads-up one day before and on your predicted start day"
                } else {
                    "Add a period start date to enable these"
                }
            }
        }
        return row
    }

    /** Persists the toggle and re-arms/cancels the daily alarm off the main thread. */
    private fun onCycleRemindersToggled(checked: Boolean) {
        settings.notifyCycle = checked
        runIo {
            val synced = runCatching { CycleReminders.sync(this@SettingsActivity) }
            runOnUi {
                if (isGone()) return@runOnUi
                if (synced.isFailure) {
                    ui.toast("Could not update the cycle reminder.")
                } else {
                    ui.toast(if (checked) "Cycle reminders on" else "Cycle reminders off")
                }
            }
        }
    }

    /** Routes the platform device-credential fallback of the "turn app lock off" prompt. */
    @Deprecated("Framework callback for AppLock.confirmAction's credential fallback.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == AppLock.CREDENTIAL_REQUEST) {
            AppLock.onActionCredentialResult(this, resultCode)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun toggleRow(label: String, initial: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        row.addView(ui.text(label, 15f, palette.ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        })
        return row
    }
}



