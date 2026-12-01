// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.security

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import com.pairspace.app.App
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.InboxKind
import java.util.Collections
import java.util.WeakHashMap

/**
 * Screenshot detection for private screens (API 34+).
 *
 * Android 14 added `Activity.registerScreenCaptureCallback`; when a screenshot of this app's
 * window is taken, the callback fires and this helper shows "Screenshot detected" and records
 * an inbox note. Older releases have no such API: [install] returns `false` and the screen
 * simply does nothing extra.
 *
 * Policy (D2 fix): `FLAG_SECURE` is owned by **one** place — `BaseActivity.applyAppLockSecureFlag`
 * — and is set only while the app lock is enabled. Private screens no longer set it
 * unconditionally, so:
 *  - app lock **on**  → the window cannot be captured; the platform never invokes the callback,
 *    and [install] legitimately skips registration ([isWindowSecure]);
 *  - app lock **off** → the screen is capturable but observed: [install] registers and the user
 *    gets the notice + inbox note above.
 *
 * Install **after** the window flags are settled. The idempotent call site is `onResume`
 * (BaseActivity re-applies the app-lock flag in its `onResume`), replacing the old
 * `onCreate`-before-`setFlags` call in `ChatActivity` that registered a callback on a window
 * that then became uncapturable — a dead registration — and the `MemoryDetailActivity` call
 * that ran after `FLAG_SECURE` and was therefore refused.
 *
 * Requires the normal permission `android.permission.DETECT_SCREEN_CAPTURE` (declared in the
 * manifest). It is never requested at runtime — it is granted at install time.
 *
 * One-line integration (owned by the screen owner, not by security):
 * ```
 * override fun onResume() { super.onResume(); ScreenCaptureGuard.install(this) }
 * ```
 * A screen that wants its own handling passes a callback:
 * ```
 * ScreenCaptureGuard.install(this) { hidePreview() }
 * ```
 */
object ScreenCaptureGuard {

    /** Message shown to the user and stored in the inbox. */
    const val NOTICE = "Screenshot detected"

    /**
     * Activity instances that already have a live registration. Weak keys: a destroyed activity
     * must not be retained by this helper. All access is on the main thread (lifecycle callbacks).
     */
    private val registered: MutableSet<Activity> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Activity, Boolean>()))

    /**
     * Registers the capture callback when the platform supports it. Returns `true` when the
     * screen is being observed **by this call**. Never throws: a guarded failure means "not
     * detectable here".
     *
     * Returns `false` when the window is already secure (see the class doc) or when this
     * activity instance is already registered — [install] is idempotent, so calling it from
     * `onResume` on every resume is safe.
     */
    fun install(activity: Activity, onCapture: () -> Unit = {}): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (isWindowSecure(activity)) return false
        if (!registered.add(activity)) return false
        return runCatching {
            activity.registerScreenCaptureCallback(activity.mainExecutor) {
                runCatching { onCapture() }
                    .onFailure { Logx.w("Screen capture callback failed", it) }
                notifyUser(activity)
            }
            true
        }.onFailure {
            // Leave the instance unmarked so a later resume can retry.
            registered.remove(activity)
            Logx.w("Screen capture detection is unavailable on this device", it)
        }.getOrDefault(false)
    }

    /** True while this activity instance has a registered screen-capture callback. */
    fun isInstalled(activity: Activity): Boolean = registered.contains(activity)

    /** True when the activity window is already `FLAG_SECURE` or the app lock covers it. */
    private fun isWindowSecure(activity: Activity): Boolean = runCatching {
        val flagSet =
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        val appLocked = (activity.applicationContext as? App)?.settings?.appLockEnabled == true
        flagSet || appLocked
    }.getOrDefault(false)

    /** True when this device can report screenshots at all (API 34+). */
    fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /**
     * Shows the toast and stores the inbox note; used by [install] and by custom call sites.
     * L-5: the SQLite insert runs on [App.io] — the capture callback arrives on the main
     * executor and must not block the UI thread.
     */
    fun notifyUser(activity: Activity) {
        runCatching { Toast.makeText(activity, NOTICE, Toast.LENGTH_SHORT).show() }
        val app = activity.applicationContext as? App ?: return
        runCatching {
            app.io.execute {
                runCatching {
                    app.repos.addInbox(
                        NOTICE,
                        "A screenshot of a private screen was taken on this device.",
                        InboxKind.SYSTEM,
                    )
                }.onFailure { Logx.w("Could not record the screenshot notice", it) }
            }
        }.onFailure { Logx.w("Could not schedule the screenshot notice", it) }
    }
}


