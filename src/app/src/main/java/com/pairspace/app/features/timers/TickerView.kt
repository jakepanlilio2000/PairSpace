// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.timers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.widget.TextView

/**
 * A [TextView] that re-renders itself once per second (relationship timers, v3 content).
 *
 * The ticking state is *derived* (a lambda recomputes from the stored data and the wall clock),
 * so it survives process death without saving anything; the handler is removed on detach and
 * whenever the window becomes invisible, so a backgrounded screen never burns CPU.
 *
 * Framework only (no AndroidX, no Chronometer): the caller owns the label text and styling.
 */
class TickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextView(context, attrs) {

    private var label: (() -> CharSequence)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            label?.invoke()?.let { setText(it) }
            // Re-arm on the second boundary instead of every 1000 ms from now, so the visible
            // seconds do not drift away from the clock.
            if (running) handler.postDelayed(this, delayToNextSecond())
        }
    }

    /** Sets the label factory; restarts the ticker in place when one is already running. */
    fun bind(provider: () -> CharSequence): TickerView {
        label = provider
        if (running) {
            handler.removeCallbacks(tick)
            tick.run()
        }
        return this
    }

    /**
     * Starts the 1 Hz tick. I-H3: a ticker that is not attached to a visible window must not
     * start at all — the timers screen refreshes its tree from an async render that can land
     * while the activity is already paused, and that used to re-arm a handler in the background.
     */
    fun start() {
        if (running || label == null) return
        if (!isAttachedToWindow || !isShown) return
        running = true
        handler.removeCallbacks(tick)
        tick.run()
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }

    /** True while the 1 Hz loop is armed (test/contract hook; at most one loop per view). */
    fun isTicking(): Boolean = running

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isShown) start()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) start() else stop()
    }

    private fun delayToNextSecond(): Long {
        val now = System.currentTimeMillis()
        val untilBoundary = 1_000L - (now % 1_000L)
        return untilBoundary.coerceIn(50L, 1_000L)
    }
}



