// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.location

import android.content.Context
import android.content.SharedPreferences
import com.pairspace.app.data.SettingsStore
import com.pairspace.app.providers.MapTileProvider
import com.pairspace.app.providers.TemplateMapTileProvider
import com.pairspace.app.ui.MapStyle
import com.pairspace.app.ui.MapStyleAccessor

/**
 * Map style and the two tile templates, in their own preferences file (`pairspace_map`).
 *
 * Keeping this out of [SettingsStore] means the map options survive the provider/settings
 * screens untouched and can be wiped independently. Each style defaults to the single
 * operator-configured tile template from provider settings (so a fresh install behaves exactly
 * like before the style switch existed); the Love Map screen can store a separate template per
 * style, and a blank template means "offline grid".
 */
class MapStyleStore(context: Context, private val settings: SettingsStore) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Last selected style; the Places tab and the Love Map both open with it. */
    var style: MapStyle
        get() = runCatching { MapStyle.valueOf(prefs.getString(KEY_STYLE, null).orEmpty()) }
            .getOrDefault(MapStyle.STANDARD)
        set(value) = prefs.edit().putString(KEY_STYLE, value.name).apply()

    /** Live-travel toggle: periodic refresh instead of a manual one. */
    var liveTravel: Boolean
        get() = prefs.getBoolean(KEY_LIVE_TRAVEL, false)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_TRAVEL, value).apply()

    /**
     * Live-travel cadence in milliseconds, persisted next to the toggle (gap 2b): the Places
     * tab and the Love Map both offer 5 s / 10 s / manual. "Manual" is represented by
     * [liveTravel] = false, so no extra sentinel is stored. Unknown/corrupt values fall back to
     * [LiveTravel.DEFAULT_INTERVAL_MS] instead of throwing.
     */
    var liveIntervalMs: Long
        get() = prefs.getLong(KEY_LIVE_INTERVAL, LiveTravel.DEFAULT_INTERVAL_MS)
            .takeIf { it in LIVE_INTERVALS_MS } ?: LiveTravel.DEFAULT_INTERVAL_MS
        set(value) = prefs.edit()
            .putLong(KEY_LIVE_INTERVAL, value.takeIf { it in LIVE_INTERVALS_MS } ?: LiveTravel.DEFAULT_INTERVAL_MS)
            .apply()

    /**
     * The configured template for [style]. When this style never had a template stored, the
     * single provider-settings template is used ("default: same configurable template").
     */
    fun template(style: MapStyle): String =
        prefs.getString(templateKey(style), null) ?: settings.mapTileUrl

    /** Stores a per-style template; blank input means "render the offline grid for this style". */
    fun setTemplate(style: MapStyle, template: String) {
        prefs.edit().putString(templateKey(style), template.trim()).apply()
    }

    /** Drops the per-style override so the style inherits the provider-settings template again. */
    fun resetTemplate(style: MapStyle) {
        prefs.edit().remove(templateKey(style)).apply()
    }

    /** True when this style has its own stored template (versus inheriting the default one). */
    fun isCustomised(style: MapStyle): Boolean = prefs.contains(templateKey(style))

    /** A resolved tile provider for [style]; templates are re-read on every tile request. */
    fun provider(style: MapStyle): MapTileProvider =
        TemplateMapTileProvider(settings, templateAccessor = { template(style) })

    /** The accessor the map canvases use to switch styles without being rebuilt. */
    fun accessor(): MapStyleAccessor = MapStyleAccessor { style -> provider(style) }

    private fun templateKey(style: MapStyle): String = when (style) {
        MapStyle.STANDARD -> KEY_TEMPLATE_STANDARD
        MapStyle.SATELLITE -> KEY_TEMPLATE_SATELLITE
    }

    companion object {
        /** Own prefs file: style options are not operator credentials. */
        const val PREFS_NAME = "pairspace_map"

        /** The cadence options offered by the Places tab and the Love Map ("manual" = off). */
        val LIVE_INTERVALS_MS = longArrayOf(5_000L, 10_000L)

        /** Chip label for a cadence ("5 s", "10 s"); never a blank label. */
        fun intervalLabel(intervalMs: Long): String =
            if (intervalMs in LIVE_INTERVALS_MS) "${intervalMs / 1000} s" else "Manual"

        private const val KEY_STYLE = "map_style"
        private const val KEY_LIVE_TRAVEL = "live_travel"
        private const val KEY_LIVE_INTERVAL = "live_travel_interval_ms"
        private const val KEY_TEMPLATE_STANDARD = "template_standard"
        private const val KEY_TEMPLATE_SATELLITE = "template_satellite"
    }
}



