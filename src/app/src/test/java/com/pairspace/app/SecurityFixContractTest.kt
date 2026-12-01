// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.data.AppLockGrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static + pure contract for the H/I fix pass (security audit H-1..H-4, code audit H1..H3).
 *
 * Like the other contract tests it reads the sources instead of executing Android code, so a
 * future edit that silently re-introduces one of the audited regressions turns this red.
 */
class SecurityFixContractTest {

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(path: String): String = mainFile("java/com/pairspace/app/$path").readText()

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    // ---------------------------------------------------------------- H-3/M-4 grace

    @Test
    fun `grace options are the documented 30 seconds 1 and 5 minutes`() {
        assertEquals(30, AppLockGrace.DEFAULT_SECONDS)
        assertEquals(listOf(30, 60, 300), AppLockGrace.OPTIONS_SECONDS.toList())
        assertEquals(AppLockGrace.DEFAULT_SECONDS, AppLockGrace.normalize(0))
        assertEquals(AppLockGrace.DEFAULT_SECONDS, AppLockGrace.normalize(1))
        assertEquals(30, AppLockGrace.normalize(45))
        assertEquals(60, AppLockGrace.normalize(90))
        assertEquals(300, AppLockGrace.normalize(999_999))
    }

    @Test
    fun `grace labels match the settings chips`() {
        assertEquals("30 s", AppLockGrace.label(30))
        assertEquals("1 min", AppLockGrace.label(60))
        assertEquals("5 min", AppLockGrace.label(300))
        // Any unsupported value falls back onto the nearest supported chip.
        assertEquals("1 min", AppLockGrace.label(120))
    }

    // ------------------------------------------------------------------------ H-1

    @Test
    fun `turning app lock off authenticates before disabling`() {
        val settings = normalized(source("features/settings/SettingsActivity.kt"))
        val prompt = settings.indexOf("AppLock.confirmAction(")
        val disable = settings.indexOf("AppLock.disable(")
        assertTrue("H-1: the Settings toggle must prompt via AppLock.confirmAction", prompt >= 0)
        assertTrue(
            "H-1: AppLock.disable() must only be reached from the authenticated success path",
            disable > prompt,
        )
        assertTrue(
            "the toast used to say the lock was off before any authentication",
            settings.contains("App lock stays on"),
        )
    }

    // ------------------------------------------------------------------------ H-2

    @Test
    fun `every window is FLAG_SECUREd while the app lock is on`() {
        val theme = normalized(source("ui/Theme.kt"))
        assertTrue("H-2: the flag must be keyed on the app-lock setting", theme.contains("settings.appLockEnabled"))
        assertTrue("H-2: BaseActivity must set FLAG_SECURE", theme.contains("FLAG_SECURE"))
        assertTrue("H-2: the flag must be cleared when the lock is off", theme.contains("clearFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
        assertTrue("H-2 applies in onCreate and onResume", theme.contains("applyAppLockSecureFlag()"))
        assertTrue("H-3: onResume must consult the gate", theme.contains("AppLock.onScreenResumed(this)"))
        assertTrue("H-3: onPause must anchor the background time", theme.contains("AppLock.onScreenPaused(this)"))
    }

    // ------------------------------------------------------------------------ H-3

    @Test
    fun `background anchor is stamped on pause and not by the lock screen`() {
        val lock = normalized(source("features/security/AppLock.kt"))
        assertTrue(lock.contains("fun onScreenResumed(activity: Activity)"))
        assertTrue(lock.contains("fun onScreenPaused(activity: Activity)"))
        assertTrue(lock.contains("BACKGROUND_DEBOUNCE_MS"))
        assertTrue(
            "the grace window must come from the setting, not only a constant",
            lock.contains("AppLockGrace.normalize(app.settings.appLockGraceSeconds)"),
        )
        assertFalse(
            "H-3: the old onActivityStopped anchor made AppLockActivity.finish() re-arm the timer",
            lock.contains("onActivityStopped(activity: Activity) { started--"),
        )
    }

    // ------------------------------------------------------------------------ H-4

    @Test
    fun `widgets redact private content while the app lock is on`() {
        val couple = normalized(source("features/widget/CoupleWidgetProvider.kt"))
        val days = normalized(source("features/widget/DaysTogetherWidgetProvider.kt"))
        assertTrue("H-4: the couple widget must check the lock", couple.contains("appLockEnabled"))
        assertTrue("H-4: the couple widget must use the generic redaction copy", couple.contains("widget_private"))
        assertTrue("H-4: the days widget must redact too", days.contains("appLockEnabled"))
        assertTrue("H-4: the days widget must use the generic redaction copy", days.contains("widget_private"))
        val strings = mainFile("res/values/strings.xml").readText()
        assertTrue(strings.contains("name=\"widget_private\""))
    }

    // ------------------------------------------------------------------------ I-M2

    @Test
    fun `widget day count has a singular form`() {
        val strings = mainFile("res/values/strings.xml").readText()
        assertTrue("I-M2: the singular day string must exist", strings.contains("name=\"widget_days_format_one\""))
        val couple = normalized(source("features/widget/CoupleWidgetProvider.kt"))
        val days = normalized(source("features/widget/DaysTogetherWidgetProvider.kt"))
        assertTrue(couple.contains("widget_days_format_one"))
        assertTrue(days.contains("widget_days_format_one"))
    }

    // ------------------------------------------------------------------------ I-H3

    @Test
    fun `timers arm at most one ticker and only while the screen is resumed`() {
        val ticker = normalized(source("features/timers/TickerView.kt"))
        assertTrue(
            "I-H3: start() must refuse to arm an unattached/invisible ticker",
            ticker.contains("if (!isAttachedToWindow || !isShown) return"),
        )
        val timers = normalized(source("features/timers/TimersActivity.kt"))
        assertTrue(timers.contains("if (screenResumed) it.start() else it.stop()"))
        assertTrue("the pause path must stop every ticker", timers.contains("screenResumed = false"))
    }

    // ------------------------------------------------------------------- I-M3/M4

    @Test
    fun `map canvas recreates its tile executor after a detach`() {
        val canvas = normalized(source("ui/MapCanvas.kt"))
        assertTrue(canvas.contains("fun ensureTileExecutor()"))
        assertFalse(
            "I-M3: the executor must not be a permanent val that is shut down for good",
            canvas.contains("private val tileExecutor: ExecutorService = Executors"),
        )
        val live = normalized(source("features/location/LiveTravel.kt"))
        assertTrue("I-M4: re-attach must restart the loop", live.contains("if (wantRunning) scheduleNext()"))
    }

    // ------------------------------------------------------------------------ I-M6/M10

    @Test
    fun `cycle tracker persists the flow it displays and restores its draft`() {
        val cycle = normalized(source("features/cycle/CycleTrackerActivity.kt"))
        assertTrue(
            "I-M6: 'period started today' must save the MEDIUM flow it shows",
            cycle.contains("logCycleDay(today, FlowIntensity.MEDIUM"),
        )
        assertTrue("I-M10: the unsaved day must survive a configuration change", cycle.contains("override fun onSaveInstanceState(outState: Bundle)"))
        assertTrue(cycle.contains("restoreDraft(savedInstanceState)"))
    }

    // ------------------------------------------------------------------------ I-M1

    @Test
    fun `crop view clamps zoom to the minimum after attaching a bitmap`() {
        val crop = normalized(source("features/cropper/CropView.kt"))
        assertTrue(crop.contains("zoom = zoom.coerceAtLeast(minimumZoom)"))
    }

    // ------------------------------------------------------------------------ I-H1

    @Test
    fun `love map reads and writes leave the UI thread`() {
        val love = normalized(source("features/love/LoveMapActivity.kt"))
        assertTrue("I-H1: the screen load must run on the io executor", love.contains("private fun renderAll() { val generation = ++renderGeneration runIo {"))
        assertTrue("I-H1: stale snapshots must be dropped", love.contains("generation != renderGeneration"))
        assertTrue("I-H1: trip writes run on io", love.contains("runIo { val result = runCatching { repos.createTrip("))
        assertTrue("I-H1: stop writes run on io", love.contains("runIo { val result = runCatching { repos.addTripPlace("))
        assertTrue("I-H1: delete writes run on io", love.contains("mutateTrip({ repos.deleteTrip("))
        assertFalse(
            "I-H1: the old main-thread snapshot must be gone",
            love.contains("trips = runCatching { repos.loveMapTrips() }.getOrDefault(emptyList()) if (selectedTripId"),
        )
    }

    // ------------------------------------------------------------------------ I-H2

    @Test
    fun `places tab is rendered from a background snapshot`() {
        val main = normalized(source("features/main/MainActivity.kt"))
        assertTrue(main.contains("Tab.LOCATION -> buildLocationAsync(generation)"))
        assertTrue(main.contains("private fun loadPlacesData(): PlacesData"))
        assertTrue("I-H2: the snapshot is read on the io executor", main.contains("val data = runCatching { loadPlacesData() }.getOrNull()"))
        assertFalse("I-H2: the synchronous Places builder must be gone", main.contains("private fun buildLocation(): View {"))
        assertTrue("I-H2: the unread badge is loaded off the UI thread", main.contains("private fun refreshUnseen(generation: Int)"))
    }

    // ------------------------------------------------------------------------ L-1

    @Test
    fun `export carries the v3 activity label and the inbox`() {
        val raw = source("data/Repositories.kt")
        val repositories = normalized(raw)
        assertTrue(repositories.contains("locations.activitiesById("))
        assertTrue(repositories.contains("put(\"activity\", locationActivities["))
        assertTrue(
            "L-1: exportData() must emit a top-level inbox array",
            Regex("root\\.put\\(\\s*\"inbox\"").containsMatchIn(raw),
        )
    }

    // ------------------------------------------------------------------------ L-5/M-3

    @Test
    fun `screenshot guard inserts off the main thread and skips secure windows`() {
        val guard = normalized(source("features/security/ScreenCaptureGuard.kt"))
        assertTrue("M-3: a FLAG_SECURE window can never be captured", guard.contains("if (isWindowSecure(activity)) return false"))
        assertTrue("L-5: the inbox insert must run on App.io", guard.contains("app.io.execute"))
    }
}


