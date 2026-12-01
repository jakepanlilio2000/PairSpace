// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.settings

import android.os.Bundle
import android.text.InputType
import android.widget.Switch
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.data.BackendMode
import com.pairspace.app.data.WeatherMode
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class ProviderSettingsActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        val ui = Ui(this, palette)

        var backendMode = settings.backendMode
        var weatherMode = settings.weatherMode

        // Fix 8: stored values are pre-filled and select-all-on-focus, so a tap never inserts
        // a fragment in the middle of the URL/token.
        val baseUrl = ui.prefilledInput(
            getString(R.string.providers_base_url),
            settings.backendBaseUrl,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            maxLength = Validation.URL_MAX,
        )
        val token = ui.prefilledInput(
            getString(R.string.providers_token),
            settings.backendToken,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            maxLength = Validation.URL_MAX,
        )
        val tileUrl = ui.prefilledInput(
            getString(R.string.providers_map_url),
            settings.mapTileUrl,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            maxLength = Validation.URL_MAX,
        )
        val testResult = ui.text("", 12f, palette.inkFaint)

        val backendRow = ui.horizontal()
        fun renderBackend() {
            backendRow.removeAllViews()
            backendRow.addView(ui.chip(getString(R.string.providers_backend_local), backendMode == BackendMode.LOCAL) {
                backendMode = BackendMode.LOCAL
                renderBackend()
            })
            backendRow.addView(ui.chip("Custom server", backendMode == BackendMode.REMOTE) {
                backendMode = BackendMode.REMOTE
                renderBackend()
            })
        }
        renderBackend()

        val weatherRow = ui.horizontal()
        fun renderWeather() {
            weatherRow.removeAllViews()
            weatherRow.addView(ui.chip(getString(R.string.providers_weather_mock), weatherMode == WeatherMode.MOCK) {
                weatherMode = WeatherMode.MOCK
                renderWeather()
            })
            weatherRow.addView(ui.chip("Open-Meteo", weatherMode == WeatherMode.OPEN_METEO) {
                weatherMode = WeatherMode.OPEN_METEO
                renderWeather()
            })
        }
        renderWeather()

        val tilePresets = ui.horizontal()
        tilePresets.addView(ui.chip("OSM demo", false) {
            tileUrl.setText("https://tile.openstreetmap.org/{z}/{x}/{y}.png")
            ui.toast("OSM tiles require attribution and are rate-limited; use your own provider for heavy use.")
        })
        tilePresets.addView(ui.chip("Clear", false) { tileUrl.setText("") })

        val diagnostics = Switch(this).apply {
            isChecked = settings.analyticsEnabled
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
            addView(ui.topBar(getString(R.string.providers_title)) { finish() })
            addView(ui.space(8))
            addView(ui.body(getString(R.string.providers_intro)))
            addView(ui.space(18))

            addView(ui.label(getString(R.string.providers_backend)))
            addView(ui.space(8))
            addView(backendRow)
            addView(ui.space(10))
            addView(baseUrl)
            addView(token)
            // Single-flight: a re-tap while the probe runs used to start a second HTTPS call.
            addView(ui.submitSecondaryButton(getString(R.string.providers_test)) { release ->
                // Persist the fields being tested, then probe off the UI thread:
                // HttpURLConnection must never run on the main thread.
                settings.backendBaseUrl = baseUrl.text.toString()
                settings.backendToken = token.text.toString()
                testResult.setTextColor(palette.inkFaint)
                testResult.text = "Testing…"
                runIo {
                    val probe = com.pairspace.app.providers.HttpBackendProvider(settings).healthCheck()
                    runOnUi {
                        if (isGone()) return@runOnUi
                        when (probe) {
                            is Outcome.Ok -> {
                                testResult.setTextColor(palette.success)
                                testResult.text = getString(R.string.providers_test_ok) + " " + probe.value
                            }
                            is Outcome.Err -> {
                                testResult.setTextColor(palette.primary)
                                testResult.text = getString(R.string.providers_test_fail, probe.message)
                            }
                        }
                        release()
                    }
                }
            })
            addView(testResult)

            addView(ui.space(18))
            addView(ui.label(getString(R.string.providers_map)))
            addView(ui.space(8))
            addView(tileUrl)
            addView(tilePresets)
            addView(ui.text("Tiles are fetched only when you pan the map and only from the template you provide.", 11f, palette.inkFaint))

            addView(ui.space(18))
            addView(ui.label(getString(R.string.providers_weather)))
            addView(ui.space(8))
            addView(weatherRow)

            addView(ui.space(18))
            addView(ui.label("Diagnostics"))
            addView(ui.card(14).apply {
                val row = ui.horizontal()
                row.addView(ui.text("Keep a local event log", 15f, palette.ink), android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(diagnostics)
                addView(row)
                addView(ui.text("Written to app-private storage, never transmitted.", 11f, palette.inkFaint))
            })

            addView(ui.space(20))
            // Fix 4: "Apply" could be double-tapped (double provider refresh + double toast).
            addView(ui.submitButton(getString(R.string.providers_save)) { release ->
                val mode = backendMode
                val weather = weatherMode
                val base = baseUrl.text.toString().trim()
                val tokenValue = token.text.toString().trim()
                val tile = tileUrl.text.toString().trim()
                val analytics = diagnostics.isChecked
                runIo {
                    settings.backendMode = mode
                    settings.backendBaseUrl = base
                    settings.backendToken = tokenValue
                    settings.mapTileUrl = tile
                    settings.weatherMode = weather
                    settings.analyticsEnabled = analytics
                    runCatching { (application as App).refreshProviders() }
                    runOnUi {
                        if (isGone()) {
                            release()
                            return@runOnUi
                        }
                        ui.toast(getString(R.string.providers_saved))
                        finish()
                    }
                }
            })
            addView(ui.space(8))
            addView(ui.text(getString(R.string.providers_note), 11f, palette.inkFaint))
        }
        setContentView(ui.scroll(page))
    }
}



