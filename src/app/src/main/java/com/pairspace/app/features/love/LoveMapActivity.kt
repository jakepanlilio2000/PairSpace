// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.love

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.data.Trip
import com.pairspace.app.data.TripPlace
import com.pairspace.app.domain.ActivityLabel
import com.pairspace.app.domain.Couple
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.PresenceSimulator
import com.pairspace.app.features.location.LiveTravel
import com.pairspace.app.features.location.MapStyleStore
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.MapCanvas
import com.pairspace.app.ui.MapMarker
import com.pairspace.app.ui.MapStyle
import com.pairspace.app.ui.MapTrail
import com.pairspace.app.ui.Ui

/**
 * Love Map: trips and their stops drawn as a trail on [MapCanvas], with the map-style switcher
 * (Standard/Satellite, each with its own configurable tile template) and the "Live travel"
 * refresh mode.
 *
 * Everything is local: trips/stops are rows in the on-device database (D's v3 schema) and the
 * trail needs no network. When no tile template answers, the canvas keeps its offline grid
 * fallback and the caption says so.
 *
 * I-H1: reads run as one generation-guarded background snapshot (`runIo` → `runOnUi`) and the
 * trip/stop writes run on the io executor with a submit guard, so neither `onCreate`/`onResume`
 * nor a chip tap or dialog button ever touches SQLite on the UI thread.
 */
class LoveMapActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var styleStore: MapStyleStore
    private lateinit var map: MapCanvas
    private lateinit var styleRow: LinearLayout
    private lateinit var trailChips: LinearLayout
    private lateinit var liveStatus: TextView
    private lateinit var liveSwitch: Switch
    private lateinit var cadenceRow: LinearLayout
    private lateinit var list: LinearLayout

    private var trips: List<Trip> = emptyList()
    private var selectedTripId: String? = null
    private var live: LiveTravel? = null

    /** Bumped on every render; a stale background snapshot is dropped (I-H1). */
    private var renderGeneration = 0

    /** Snapshot fields rendered on the UI thread without re-reading the database. */
    private var latestLocation: LocationPoint? = null
    private var coupleSnapshot: Couple? = null

    /** True while a trip/stop write is in flight, so a double tap cannot insert twice. */
    private var writing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        styleStore = providers.mapStyles
        // H-2/3c: the trail and the partner position are private, so screenshots are detected on
        // this screen as well (the helper self-disables below API 34 and on FLAG_SECURE windows).
        ScreenCaptureGuard.install(this)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24))
        }
        page.addView(ui.topBar("Love Map") { finish() })
        page.addView(ui.space(4))
        page.addView(ui.body("The places you have been together, drawn as a trail. Everything stays on this device."))
        page.addView(ui.space(12))

        map = MapCanvas(this).apply {
            tileProvider = providers.map
            styleProvider = styleStore.accessor()
            mapStyle = styleStore.style
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(300))
            setBackgroundColor(palette.surfaceAlt)
        }
        page.addView(map)
        page.addView(ui.space(10))

        styleRow = ui.horizontal()
        page.addView(styleRow)

        val liveCard = ui.card(16)
        val liveRow = ui.horizontal()
        liveRow.addView(
            ui.vertical(0).apply {
                addView(ui.text("Live travel", 16f, palette.ink, medium = true))
                addView(ui.space(3))
                liveStatus = ui.text("", 12f, palette.inkFaint)
                addView(liveStatus)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        liveSwitch = Switch(this).apply { isChecked = styleStore.liveTravel }
        liveRow.addView(liveSwitch)
        liveCard.addView(liveRow)
        liveCard.addView(ui.space(8))
        cadenceRow = ui.horizontal()
        liveCard.addView(cadenceRow)
        page.addView(liveCard)

        val chipsScroller = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        trailChips = ui.horizontal()
        chipsScroller.addView(trailChips)
        page.addView(chipsScroller)

        list = ui.vertical(0)
        page.addView(list)

        page.addView(ui.primaryButton("New trip") { newTripDialog() })
        page.addView(templatesCard())

        setContentView(ui.scroll(page))

        liveSwitch.setOnCheckedChangeListener { _, checked -> setLiveTravel(checked) }
        restartLiveTravel()

        renderAll()
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending()) return
        if (styleStore.liveTravel) live?.start()
        renderAll()
    }

    override fun onPause() {
        live?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        live?.release()
        live = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------- render

    /**
     * I-H1: one background snapshot for the whole screen (trips + stops and the self fix), then
     * a UI-thread render guarded by [renderGeneration] so a slow read from a previous render can
     * never paint over a newer one.
     */
    private fun renderAll() {
        val generation = ++renderGeneration
        runIo {
            val loadedTrips = runCatching { repos.loveMapTrips() }.getOrDefault(emptyList())
            val latest = runCatching { repos.latestLocation() }.getOrNull()
            val couple = runCatching { repos.currentCouple() }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                trips = loadedTrips
                latestLocation = latest
                coupleSnapshot = couple
                if (selectedTripId != null && trips.none { it.id == selectedTripId }) selectedTripId = null
                renderStyleChips()
                renderTrailChips()
                renderTrips()
                renderMap()
                map.post { if (!isGone()) fitToTrail() }
            }
        }
    }

    /** Live-travel tick: re-read only the self fix off the UI thread, then repaint from cache. */
    private fun refreshLiveLocation() {
        val generation = renderGeneration
        runIo {
            val latest = runCatching { repos.latestLocation() }.getOrNull()
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                latestLocation = latest
                renderMap()
            }
        }
    }

    /** Runs a trip/stop mutation off the UI thread; only one may be in flight at a time. */
    private fun mutateTrip(action: () -> Unit, onDone: () -> Unit) {
        if (writing) return
        writing = true
        runIo {
            runCatching(action)
            runOnUi {
                writing = false
                if (isGone()) return@runOnUi
                onDone()
            }
        }
    }

    private fun renderStyleChips() {
        styleRow.removeAllViews()
        MapStyle.entries.forEach { style ->
            styleRow.addView(
                ui.chip(
                    when (style) {
                        MapStyle.STANDARD -> "Standard"
                        MapStyle.SATELLITE -> "Satellite"
                    },
                    styleStore.style == style,
                ) {
                    styleStore.style = style
                    map.mapStyle = style
                    renderStyleChips()
                    renderMap()
                }
            )
        }
    }

    private fun renderTrailChips() {
        trailChips.removeAllViews()
        if (trips.isEmpty()) return
        trailChips.addView(
            ui.chip("All trips", selectedTripId == null) {
                selectedTripId = null
                renderTrailChips()
                renderTrips()
                renderMap()
            }
        )
        trips.forEach { trip ->
            trailChips.addView(
                ui.chip(trip.title, selectedTripId == trip.id) {
                    selectedTripId = trip.id
                    renderTrailChips()
                    renderTrips()
                    renderMap()
                }
            )
        }
    }

    private fun renderTrips() {
        list.removeAllViews()
        if (trips.isEmpty()) {
            list.addView(
                ui.card(20).apply {
                    addView(ui.empty("No trips yet. Save the places you have been together."))
                    addView(ui.space(8))
                    addView(ui.text("A trip is a title plus the stops you add to it; the Love Map draws their trail.", 12f, palette.inkFaint))
                    addView(ui.primaryButton("Add your first trip") { newTripDialog() })
                }
            )
            return
        }
        trips.forEach { trip ->
            val card = ui.card(16)
            val header = ui.horizontal()
            header.addView(
                ui.vertical(0).apply {
                    addView(ui.text(trip.title, 17f, palette.ink, medium = true))
                    addView(ui.space(3))
                    addView(
                        ui.text(
                            "${TimeFmt.humanDay(trip.startedAt)} · " +
                                if (trip.places.size == 1) "1 stop" else "${trip.places.size} stops",
                            12f,
                            palette.inkFaint,
                        )
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            header.addView(deleteButton { confirmDelete(trip) })
            card.addView(header)
            if (trip.note.isNotBlank()) {
                card.addView(ui.space(6))
                card.addView(ui.body(trip.note))
            }
            if (trip.places.isNotEmpty()) {
                card.addView(ui.space(8))
                trip.places.forEachIndexed { index, place -> card.addView(stopRow(index, place)) }
            }
            card.addView(ui.secondaryButton("Add a stop") { addStopDialog(trip) })
            list.addView(card)
        }
    }

    private fun stopRow(index: Int, place: TripPlace): View {
        val row = ui.horizontal()
        row.addView(
            ui.text("${index + 1}", 12f, palette.primary, medium = true).apply {
                gravity = android.view.Gravity.CENTER
                minimumWidth = ui.dp(20)
            }
        )
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text(place.name, 14f, palette.ink))
                addView(ui.text("%.4f, %.4f".format(place.latitude, place.longitude), 11f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.setPadding(0, ui.dp(6), 0, ui.dp(6))
        return row
    }

    private fun deleteButton(onClick: () -> Unit): TextView =
        ui.text("Delete", 12f, palette.primary, medium = true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
            ui.minTarget(this, 48)
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** Template editors: one per style, both seeded from the provider-settings default. */
    private fun templatesCard(): View {
        val card = ui.card(16)
        card.addView(ui.label("Tile templates"))
        card.addView(ui.space(6))
        card.addView(
            ui.text(
                "Each style keeps its own URL template ({z}/{x}/{y}, optional {s}). " +
                    "Blank means the offline grid; defaults come from Provider settings.",
                12f,
                palette.inkFaint,
            )
        )
        card.addView(ui.space(10))
        val standard = ui.prefilledInput("Standard template", styleStore.template(MapStyle.STANDARD))
        val satellite = ui.prefilledInput("Satellite template", styleStore.template(MapStyle.SATELLITE))
        card.addView(standard)
        card.addView(satellite)
        card.addView(
            ui.secondaryButton("Save templates") {
                styleStore.setTemplate(MapStyle.STANDARD, standard.text.toString())
                styleStore.setTemplate(MapStyle.SATELLITE, satellite.text.toString())
                map.reloadTiles()
                ui.toast("Map templates saved.")
            }
        )
        card.addView(
            ui.ghostButton("Reset to provider defaults") {
                styleStore.resetTemplate(MapStyle.STANDARD)
                styleStore.resetTemplate(MapStyle.SATELLITE)
                standard.setText(styleStore.template(MapStyle.STANDARD))
                satellite.setText(styleStore.template(MapStyle.SATELLITE))
                map.reloadTiles()
                ui.toast("Using the provider-settings template again.")
            }
        )
        return card
    }

    // ---------------------------------------------------------------------- map

    private fun renderMap() {
        val now = System.currentTimeMillis()
        val self = latestLocation
        val couple = coupleSnapshot
        val partnerName = couple?.partner?.nickname ?: "Partner"
        val seed = couple?.id ?: couple?.partner?.id ?: "local-demo"
        val presence = PresenceSimulator.routePosition(
            now,
            seed,
            self?.latitude ?: 48.8566,
            self?.longitude ?: 2.3522,
            styleStore.liveIntervalMs,
        )
        val stops = trailStops()
        map.setTrails(
            if (stops.size >= 2) {
                listOf(MapTrail(stops.map { it.latitude to it.longitude }, palette.sky, 3.5f))
            } else {
                emptyList()
            }
        )
        map.setMarkers(
            buildList {
                stops.forEach { add(MapMarker(it.latitude, it.longitude, palette.sky, it.name)) }
                self?.let { add(MapMarker(it.latitude, it.longitude, palette.primary, "You")) }
                if (couple?.partner != null) {
                    add(MapMarker(presence.latitude, presence.longitude, palette.accent, partnerName, presence.activity))
                }
            }
        )
        if (map.width <= 0 || map.height <= 0) {
            val first = (stops.map { it.latitude to it.longitude } + listOfNotNull(self?.let { it.latitude to it.longitude }))
                .firstOrNull()
            if (first != null) {
                map.setCenter(first.first, first.second)
                map.setZoom(13)
            }
        }
        liveStatus.text = buildString {
            append(
                if (styleStore.liveTravel) "Updates every ${styleStore.liveIntervalMs / 1000} s"
                else "Manual refresh"
            )
            append(" · partner ")
            append(ActivityLabel.label(presence.activity))
            append(" (simulated)")
            append(" · ")
            append(TimeFmt.relative(presence.updatedAtMs, now))
        }
    }

    private fun fitToTrail() {
        // Rendered from the cached snapshot: no database read on the UI thread (I-H1).
        val points = trailStops().map { it.latitude to it.longitude } +
            latestLocation?.let { listOf(it.latitude to it.longitude) }.orEmpty()
        if (points.isNotEmpty()) map.fitBounds(points)
    }

    /** Stops of the selected trip, or every trip's stops in chronological order for "All trips". */
    private fun trailStops(): List<TripPlace> {
        val selected = selectedTripId
        return if (selected == null) {
            trips.flatMap { it.places }.sortedBy { it.createdAt }
        } else {
            trips.firstOrNull { it.id == selected }?.places.orEmpty()
        }
    }

    // ------------------------------------------------------------------ actions

    /**
     * Gap 4: the Live-Travel cadence is persisted (`MapStyleStore.liveIntervalMs`, 5 s / 10 s /
     * manual) and the ticker is rebuilt on a change, because [LiveTravel]'s interval is fixed
     * per instance. The switch and the cadence chips are kept in sync from one place.
     */
    private fun restartLiveTravel() {
        live?.release()
        live = null
        if (styleStore.liveTravel) {
            live = LiveTravel(
                anchor = map,
                intervalMs = styleStore.liveIntervalMs,
                onTick = { refreshLiveLocation() },
            ).also { it.start() }
        }
        renderLiveControls()
    }

    private fun renderLiveControls() {
        val enabled = styleStore.liveTravel
        if (liveSwitch.isChecked != enabled) liveSwitch.isChecked = enabled
        cadenceRow.removeAllViews()
        MapStyleStore.LIVE_INTERVALS_MS.forEach { intervalMs ->
            cadenceRow.addView(
                ui.chip(MapStyleStore.intervalLabel(intervalMs), enabled && styleStore.liveIntervalMs == intervalMs) {
                    styleStore.liveIntervalMs = intervalMs
                    styleStore.liveTravel = true
                    restartLiveTravel()
                    renderMap()
                }
            )
        }
        cadenceRow.addView(ui.chip("Manual", !enabled) {
            styleStore.liveTravel = false
            restartLiveTravel()
            renderMap()
        })
    }

    private fun setLiveTravel(enabled: Boolean) {
        styleStore.liveTravel = enabled
        restartLiveTravel()
        renderMap()
    }

    private fun confirmDelete(trip: Trip) {
        ui.confirm(
            "Delete trip",
            "Delete \"${trip.title}\" and its ${trip.places.size} stop(s) from this device?",
            "Delete",
        ) {
            mutateTrip({ repos.deleteTrip(trip.id) }) {
                if (selectedTripId == trip.id) selectedTripId = null
                renderAll()
                ui.toast("Trip deleted.")
            }
        }
    }

    private fun newTripDialog() {
        val content = ui.vertical(0).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(4)) }
        val title = ui.input("Trip title", maxLength = Validation.TITLE_MAX)
        val note = ui.input("Note (optional)", maxLength = Validation.NOTE_MAX)
        val error = ui.text("", 12f, palette.primary).apply { visibility = View.GONE }
        content.addView(title)
        content.addView(note)
        content.addView(error)

        fun showError(message: String) {
            error.text = message
            error.visibility = View.VISIBLE
        }

        ui.confirmWithView(
            "New trip",
            content,
            "Create",
            onConfirm = {
                // I-H1: the insert runs on the io executor; validation stays synchronous so a
                // rejected title never closes the dialog.
                if (writing) return@confirmWithView
                val titleText = title.text.toString().trim()
                val noteText = note.text.toString().trim().take(Validation.NOTE_MAX)
                writing = true
                runIo {
                    val result = runCatching { repos.createTrip(title = titleText, note = noteText) }
                    runOnUi {
                        writing = false
                        if (isGone()) return@runOnUi
                        when (val outcome = result.getOrNull()) {
                            is Outcome.Ok -> {
                                selectedTripId = outcome.value.id
                                renderAll()
                                ui.toast("Trip saved.")
                            }
                            is Outcome.Err -> ui.toast(outcome.message)
                            null -> ui.toast("Could not save that trip.")
                        }
                    }
                }
            },
            validate = {
                val titleError = Validation.title(title.text.toString())
                if (titleError != null) {
                    showError(titleError)
                    false
                } else {
                    true
                }
            },
        )
    }

    private fun addStopDialog(trip: Trip) {
        val content = ui.vertical(0).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(4)) }
        val name = ui.input("Stop name", maxLength = Validation.PLACE_NAME_MAX)
        // I-H1: the self fix is rendered from the loaded snapshot, not a fresh main-thread query.
        val latest = latestLocation
        val latitude = ui.numericInput("Latitude", latest?.latitude?.toString())
        val longitude = ui.numericInput("Longitude", latest?.longitude?.toString())
        val error = ui.text("", 12f, palette.primary).apply { visibility = View.GONE }
        content.addView(name)
        content.addView(latitude)
        content.addView(longitude)
        if (latest == null) {
            content.addView(ui.text("No saved location yet — enter the coordinates by hand.", 11f, palette.inkFaint))
        }
        content.addView(error)

        fun showError(message: String) {
            error.text = message
            error.visibility = View.VISIBLE
        }

        ui.confirmWithView(
            "Add a stop",
            content,
            "Add",
            onConfirm = {
                if (writing) return@confirmWithView
                val stopName = name.text.toString().trim()
                val lat = Validation.parseLatitude(latitude.text.toString())
                val lon = Validation.parseLongitude(longitude.text.toString())
                if (stopName.isBlank() || lat == null || lon == null) return@confirmWithView
                writing = true
                runIo {
                    val result = runCatching { repos.addTripPlace(trip.id, stopName, lat, lon) }
                    runOnUi {
                        writing = false
                        if (isGone()) return@runOnUi
                        when (val outcome = result.getOrNull()) {
                            is Outcome.Ok -> {
                                renderAll()
                                ui.toast("Stop added.")
                            }
                            is Outcome.Err -> ui.toast(outcome.message)
                            null -> ui.toast("Could not add that stop.")
                        }
                    }
                }
            },
            validate = {
                val stopName = name.text.toString().trim()
                val lat = Validation.parseLatitude(latitude.text.toString())
                val lon = Validation.parseLongitude(longitude.text.toString())
                when {
                    stopName.isBlank() -> {
                        showError("Give this stop a name.")
                        false
                    }
                    lat == null -> {
                        showError("Latitude must be a number between -90 and 90.")
                        false
                    }
                    lon == null -> {
                        showError("Longitude must be a number between -180 and 180.")
                        false
                    }
                    else -> true
                }
            },
        )
    }
}



