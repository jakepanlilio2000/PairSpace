// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.system

import android.content.Context
import com.pairspace.app.core.Logx
import com.pairspace.app.features.widget.DaysTogetherWidgetProvider

/**
 * Refreshes every home-screen widget provider without creating a compile-time dependency on
 * the second provider (F owns it and may land it after this file).
 *
 * [DaysTogetherWidgetProvider] is referenced directly. `CoupleWidgetProvider` is requested
 * reflectively — both `@JvmStatic` and plain companion `requestUpdate(Context)` shapes are
 * tried — so the build never breaks while the class is still missing, and the boot receiver
 * starts refreshing it automatically once it exists.
 */
object WidgetRefresh {

    private const val COUPLE_WIDGET = "com.pairspace.app.features.widget.CoupleWidgetProvider"

    /** Refreshes every provider; a failure in one never blocks the other. */
    fun requestAll(context: Context) {
        requestDays(context)
        requestCouple(context)
        requestCanvas(context)
    }

    fun requestDays(context: Context) {
        runCatching { DaysTogetherWidgetProvider.requestUpdate(context) }
            .onFailure { Logx.w("Could not refresh the days-together widget", it) }
    }

    /** The live canvas widget (v1.1). */
    fun requestCanvas(context: Context) {
        runCatching { com.pairspace.app.features.widget.LiveCanvasWidgetProvider.requestUpdate(context) }
            .onFailure { Logx.w("Could not refresh the live canvas widget", it) }
    }

    /**
     * Requests an update from the couple-status provider when it exists. Returns `true` when a
     * call reached the provider.
     */
    fun requestCouple(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return try {
            val providerClass = Class.forName(COUPLE_WIDGET)
            // @JvmStatic companion helper (preferred shape).
            val static = runCatching {
                providerClass.getMethod("requestUpdate", Context::class.java).invoke(null, appContext)
                true
            }.getOrDefault(false)
            if (static) return true
            // Plain Kotlin companion: `Companion.requestUpdate(context)`.
            val companion = providerClass.getField("Companion").get(null) ?: return false
            companion.javaClass.getMethod("requestUpdate", Context::class.java)
                .invoke(companion, appContext)
            true
        } catch (t: Throwable) {
            // Class or method not present yet (F's widget batch): documented, not an error.
            Logx.d("CoupleWidgetProvider refresh skipped: ${t.javaClass.simpleName}")
            false
        }
    }
}


