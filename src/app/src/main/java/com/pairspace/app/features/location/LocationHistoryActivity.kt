// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.Geo
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class LocationHistoryActivity : BaseActivity() {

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
        top.addView(ui.display(getString(R.string.history_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(ui.text(getString(R.string.history_clear), 13f, palette.primary, medium = true).apply {
            setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8))
            isClickable = true
            setOnClickListener {
                ui.confirm(getString(R.string.history_clear), "Remove every saved location point on this device?", "Clear") {
                    repos.locations.clear()
                    render()
                }
            }
        })
        page.addView(top)
        page.addView(ui.body("Points you saved, newest first. Nothing is uploaded unless a server is configured."))
        page.addView(ui.space(14))
        list = ui.vertical(0)
        page.addView(list)
        setContentView(ui.scroll(page))
        render()
    }

    private fun render() {
        list.removeAllViews()
        val points = repos.locationHistory()
        if (points.isEmpty()) {
            list.addView(ui.card(20).apply { addView(ui.empty(getString(R.string.history_empty))) })
            return
        }
        var previous: com.pairspace.app.domain.LocationPoint? = null
        points.forEach { point ->
            val card = ui.card(14)
            val row = ui.horizontal(Gravity.TOP)
            row.addView(
                ui.vertical(0).apply {
                    addView(ui.label(TimeFmt.humanDay(point.createdAt) + " · " + TimeFmt.shortTimestamp(point.createdAt)))
                    addView(ui.space(5))
                    addView(ui.text("${"%.4f".format(point.latitude)}, ${"%.4f".format(point.longitude)}", 16f, palette.ink, medium = true))
                    addView(ui.space(4))
                    val details = buildString {
                        if (point.batteryPercent != null) append("battery ${point.batteryPercent}%  ")
                        if (point.accuracyMeters > 0) append("±${point.accuracyMeters.toInt()} m  ")
                        previous?.let { prev ->
                            append(Geo.formatDistance(Geo.distanceMeters(prev.latitude, prev.longitude, point.latitude, point.longitude)))
                            append(" from previous")
                        }
                    }
                    if (details.isNotBlank()) addView(ui.text(details, 11f, palette.inkFaint))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            card.addView(row)
            list.addView(card)
            previous = point
        }
    }
}


