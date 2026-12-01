// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.os.Handler
import android.os.Looper
import android.view.View
import com.pairspace.app.ui.MapCanvas

/**
 * Timer for "Live travel": a `Handler` refresh loop that is bound to the map view it updates.
 *
 * Leak safety is built into the class because the Places tab is rendered inside
 * `MainActivity.buildLocation()`, which may not touch the activity lifecycle:
 * - the tick only runs while the canvas is attached **and** its window is visible;
 * - `onViewDetachedFromWindow` removes the callbacks (I-M4: it keeps the *intent* to run, so a
 *   re-attached canvas restarts the loop instead of silently losing "Live travel");
 * - the window-visibility hook on [MapCanvas] pauses it when the screen goes to the back and
 *   resumes it when it returns;
 * - [stop] removes the callbacks and the listeners, and every screen that owns a ticker also
 *   calls [stop] in `onPause`.
 */
class LiveTravel(
    private val anchor: MapCanvas,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val onTick: () -> Unit,
) {

    private val handler = Handler(Looper.getMainLooper())

    /** The owner asked for live refresh; the loop still needs a visible attached anchor. */
    private var wantRunning = false
    private var attached = false
    private var windowVisible = true

    private val ticker = object : Runnable {
        override fun run() {
            if (!wantRunning) return
            if (attached && windowVisible) {
                runCatching { onTick() }.onFailure { /* a refresh must never kill the loop */ }
            }
            if (wantRunning && attached && windowVisible) handler.postDelayed(this, intervalMs)
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            attached = true
            // I-M4: restart the loop itself on re-attach, not just a flag.
            if (wantRunning) scheduleNext()
        }

        override fun onViewDetachedFromWindow(view: View) {
            attached = false
            handler.removeCallbacks(ticker)
        }
    }

    init {
        attached = anchor.isAttachedToWindow
        anchor.windowVisibilityListener = { visibility ->
            windowVisible = visibility == View.VISIBLE
            if (windowVisible && wantRunning && attached) scheduleNext() else handler.removeCallbacks(ticker)
        }
        anchor.addOnAttachStateChangeListener(attachListener)
    }

    fun start() {
        wantRunning = true
        scheduleNext()
    }

    fun stop() {
        wantRunning = false
        handler.removeCallbacks(ticker)
    }

    private fun scheduleNext() {
        if (!wantRunning || !attached || !windowVisible) return
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, intervalMs)
    }

    fun isRunning(): Boolean = wantRunning && attached && windowVisible

    /** Stops the loop and detaches every listener; the instance must not be restarted after. */
    fun release() {
        stop()
        anchor.removeOnAttachStateChangeListener(attachListener)
        if (anchor.windowVisibilityListener != null) anchor.windowVisibilityListener = null
    }

    companion object {
        /** "Live travel" refresh cadence; the manual mode refreshes on tap only. */
        const val DEFAULT_INTERVAL_MS = 10_000L
    }
}


