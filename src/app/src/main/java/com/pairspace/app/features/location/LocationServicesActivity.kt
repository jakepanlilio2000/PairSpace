// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Ids
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.ActivityLabel
import com.pairspace.app.domain.InboxKind
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui

class LocationServicesActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var statusText: TextView
    private lateinit var saveButton: TextView
    private lateinit var activityStatus: TextView
    private var pendingLatitude: Double? = null
    private var pendingLongitude: Double? = null
    private var pendingAccuracy: Float = 0f
    private var cancellationSignal: CancellationSignal? = null
    private var legacyListener: android.location.LocationListener? = null
    private val handler = Handler(Looper.getMainLooper())
    private var saving = false
    private var awaitingFix = false

    /** v3 activity detection: registered only while this screen is resumed and detection is on. */
    private val tracker by lazy { ActivityTracker(this) }
    private var detecting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val latest = repos.latestLocation()

        // Fix 2's numeric sibling: parse helpers reject blank/NaN/out-of-range input.
        val latitudeInput = ui.numericInput("Latitude", latest?.latitude?.toString())
        val longitudeInput = ui.numericInput("Longitude", latest?.longitude?.toString())
        statusText = ui.text(
            if (latest != null) "Last saved ${"%.4f".format(latest.latitude)}, ${"%.4f".format(latest.longitude)}" else "No location saved yet.",
            13f, palette.inkSoft,
        )
        saveButton = ui.secondaryButton("Save this point") {
            val latitude = Validation.parseLatitude(latitudeInput.text.toString())
            val longitude = Validation.parseLongitude(longitudeInput.text.toString())
            when {
                latitude == null -> ui.toast("Latitude must be a number between -90 and 90.")
                longitude == null -> ui.toast("Longitude must be a number between -180 and 180.")
                else -> savePoint(latitude, longitude, 0f)
            }
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
            addView(ui.topBar(getString(R.string.location_title)) { finish() })
            addView(ui.space(8))
            addView(ui.body("Location is read once, when you tap the button. This build does not run a background tracker."))
            addView(ui.space(16))
            addView(ui.label("Device location"))
            addView(ui.space(8))
            addView(statusText)
            addView(ui.primaryButton(getString(R.string.location_grant)) { requestDeviceLocation() })
            addView(ui.space(18))
            addView(activityCard())
            addView(ui.space(18))
            addView(ui.label(getString(R.string.location_pick_manual)))
            addView(ui.space(8))
            addView(latitudeInput)
            addView(longitudeInput)
            addView(saveButton)
            addView(ui.space(14))
            addView(ui.text("A point is shared with your partner only in the sense that it is stored locally; a remote backend is used only when you configure one.", 11f, palette.inkFaint))
        }
        setContentView(ui.scroll(page))
    }

    /**
     * "Detect my activity": a switch that tags the next saved point with the detected
     * walking/running/resting state. The sensor runs only while this screen is resumed, and
     * `ACTIVITY_RECOGNITION` is requested lazily when the switch goes on (needed for the step
     * counter; the accelerometer heuristic works without it and the simulation fallback works
     * with no sensor at all).
     */
    private fun activityCard(): View {
        val card = ui.card(16)
        card.addView(ui.label("Activity"))
        card.addView(ui.space(6))
        activityStatus = ui.text("Detection off", 13f, palette.inkSoft)
        card.addView(activityStatus)
        val row = ui.horizontal()
        row.addView(
            ui.vertical(0).apply {
                addView(ui.text("Detect my activity", 15f, palette.ink, medium = true))
                addView(ui.text("Used only to label the point you save next.", 12f, palette.inkFaint))
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val detectionSwitch = Switch(this).apply {
            isChecked = detecting
            setOnCheckedChangeListener { _, checked ->
                detecting = checked
                if (checked) {
                    val granted = tracker.requestPermissionIfNeeded(this@LocationServicesActivity, ActivityTracker.RC_ACTIVITY)
                    startDetection()
                    if (!granted) activityStatus.text = "Waiting for the activity permission…"
                } else {
                    stopDetection()
                }
            }
        }
        row.addView(detectionSwitch)
        card.addView(row)
        card.addView(ui.space(4))
        card.addView(
            ui.text(
                if (tracker.hasAccelerometer()) {
                    "Uses the motion sensor on this device. Emulators may not have one — the label then says simulated."
                } else {
                    "No motion sensor on this device: the activity label is simulated, not measured."
                },
                11f,
                palette.inkFaint,
            )
        )
        return card
    }

    private fun startDetection() {
        tracker.start(ActivityTracker.SECONDARY_SEED) { kind, simulated -> showActivity(kind, simulated) }
        showActivity(tracker.currentKind(), tracker.isSimulated())
    }

    private fun stopDetection() {
        tracker.stop()
        if (::activityStatus.isInitialized) activityStatus.text = "Detection off"
    }

    private fun showActivity(kind: ActivityKind, simulated: Boolean) {
        if (isGone() || !::activityStatus.isInitialized) return
        activityStatus.text = when {
            kind == ActivityKind.UNKNOWN -> "Detecting…"
            simulated -> "${ActivityLabel.label(kind)} (simulated)"
            else -> ActivityLabel.label(kind)
        }
    }

    /** The activity label stored with the next point, or `null` when detection is off. */
    private fun trackedActivityName(): String? {
        if (!detecting) return null
        val kind = tracker.currentKind()
        return if (kind == ActivityKind.UNKNOWN) null else kind.name
    }

    override fun onResume() {
        super.onResume()
        if (detecting) startDetection()
    }

    override fun onPause() {
        tracker.stop()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        tracker.stop()
        cancellationSignal?.cancel()
        cancellationSignal = null
        legacyListener?.let { listener ->
            runCatching {
                (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(listener)
            }
        }
        legacyListener = null
        super.onDestroy()
    }

    private fun requestDeviceLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                RC_LOCATION,
            )
            return
        }
        readLocation()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_LOCATION) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                readLocation()
            } else {
                // Q-18: a denial is reported instead of looking like a dead button.
                statusText.text = "Location permission denied."
                ui.toast("Permission denied — you can still enter a point manually.")
            }
        }
        if (requestCode == ActivityTracker.RC_ACTIVITY) {
            // The accelerometer heuristic needs no permission; the step counter (walking vs
            // running) does. Denial downgrades the label instead of breaking detection.
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                ui.toast("Step counter unavailable — activity is detected from motion only.")
            }
            if (detecting) startDetection()
        }
    }

    /**
     * Q-16: the fresh-fix path used to fill the fields and then never save anything, and the
     * listener leaked. A fix now always flows into [savePoint] and is cancelled on destroy.
     *
     * Every LocationManager call in this method is reached only after
     * `requestDeviceLocation()` has verified ACCESS_FINE_LOCATION (granted, or just granted via
     * `onRequestPermissionsResult`), which is what the lint suppression documents.
     */
    @SuppressLint("MissingPermission")
    private fun readLocation() {
        if (awaitingFix) return
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val last = runCatching {
            manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
        if (last != null) {
            handleFix(last)
            return
        }
        awaitingFix = true
        statusText.text = "Waiting for a fix…"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signal = CancellationSignal()
            cancellationSignal = signal
            runCatching {
                manager.getCurrentLocation(LocationManager.NETWORK_PROVIDER, signal, mainExecutor) { location ->
                    handleFix(location)
                }
            }.onFailure {
                awaitingFix = false
                statusText.text = "No location fix available on this device."
            }
        } else {
            requestLegacyFix(manager)
        }
        handler.postDelayed({
            if (awaitingFix) {
                awaitingFix = false
                cancellationSignal?.cancel()
                cancellationSignal = null
                statusText.text = "No fix yet — you can enter a point manually."
            }
        }, FIX_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission") // reached only from readLocation() after the permission guard
    @Suppress("DEPRECATION") // API 29 has no undeprecated single-shot location API
    private fun requestLegacyFix(manager: LocationManager) {
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: Location) = handleFix(location)
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        legacyListener = listener
        runCatching {
            manager.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper())
        }.onFailure {
            awaitingFix = false
            statusText.text = "No location fix available on this device."
        }
    }

    private fun handleFix(location: Location?) {
        if (isGone()) return
        awaitingFix = false
        cancellationSignal = null
        if (location == null) {
            statusText.text = "No location fix available on this device."
            return
        }
        pendingLatitude = location.latitude
        pendingLongitude = location.longitude
        pendingAccuracy = location.accuracy
        statusText.text = "Read ${"%.4f".format(location.latitude)}, ${"%.4f".format(location.longitude)} (±${location.accuracy.toInt()} m)"
        savePoint(location.latitude, location.longitude, location.accuracy)
    }

    /**
     * Q-03 privacy fix: a point is always recorded on this device, and the backend is only
     * contacted when "Share my location" is on. The user is told which of the two happened.
     *
     * v3: the detected activity (when detection is on) travels with the stored row through
     * `repos.recordLocation(point, activity = kind.name)`. The local backend would write the row
     * itself without that label, so the local path records it here instead (exactly one row) and
     * keeps the arrival-inbox behaviour below.
     */
    private fun savePoint(latitude: Double, longitude: Double, accuracy: Float) {
        if (saving) return
        saving = true
        setSaving(true)
        val sharing = settings.locationSharing
        val activity = trackedActivityName()
        val point = LocationPoint(
            id = Ids.newId(),
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracy,
            batteryPercent = batteryPercent(),
            createdAt = System.currentTimeMillis(),
            shared = sharing,
        )
        runIo {
            // Arrival is decided BEFORE any inbox write: the de-dup marker is read here.
            val arrived = runCatching { repos.arrivedPlace(point) }.getOrNull()
            val remote = backendIsRemote()
            var pushError: String? = null
            var pushed = false
            var recordedLocally = false

            if (sharing) {
                if (remote) {
                    when (val result = providers.backend.pushLocation(point)) {
                        is Outcome.Ok -> pushed = true
                        is Outcome.Err -> pushError = result.message
                    }
                    // A remote push never writes the row locally; the local-first record keeps
                    // Places/History/weather working and carries the activity label (Q-04 + v3).
                    repos.recordLocation(point, activity)
                    recordedLocally = true
                } else {
                    // Local backend: its own push would write the row without the activity label.
                    // One record here keeps "one fix = one row" and the arrival inbox below.
                    pushed = true
                    repos.recordLocation(point, activity)
                    recordedLocally = true
                }
            } else {
                // Sharing is off: local record only, no backend call of any kind.
                repos.recordLocation(point, activity)
                recordedLocally = true
            }

            val userId = runCatching { repos.currentUser()?.id }.getOrNull()
            if (arrived != null && recordedLocally && userId != null) {
                // The local backend already wrote the arrival marker on its own path.
                repos.addInbox(
                    "Arrived at ${arrived.name}",
                    repos.arrivalInboxBody(arrived, userId),
                    InboxKind.PLACE,
                )
            }

            val arrivedName = arrived?.name
            val arrivedRadius = arrived?.radiusMeters
            runOnUi {
                if (isGone()) return@runOnUi
                saving = false
                setSaving(false)
                if (arrivedName != null && arrivedRadius != null) {
                    providers.notifier.placeAlert(
                        arrivedName,
                        "You are within $arrivedRadius m of $arrivedName.",
                    )
                }
                val message = when {
                    !sharing -> "Saved on this device. Sharing is off, so nothing was sent."
                    pushed && remote -> "Saved on this device and pushed to your server."
                    pushed -> "Saved and shared (local mode)."
                    else -> "Saved on this device. Sharing failed: ${pushError ?: "unknown error"}"
                }
                ui.toast(message)
                finish()
            }
        }
    }

    private fun setSaving(active: Boolean) {
        if (!::saveButton.isInitialized) return
        saveButton.isEnabled = !active
        saveButton.alpha = if (active) 0.6f else 1f
    }

    private fun batteryPercent(): Int? = runCatching {
        val manager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    }.getOrNull()

    companion object {
        private const val RC_LOCATION = 4_301
        private const val FIX_TIMEOUT_MS = 15_000L
    }
}


