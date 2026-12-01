// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.GeofenceRules
import com.pairspace.app.domain.Geo
import com.pairspace.app.domain.PlaceAlert
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class PlaceAlertActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
        }
        val top = ui.horizontal()
        top.addView(ui.display(getString(R.string.place_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(ui.text(getString(R.string.place_add), 14f, palette.primary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { addPlaceDialog() }
        })
        page.addView(top)
        page.addView(ui.body("A place alert fires once per day when a saved location falls inside the radius."))
        page.addView(ui.space(16))
        list = ui.vertical(0)
        page.addView(list)
        setContentView(ui.scroll(page))
        render()
    }

    private fun render() {
        list.removeAllViews()
        val places = repos.places.list()
        if (places.isEmpty()) {
            list.addView(ui.card(20).apply {
                addView(ui.empty(getString(R.string.place_empty)))
                addView(ui.primaryButton(getString(R.string.place_add)) { addPlaceDialog() })
            })
            return
        }
        val latest = repos.latestLocation()
        places.forEach { place ->
            val card = ui.card(16)
            val row = ui.horizontal()
            row.addView(
                ui.vertical(0).apply {
                    addView(ui.text(place.name, 17f, palette.ink, medium = true))
                    addView(ui.space(4))
                    addView(ui.text("${place.radiusMeters} m radius · ${"%.4f".format(place.latitude)}, ${"%.4f".format(place.longitude)}", 12f, palette.inkFaint))
                    if (latest != null) {
                        val distance = Geo.distanceMeters(
                            latest.latitude, latest.longitude, place.latitude, place.longitude
                        )
                        // Q-17: the inside/outside preview now honours the fix accuracy, the
                        // same decision the arrival notification uses.
                        val inside = GeofenceRules.shouldAlert(
                            placeLat = place.latitude,
                            placeLon = place.longitude,
                            radiusMeters = place.radiusMeters,
                            pointLat = latest.latitude,
                            pointLon = latest.longitude,
                            accuracyMeters = latest.accuracyMeters,
                        )
                        addView(ui.space(6))
                        addView(ui.text(
                            if (inside) getString(R.string.place_inside, place.name)
                            else getString(R.string.place_outside, place.name) + " · ${Geo.formatDistance(distance)} away",
                            12f, palette.inkSoft,
                        ))
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(ui.text("Delete", 12f, palette.primary, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                ui.minTarget(this, 48)
                isClickable = true
                setOnClickListener {
                    ui.confirm(getString(R.string.delete), getString(R.string.place_delete_confirm), getString(R.string.delete)) {
                        repos.places.delete(place.id)
                        render()
                    }
                }
            })
            card.addView(row)
            list.addView(card)
        }
    }

    private fun addPlaceDialog() {
        val dialogContent = ui.vertical(0).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(4)) }
        val name = ui.input("Name", maxLength = Validation.PLACE_NAME_MAX)
        val radius = ui.numericInput(getString(R.string.place_radius), "200", maxLength = Validation.RADIUS_DIGITS)
        val latest = repos.latestLocation()
        val latitude = ui.numericInput("Latitude", latest?.latitude?.toString())
        val longitude = ui.numericInput("Longitude", latest?.longitude?.toString())
        val error = ui.text("", 12f, palette.primary).apply { visibility = android.view.View.GONE }
        dialogContent.addView(name)
        dialogContent.addView(radius)
        dialogContent.addView(latitude)
        dialogContent.addView(longitude)
        if (latest == null) {
            dialogContent.addView(ui.text("No saved location yet — enter coordinates or share your position first.", 11f, palette.inkFaint))
        }
        dialogContent.addView(error)

        var created = false

        fun showError(message: String): Boolean {
            // Q-23: keep the dialog (and every typed value) open on a validation error.
            error.text = message
            error.visibility = android.view.View.VISIBLE
            return false
        }

        fun validateAndInsert(): Boolean {
            if (created) return false
            val title = name.text.toString().trim()
            if (title.isBlank()) return showError("Give the place a name.")
            val radiusValue = Validation.radiusMeters(radius.text.toString())
                ?: return showError("Radius must be between 50 and 5000 metres.")
            val lat = Validation.parseLatitude(latitude.text.toString())
                ?: return showError("Latitude must be a number between -90 and 90.")
            val lon = Validation.parseLongitude(longitude.text.toString())
                ?: return showError("Longitude must be a number between -180 and 180.")
            created = true
            repos.places.insert(
                PlaceAlert(
                    id = Ids.newId(),
                    name = title,
                    latitude = lat,
                    longitude = lon,
                    radiusMeters = radiusValue,
                    active = true,
                    createdAt = System.currentTimeMillis(),
                )
            )
            render()
            return true
        }

        ui.confirmWithView(
            title = getString(R.string.place_add),
            content = dialogContent,
            positive = getString(R.string.save),
            onConfirm = { },
            validate = { validateAndInsert() },
        )
    }
}


