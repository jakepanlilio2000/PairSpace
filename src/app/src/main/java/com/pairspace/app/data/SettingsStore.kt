// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

import android.content.Context
import android.content.SharedPreferences
import com.pairspace.app.core.TokenCipher

enum class BackendMode { LOCAL, REMOTE }
enum class WeatherMode { MOCK, OPEN_METEO }
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * H-3/M-4: the re-lock grace offered in Settings. Pure and Android-free so the accepted range
 * is unit-tested (the security batch and the Settings chip row both read it).
 */
object AppLockGrace {
    /** H-3: the documented default (30 s), kept as a constant for the gate. */
    const val DEFAULT_SECONDS = 30

    /** The only values the Settings chip row offers: 30 s / 1 min / 5 min. */
    val OPTIONS_SECONDS = intArrayOf(30, 60, 300)

    /** Coerces any stored value onto the supported set (never an arbitrary window). */
    fun normalize(seconds: Int): Int = OPTIONS_SECONDS.minByOrNull { kotlin.math.abs(it - seconds) } ?: DEFAULT_SECONDS

    /** Human label for a chip ("30 s", "1 min", "5 min"). */
    fun label(seconds: Int): String = when (normalize(seconds)) {
        60 -> "1 min"
        300 -> "5 min"
        else -> "30 s"
    }
}

/**
 * All operator configuration lives here (and in BuildConfig defaults).
 * No credential is ever compiled into the APK; anything remote requires explicit setup.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("pairspace_settings", Context.MODE_PRIVATE)

    var sessionUserId: String?
        get() = prefs.getString(KEY_USER, null)
        set(value) = prefs.edit().putString(KEY_USER, value).apply()

    var sessionCoupleId: String?
        get() = prefs.getString(KEY_COUPLE, null)
        set(value) = prefs.edit().putString(KEY_COUPLE, value).apply()

    var onboardingComplete: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDED, value).apply()

    var backendMode: BackendMode
        get() = runCatching { BackendMode.valueOf(prefs.getString(KEY_BACKEND_MODE, null) ?: "") }
            .getOrDefault(if (defaultApiBaseUrl.isBlank()) BackendMode.LOCAL else BackendMode.REMOTE)
        set(value) = prefs.edit().putString(KEY_BACKEND_MODE, value.name).apply()

    var backendBaseUrl: String
        get() = prefs.getString(KEY_BASE_URL, null) ?: defaultApiBaseUrl
        set(value) = prefs.edit().putString(KEY_BASE_URL, value.trim()).apply()

    /** SEC-03: the bearer token is AES/GCM-encrypted at rest (Android Keystore); plaintext legacy values still read. */
    var backendToken: String
        get() = TokenCipher.decrypt(prefs.getString(KEY_TOKEN, "").orEmpty())
        set(value) = prefs.edit().putString(KEY_TOKEN, TokenCipher.encrypt(value.trim())).apply()

    var mapTileUrl: String
        get() = prefs.getString(KEY_TILE_URL, null) ?: defaultMapTileUrl
        set(value) = prefs.edit().putString(KEY_TILE_URL, value.trim()).apply()

    var weatherMode: WeatherMode
        get() = runCatching { WeatherMode.valueOf(prefs.getString(KEY_WEATHER, null) ?: "") }
            .getOrDefault(WeatherMode.MOCK)
        set(value) = prefs.edit().putString(KEY_WEATHER, value.name).apply()

    var themeMode: ThemeMode
        get() = runCatching { ThemeMode.valueOf(prefs.getString(KEY_THEME, null) ?: "") }
            .getOrDefault(ThemeMode.SYSTEM)
        set(value) = prefs.edit().putString(KEY_THEME, value.name).apply()

    var notifyCheckIn: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_CHECKIN, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_CHECKIN, value).apply()

    var notifyPlaces: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_PLACES, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_PLACES, value).apply()

    /**
     * "Cycle reminders" switch (gap C1.7). Default **true**, matching the other local reminder
     * toggles; nothing is posted until a period start exists, so the default is not noisy.
     */
    var notifyCycle: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_CYCLE, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_CYCLE, value).apply()

    /**
     * ISO date (`yyyy-MM-dd`) of the last **delivered** cycle reminder, or `null` when none was
     * ever posted. The receiver uses it to enforce at most one notification per day; the value
     * is cleared with the rest of the preferences by [clearAll].
     */
    var cycleReminderLastDate: String?
        get() = prefs.getString(KEY_CYCLE_REMINDER_LAST, null)
        set(value) = prefs.edit().putString(KEY_CYCLE_REMINDER_LAST, value).apply()

    var analyticsEnabled: Boolean
        get() = prefs.getBoolean(KEY_ANALYTICS, false)
        set(value) = prefs.edit().putBoolean(KEY_ANALYTICS, value).apply()

    var locationSharing: Boolean
        get() = prefs.getBoolean(KEY_SHARE_LOCATION, false)
        set(value) = prefs.edit().putBoolean(KEY_SHARE_LOCATION, value).apply()

    // ------------------------------------------------------- relay sync (v1.1)
    // Default-off: a fresh install makes no relay request (G §4.9). The token is encrypted at
    // rest with the same TokenCipher alias as the backend token.
    var syncRelayEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_RELAY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_RELAY_ENABLED, value).apply()

    var syncRelayUrl: String
        get() = prefs.getString(KEY_SYNC_RELAY_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_RELAY_URL, value.trim()).apply()

    var syncRelayToken: String
        get() = TokenCipher.decrypt(prefs.getString(KEY_SYNC_RELAY_TOKEN, "").orEmpty())
        set(value) = prefs.edit().putString(KEY_SYNC_RELAY_TOKEN, TokenCipher.encrypt(value.trim())).apply()

    // ------------------------------------------------------------- app lock (v3)

    /**
     * "App lock" toggle. Only ever set to true after
     * [com.pairspace.app.features.security.AppLock.isAvailable] proved that biometrics or a
     * device credential is enrolled; [clearAppLock] drops it together with the unlock state.
     */
    var appLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_APP_LOCK, false)
        set(value) = prefs.edit().putBoolean(KEY_APP_LOCK, value).apply()

    /** Epoch ms of the last successful unlock; 0 when this install never unlocked. */
    var appLockUnlockedAtMs: Long
        get() = prefs.getLong(KEY_APP_LOCK_UNLOCKED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_APP_LOCK_UNLOCKED_AT, value).apply()

    /** Epoch ms when the app last left the foreground; 0 while it has not been backgrounded. */
    var appLockBackgroundedAtMs: Long
        get() = prefs.getLong(KEY_APP_LOCK_BACKGROUNDED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_APP_LOCK_BACKGROUNDED_AT, value).apply()

    /**
     * H-3/M-4: how long the app may sit in the background before the gate re-prompts. Only the
     * documented choices are accepted ([AppLockGrace]); anything else falls back to the default.
     */
    var appLockGraceSeconds: Int
        get() = AppLockGrace.normalize(prefs.getInt(KEY_APP_LOCK_GRACE, AppLockGrace.DEFAULT_SECONDS))
        set(value) = prefs.edit().putInt(KEY_APP_LOCK_GRACE, AppLockGrace.normalize(value)).apply()

    /** Removes the lock together with its unlock/background timestamps (wipe or toggle-off). */
    fun clearAppLock() {
        prefs.edit()
            .remove(KEY_APP_LOCK)
            .remove(KEY_APP_LOCK_UNLOCKED_AT)
            .remove(KEY_APP_LOCK_BACKGROUNDED_AT)
            .apply()
    }

    /** Sign-out also drops the operator credential: a logged-out app holds no token. */
    fun clearSession() {
        prefs.edit().remove(KEY_USER).remove(KEY_COUPLE).remove(KEY_TOKEN).apply()
    }

    /**
     * The allowlisted preferences carried by an encrypted backup (`G §1.9`), as a JSON object.
     * The operator credential and device/session state are deliberately excluded; a future
     * `sync_*` or `backup_*` key is excluded by default because the allowlist is explicit.
     */
    fun backupJson(): org.json.JSONObject {
        val root = org.json.JSONObject()
        for ((key, type) in BackupPrefsAllowlist.BACKUP_ALLOWLIST) {
            if (!prefs.contains(key)) continue
            when (type) {
                "s" -> root.put(key, prefs.getString(key, ""))
                "b" -> root.put(key, prefs.getBoolean(key, false))
                "i" -> root.put(key, prefs.getInt(key, 0))
                "l" -> root.put(key, prefs.getLong(key, 0L))
            }
        }
        return root
    }

    /** Writes the allowlisted preferences from a backup; unknown/invalid entries are ignored. */
    fun restoreBackupJson(json: org.json.JSONObject, appLockAvailable: Boolean) {
        val editor = prefs.edit()
        for ((key, type) in BackupPrefsAllowlist.BACKUP_ALLOWLIST) {
            if (!json.has(key)) continue
            when (type) {
                "s" -> editor.putString(key, json.optString(key, ""))
                "b" -> editor.putBoolean(key, json.optBoolean(key, false))
                "i" -> editor.putInt(key, json.optInt(key, 0))
                "l" -> editor.putLong(key, json.optLong(key, 0L))
            }
        }
        editor.apply()
        // A restored lock that this device cannot authenticate would lock the user out.
        if (!appLockAvailable && prefs.getBoolean(KEY_APP_LOCK, false)) {
            clearAppLock()
        }
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val KEY_USER = "session_user"
        private const val KEY_COUPLE = "session_couple"
        private const val KEY_ONBOARDED = "onboarding_complete"
        private const val KEY_BACKEND_MODE = "backend_mode"
        private const val KEY_BASE_URL = "backend_base_url"
        private const val KEY_TOKEN = "backend_token"
        private const val KEY_TILE_URL = "map_tile_url"
        private const val KEY_WEATHER = "weather_mode"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_NOTIFY_CHECKIN = "notify_checkin"
        private const val KEY_NOTIFY_PLACES = "notify_places"
        private const val KEY_NOTIFY_CYCLE = "notify_cycle"
        private const val KEY_CYCLE_REMINDER_LAST = "cycle_reminder_last_date"
        private const val KEY_ANALYTICS = "analytics_enabled"
        private const val KEY_SHARE_LOCATION = "share_location"
        private const val KEY_SYNC_RELAY_ENABLED = "sync_relay_enabled"
        private const val KEY_SYNC_RELAY_URL = "sync_relay_url"
        private const val KEY_SYNC_RELAY_TOKEN = "sync_relay_token"
        private const val KEY_APP_LOCK = "app_lock_enabled"
        private const val KEY_APP_LOCK_UNLOCKED_AT = "app_lock_unlocked_at"
        private const val KEY_APP_LOCK_BACKGROUNDED_AT = "app_lock_backgrounded_at"
        private const val KEY_APP_LOCK_GRACE = "app_lock_grace_seconds"

        private val defaultApiBaseUrl: String
            get() = runCatching { com.pairspace.app.BuildConfig.DEFAULT_API_BASE_URL }.getOrDefault("")
        private val defaultMapTileUrl: String
            get() = runCatching { com.pairspace.app.BuildConfig.DEFAULT_MAP_TILE_URL }.getOrDefault("")
    }
}

/** Keys carried by a backup; the value is one of "s" (string), "b" (boolean), "i" (int), "l" (long). */
internal object BackupPrefsAllowlist {
    val BACKUP_ALLOWLIST: Map<String, String> = linkedMapOf(
        "session_user" to "s",
        "session_couple" to "s",
        "onboarding_complete" to "b",
        "backend_mode" to "s",
        "backend_base_url" to "s",
        "map_tile_url" to "s",
        "weather_mode" to "s",
        "theme_mode" to "s",
        "notify_checkin" to "b",
        "notify_places" to "b",
        "notify_cycle" to "b",
        "cycle_reminder_last_date" to "s",
        "analytics_enabled" to "b",
        "share_location" to "b",
        "app_lock_enabled" to "b",
        "app_lock_grace_seconds" to "i",
    )
}


