// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.security

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.pairspace.app.App
import com.pairspace.app.core.Logx
import com.pairspace.app.data.AppLockGrace
import com.pairspace.app.features.main.MainActivity
import com.pairspace.app.features.onboarding.WelcomeActivity
import com.pairspace.app.features.splash.SplashActivity
import java.security.KeyStore
import java.util.Collections
import java.util.WeakHashMap
import javax.crypto.KeyGenerator

/**
 * App lock (feature item 9): a biometric prompt with a device-credential fallback.
 *
 * Design notes
 * ------------
 * - Framework APIs only: `android.hardware.biometrics.BiometricPrompt` (API 28+) and
 *   `android.hardware.biometrics.BiometricManager` (API 29+, matches minSdk 29). The
 *   `KeyguardManager` supplies the availability check (`isDeviceSecure`) and the
 *   device-credential fallback (`createConfirmDeviceCredentialIntent`).
 * - The lock is opt-in (Settings → "App lock"). It can only be switched on when a biometric or
 *   a device credential is enrolled; otherwise the toggle explains why and stays off. Switching
 *   it **off** requires a fresh authentication (H-1): [confirmAction] is the prompt the Settings
 *   toggle uses, and [disable] is only reached from its success callback.
 * - A dedicated Keystore alias (`pairspace.applock.v1`) is created when the lock is enabled and
 *   deleted by the full wipe, so a wiped install cannot inherit a lock configuration.
 * - Cold start is gated from [installGate]'s `onActivityStarted`; the re-lock check runs in
 *   `BaseActivity.onResume` via [onScreenResumed]. The background timestamp is anchored in
 *   `BaseActivity.onPause` via [onScreenPaused] and only when the last app screen really went
 *   away (a short debounce swallows in-app transitions), so continuous foreground use never
 *   re-prompts (H-3, formerly M-1's bogus anchor in `AppLockActivity.finish()`).
 * - The grace window comes from [AppLockGrace] / `SettingsStore.appLockGraceSeconds` (30 s
 *   default; 30 s / 1 min / 5 min in Settings).
 * - The prompt never runs on a background thread; it is created with the activity's main
 *   executor and a [CancellationSignal] is kept so a finished screen cannot leak a dialog.
 */
object AppLock {

    /** Default re-lock delay; the live value is `settings.appLockGraceSeconds`. */
    const val RESUME_GRACE_MS = 30_000L

    /** H-3: a pause/resume pair closer than this is an in-app transition, not a background. */
    private const val BACKGROUND_DEBOUNCE_MS = 500L

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "pairspace.applock.v1"
    private const val TAG = "AppLock"

    /** Set once a prompt has been shown for the current gate; prevents stacked prompts. */
    private var gateInFlight = false

    /** True for the lifetime of this process once the user authenticated. */
    private var unlockedThisProcess = false

    private val gateHandler = Handler(Looper.getMainLooper())

    /**
     * App screens currently resumed. A set (not a counter) because an activity that finishes in
     * `onCreate` never gets `onPause`, and a drifting counter would fail open by never stamping
     * the background time.
     */
    private val resumedScreens: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private var appRef: App? = null

    /** Callbacks for [confirmAction] when the prompt falls back to the platform credential UI. */
    private var pendingActionSuccess: (() -> Unit)? = null
    private var pendingActionFailure: (() -> Unit)? = null

    /** Stamps the background time only if no screen resumed during the debounce window. */
    private val stampBackground = Runnable {
        if (resumedScreens.isNotEmpty()) return@Runnable
        val app = appRef ?: return@Runnable
        if (!app.settings.appLockEnabled) return@Runnable
        app.settings.appLockBackgroundedAtMs = nowMs()
    }

    // ---------------------------------------------------------------- availability

    /** True when biometrics are enrolled or the device has a secure lock screen. */
    fun isAvailable(context: Context): Boolean = hasBiometric(context) || hasDeviceCredential(context)

    /** True when at least one biometric is enrolled (BIOMETRIC_WEAK or stronger). */
    fun hasBiometric(context: Context): Boolean {
        val manager = context.getSystemService(Context.BIOMETRIC_SERVICE) as? BiometricManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                    BiometricManager.BIOMETRIC_SUCCESS
            } else {
                // API 29 has the no-argument query only; the nested Authenticators type is API 30+.
                @Suppress("DEPRECATION")
                manager.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
            }
        }.getOrDefault(false)
    }

    /** True when a screen lock (PIN, pattern, password) is configured. */
    fun hasDeviceCredential(context: Context): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return runCatching { keyguard.isDeviceSecure }.getOrDefault(false)
    }

    /** Human explanation for the Settings toggle when [isAvailable] is false. */
    fun unavailableMessage(): String =
        "No fingerprint, face or screen lock is set up on this device. Add one in system " +
            "settings first, then turn on app lock."

    // ------------------------------------------------------------------ toggling

    /**
     * Turns the lock on. Returns false (and changes nothing) when the device has no enrolled
     * credential, so the toggle can never leave the user locked out of their own data.
     */
    fun enable(context: Context): Boolean {
        val app = context.applicationContext as? App ?: return false
        if (!isAvailable(context)) return false
        ensureKeyAlias()
        app.settings.appLockUnlockedAtMs = nowMs()
        app.settings.appLockBackgroundedAtMs = 0L
        app.settings.appLockEnabled = true
        unlockedThisProcess = true
        return true
    }

    /** Turns the lock off and forgets its unlock state. */
    fun disable(context: Context) {
        val app = context.applicationContext as? App ?: return
        app.settings.clearAppLock()
        unlockedThisProcess = true
    }

    // --------------------------------------------------------------------- gating

    /**
     * Registers the cold-start / resume gate. Called once from [App.onCreate]; every activity
     * start goes through it, so the lock screen is shown before private content is usable.
     */
    fun installGate(app: App) {
        appRef = app
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                // H-3: cold start / return-from-background gate, before the screen is drawn.
                gateIfNeeded(activity)
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * H-3: `BaseActivity.onResume` calls this. It maintains the app-wide resumed-screen count
     * (so an in-app transition is not mistaken for backgrounding) and re-checks the gate.
     */
    fun onScreenResumed(activity: Activity) {
        appRef = activity.applicationContext as? App
        resumedScreens.add(activity)
        gateHandler.removeCallbacks(stampBackground)
        gateIfNeeded(activity)
    }

    /**
     * H-3: `BaseActivity.onPause` calls this. When the last app screen pauses, the background
     * timestamp is stamped after a short debounce — a screen-to-screen transition resumes a new
     * activity within the window and cancels the stamp, so continuous foreground use never
     * re-prompts (the old `onActivityStopped` anchor fired on `AppLockActivity.finish()`).
     */
    fun onScreenPaused(activity: Activity) {
        appRef = activity.applicationContext as? App
        resumedScreens.remove(activity)
        if (resumedScreens.isNotEmpty()) return
        val app = appRef ?: return
        if (!app.settings.appLockEnabled) return
        gateHandler.removeCallbacks(stampBackground)
        gateHandler.postDelayed(stampBackground, BACKGROUND_DEBOUNCE_MS)
    }

    /**
     * Shows the gate when the current screen must not be usable without authentication.
     * Shared by `onActivityStarted` (cold start) and `onScreenResumed` (re-lock).
     */
    private fun gateIfNeeded(activity: Activity) {
        val app = activity.applicationContext as? App ?: return
        if (!app.settings.appLockEnabled) return
        if (activity is AppLockActivity) return
        // Splash is the launcher and immediately starts the next screen; gating it would put the
        // lock *below* that screen. The first real screen is gated instead.
        if (activity is SplashActivity) return
        // Onboarding has no private data yet; do not interrupt it with a lock.
        if (app.settings.sessionUserId == null) return
        // A device whose screen lock was removed cannot authenticate: never trap the user.
        if (!hasDeviceCredential(activity)) {
            app.settings.clearAppLock()
            return
        }
        if (!shouldGateNow(app)) {
            // Still inside the grace window: close the background episode so staying in the
            // foreground afterwards cannot trip the timer on a later screen change.
            if (app.settings.appLockBackgroundedAtMs > 0L) {
                app.settings.appLockUnlockedAtMs = nowMs()
                app.settings.appLockBackgroundedAtMs = 0L
            }
            return
        }
        if (gateInFlight) return
        gateInFlight = true
        launchLockScreen(activity)
    }

    /** True when the gate should interrupt the activity about to be shown. */
    private fun shouldGateNow(app: App): Boolean {
        if (!unlockedThisProcess) return true
        val backgroundedAt = app.settings.appLockBackgroundedAtMs
        if (backgroundedAt <= 0L) return false
        // Authenticated after the app went to the background: still valid.
        if (app.settings.appLockUnlockedAtMs >= backgroundedAt) return false
        return nowMs() - backgroundedAt > graceMs(app)
    }

    /** H-3/M-4: the configured re-lock window in ms (30 s default). */
    private fun graceMs(app: App): Long =
        AppLockGrace.normalize(app.settings.appLockGraceSeconds) * 1_000L

    private fun launchLockScreen(activity: Activity) {
        val intent = Intent(activity, AppLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        val started = runCatching {
            activity.startActivity(intent)
            true
        }.getOrElse { false }
        if (started) return
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.applicationContext.startActivity(intent)
        }.onFailure {
            gateInFlight = false
            Logx.w("Could not show the app lock screen", it)
        }
    }

    /**
     * One-line integration for a screen that wants to gate its own `onResume`:
     * `AppLock.requireUnlock(this) { loadPrivateContent() }`.
     *
     * Calls [onSuccess] immediately when the lock is off or a fresh unlock is still valid;
     * otherwise shows the prompt. When the user cancels, the screen is finished rather than
     * left showing content that was loaded before the app went to the background.
     */
    fun requireUnlock(activity: Activity, onSuccess: () -> Unit) {
        val app = activity.applicationContext as? App
        if (app == null || !app.settings.appLockEnabled) {
            onSuccess()
            return
        }
        if (isUnlockedNow(app)) {
            onSuccess()
            return
        }
        if (gateInFlight) return
        gateInFlight = true
        prompt(activity, onSuccess) {
            runCatching { activity.finish() }
        }
    }

    /** True when this process authenticated and the app has not been backgrounded since. */
    fun isUnlockedNow(app: App): Boolean {
        if (!unlockedThisProcess) return false
        val backgroundedAt = app.settings.appLockBackgroundedAtMs
        if (backgroundedAt <= 0L) return true
        if (app.settings.appLockUnlockedAtMs >= backgroundedAt) return true
        return nowMs() - backgroundedAt <= graceMs(app)
    }

    /**
     * H-1: authentication before a sensitive in-app action (turning the app lock off). Unlike
     * [requireUnlock] this never finishes the calling screen: [onFailure] runs when the user
     * cancels, and the caller keeps the feature ON. Returns `false` when the device has no
     * biometric or credential enrolled at all, so the caller can explain why.
     */
    fun confirmAction(
        activity: Activity,
        onSuccess: () -> Unit,
        onFailure: (() -> Unit)? = null,
    ): Boolean {
        if (!isAvailable(activity)) {
            onFailure?.invoke()
            return false
        }
        if (gateInFlight) return false
        gateInFlight = true
        pendingActionSuccess = onSuccess
        pendingActionFailure = onFailure
        promptAction(activity)
        return true
    }

    /** Prompt for [confirmAction]; a device-credential fallback routes through onActivityResult. */
    private fun promptAction(activity: Activity) {
        val built = runCatching { buildPrompt(activity) }.getOrNull()
        if (built == null) {
            if (!launchDeviceCredential(activity)) finishAction(false)
            return
        }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                onUnlocked(activity)
                finishAction(true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                Logx.d("$TAG: action authentication ended ($errorCode) ${errString ?: ""}")
                finishAction(false)
            }
        }
        runCatching { built.authenticate(CancellationSignal(), activity.mainExecutor, callback) }
            .onFailure {
                Logx.w("Could not start the action authentication prompt", it)
                if (!launchDeviceCredential(activity)) finishAction(false)
            }
    }

    /** Resolves [confirmAction]: exactly one of its callbacks runs, always on the main thread. */
    private fun finishAction(success: Boolean) {
        val onSuccess = pendingActionSuccess
        val onFailure = pendingActionFailure
        pendingActionSuccess = null
        pendingActionFailure = null
        gateInFlight = false
        if (success) onSuccess?.invoke() else onFailure?.invoke()
    }

    /** Routes the platform device-credential result for [confirmAction] (Settings toggle). */
    fun onActionCredentialResult(activity: Activity, resultCode: Int) {
        if (resultCode == Activity.RESULT_OK) onUnlocked(activity)
        finishAction(resultCode == Activity.RESULT_OK)
    }

    // --------------------------------------------------------------- lock screen

    /** Shows the biometric/credential prompt. Exactly one of the callbacks runs. */
    fun prompt(
        activity: Activity,
        onSuccess: () -> Unit,
        onFailure: (() -> Unit)? = null,
    ) {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val biometricsEnrolled = hasBiometric(activity)
        if (!biometricsEnrolled && keyguard?.isDeviceSecure != true) {
            // Nothing can authenticate the user; never trap them behind an impossible prompt.
            gateInFlight = false
            onFailure?.invoke()
            return
        }
        val built = runCatching { buildPrompt(activity) }.getOrNull()
        if (built == null) {
            // BiometricPrompt unavailable: fall back to the platform device-credential screen.
            if (!launchDeviceCredential(activity)) {
                gateInFlight = false
                onFailure?.invoke()
            }
            return
        }
        val signal = CancellationSignal()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                gateInFlight = false
                onUnlocked(activity)
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                Logx.d("$TAG: authentication ended ($errorCode) ${errString ?: ""}")
                gateInFlight = false
                onFailure?.invoke()
            }
        }
        runCatching { built.authenticate(signal, activity.mainExecutor, callback) }
            .onFailure {
                gateInFlight = false
                Logx.w("Could not start the biometric prompt", it)
                if (!launchDeviceCredential(activity)) onFailure?.invoke()
            }
    }

    private fun buildPrompt(activity: Activity): BiometricPrompt {
        val builder = BiometricPrompt.Builder(activity)
            .setTitle("PairSpace is locked")
            .setSubtitle("Unlock to see your private data")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
        } else {
            // API 29: the deprecated flag is the only way to allow the device credential.
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        return builder.build()
    }

    /** Platform device-credential confirmation; the caller routes the result back. */
    fun launchDeviceCredential(activity: Activity): Boolean {
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        if (keyguard.isDeviceSecure != true) return false
        val intent = runCatching { keyguard.createConfirmDeviceCredentialIntent(null, null) }.getOrNull()
            ?: return false
        return runCatching {
            activity.startActivityForResult(intent, CREDENTIAL_REQUEST)
            true
        }.getOrDefault(false)
    }

    /** Handles the credential fallback result from [AppLockActivity.onActivityResult]. */
    fun onCredentialResult(activity: Activity, resultCode: Int) {
        if (resultCode == Activity.RESULT_OK) {
            gateInFlight = false
            onUnlocked(activity)
        } else {
            gateInFlight = false
        }
    }

    const val CREDENTIAL_REQUEST = 7_311

    /** Marks the current process unlocked and records the timestamps. */
    fun onUnlocked(context: Context) {
        val app = context.applicationContext as? App
        unlockedThisProcess = true
        app?.settings?.let {
            it.appLockUnlockedAtMs = nowMs()
            it.appLockBackgroundedAtMs = 0L
        }
    }

    /**
     * Called by [AppLockActivity] when the gate screen closes without an unlock. The process
     * must not count as unlocked afterwards, otherwise the 30 s grace window would let a
     * back-dismissed gate be skirted by re-opening the app straight away.
     */
    fun onLockScreenDismissed() {
        gateInFlight = false
        unlockedThisProcess = false
    }

    /** True when [AppLockActivity] is the current gate (used to avoid stacking prompts). */
    fun isGateInFlight(): Boolean = gateInFlight

    // ----------------------------------------------------------------- keystore

    /** Keystore alias that belongs to the lock configuration (deleted by the full wipe). */
    fun ensureKeyAlias() {
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) return
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            generator.generateKey()
        }.onFailure { Logx.w("Could not create the app-lock Keystore alias", it) }
    }

    /** Removes the lock's Keystore entry. Called from the full-wipe path. */
    fun deleteKeyAlias() {
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        }.onFailure { Logx.w("Could not delete the app-lock Keystore alias", it) }
    }

    /** Full reset for the wipe path: keys, preferences and in-memory gate state. */
    fun reset() {
        deleteKeyAlias()
        gateHandler.removeCallbacks(stampBackground)
        pendingActionSuccess = null
        pendingActionFailure = null
        resumedScreens.clear()
        gateInFlight = false
        unlockedThisProcess = false
    }

    /** Entry point used by [AppLockActivity] to decide where to go after a cold-start unlock. */
    fun destination(context: Context): Class<out Activity> {
        val app = context.applicationContext as? App
        return if (app?.repos?.currentUser() != null) MainActivity::class.java else WelcomeActivity::class.java
    }

    private fun nowMs(): Long = System.currentTimeMillis()
}



