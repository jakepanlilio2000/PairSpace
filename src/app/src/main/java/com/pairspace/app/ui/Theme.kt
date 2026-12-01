// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager
import com.pairspace.app.App
import com.pairspace.app.R
import com.pairspace.app.data.BackendMode
import com.pairspace.app.data.ThemeMode
import com.pairspace.app.features.security.AppLock

/** A restrained warm palette: cream paper, terracotta ink, dusty rose. */
data class Palette(
    val background: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val ink: Int,
    val inkSoft: Int,
    val inkFaint: Int,
    val primary: Int,
    val primaryDark: Int,
    val accent: Int,
    val line: Int,
    val success: Int,
    val sky: Int,
    val onPrimary: Int,
    /**
     * Photo-crop overlay colours. These are deliberately identical in both palettes: the
     * overlay sits on top of arbitrary photo pixels, not on an app surface, so its contrast
     * must be relative to image content (dim outside / white border+grid inside) rather than
     * to the light/dark theme. They are palette tokens so the cropper never hardcodes colours
     * (AGENTS §6, gap-2 B item G-B9).
     */
    val cropScrim: Int,
    val cropBorder: Int,
    val cropGrid: Int,
    // --- Colour overhaul: sunset identity + per-domain accents ---
    val heroStart: Int = primary,
    val heroEnd: Int = primaryDark,
    val onHero: Int = onPrimary,
    val accent2: Int = primary,
    val accent3: Int = primary,
    val accent4: Int = accent,
    val cardTint: Int = surfaceAlt,
    val glow: Int = 0x22000000,
    val isDark: Boolean,
)

object Palettes {
    val light = Palette(
        background = 0xFFFFF8F2.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfaceAlt = 0xFFF7E4DC.toInt(),
        ink = 0xFF241D1A.toInt(),
        inkSoft = 0xFF6B5B54.toInt(),
        // D-07: was #9C8B84 (3.10:1 on cream). #75625B measures 5.63:1 on cream, 5.95:1 on
        // white and 4.44:1 on the rose surface, so 11-13 sp meta text now clears WCAG AA.
        inkFaint = 0xFF75625B.toInt(),
        primary = 0xFFB4553F.toInt(),
        primaryDark = 0xFF8E3F2E.toInt(),
        accent = 0xFFE9A178.toInt(),
        // Q-12: was #EDE0D8 (1.23:1) — field outlines and dividers were invisible.
        line = 0xFFCBB4A4.toInt(),
        success = 0xFF4F7A5B.toInt(),
        sky = 0xFF6E93A6.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        cropScrim = 0x99000000.toInt(),
        cropBorder = 0xFFFFFFFF.toInt(),
        cropGrid = 0x66FFFFFF,
        heroStart = 0xFFC14022.toInt(),
        heroEnd = 0xFF9E2B5E.toInt(),
        onHero = 0xFFFFFFFF.toInt(),
        accent2 = 0xFF17807E.toInt(),
        accent3 = 0xFF6C55D9.toInt(),
        accent4 = 0xFFC98A12.toInt(),
        cardTint = 0xFFFFF2EA.toInt(),
        glow = 0x33B4553F.toInt(),
        isDark = false,
    )

    val dark = Palette(
        background = 0xFF1B1614.toInt(),
        surface = 0xFF262019.toInt(),
        surfaceAlt = 0xFF332720.toInt(),
        ink = 0xFFF6EDE6.toInt(),
        inkSoft = 0xFFC9B8AE.toInt(),
        // D-07: was #93837A (4.43:1 on cards). #9F9086 measures 5.30:1 on surface, 5.90:1 on bg.
        inkFaint = 0xFF9F9086.toInt(),
        primary = 0xFFE9A178.toInt(),
        primaryDark = 0xFFF2C0A3.toInt(),
        accent = 0xFFB4553F.toInt(),
        // Q-12: was #3B302A (1.26:1 on cards).
        line = 0xFF524238.toInt(),
        success = 0xFF8FB89A.toInt(),
        sky = 0xFF9FBECD.toInt(),
        onPrimary = 0xFF231A16.toInt(),
        cropScrim = 0x99000000.toInt(),
        cropBorder = 0xFFFFFFFF.toInt(),
        cropGrid = 0x66FFFFFF,
        heroStart = 0xFFFF8A5C.toInt(),
        heroEnd = 0xFFDD5B96.toInt(),
        onHero = 0xFF2A1512.toInt(),
        accent2 = 0xFF5CC8C3.toInt(),
        accent3 = 0xFFAE9CFF.toInt(),
        accent4 = 0xFFF0C24E.toInt(),
        cardTint = 0xFF2B211C.toInt(),
        glow = 0x66000000,
        isDark = true,
    )
}

object ThemeManager {
    fun palette(context: Context): Palette {
        val app = context.applicationContext as App
        val mode = app.settings.themeMode
        val systemDark = (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return when (mode) {
            ThemeMode.LIGHT -> Palettes.light
            ThemeMode.DARK -> Palettes.dark
            ThemeMode.SYSTEM -> if (systemDark) Palettes.dark else Palettes.light
        }
    }

    /** Applies window chrome to match the palette. Call before or right after setContentView. */
    fun applyWindow(activity: Activity, palette: Palette) {
        val window: Window = activity.window
        window.statusBarColor = palette.background
        window.navigationBarColor = palette.background
        // Q-09: the navigation-bar icons were never updated, unlike the status bar.
        // Q-10 (theme debt): systemUiVisibility is deprecated — prefer the insets controller.
        // IMPORTANT: `window.insetsController` throws internally when the decor view has not
        // been installed yet (observed as an NPE on API 37 from onCreate). Touching
        // `window.decorView` first installs the decor, and a posted retry covers the case
        // where the controller is still null during the first frame.
        val decorView = window.decorView
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lightAppearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            fun applyAppearance() {
                runCatching {
                    decorView.windowInsetsController?.setSystemBarsAppearance(
                        if (palette.isDark) 0 else lightAppearance,
                        lightAppearance,
                    )
                }
            }
            applyAppearance()
            decorView.post { applyAppearance() }
        } else {
            @Suppress("DEPRECATION")
            val lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            val current = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                if (palette.isDark) current and lightFlags.inv() else current or lightFlags
        }
        window.setBackgroundDrawableResource(
            if (palette.isDark) R.color.ink else R.color.cream
        )
    }

    fun applyTheme(activity: Activity) {
        val palette = palette(activity)
        applyWindow(activity, palette)
    }

    /**
     * Q-08: the XML theme was always `Material.Light`, so framework widgets (Switch,
     * AlertDialog, DatePicker, selection handles) stayed light in the in-app dark theme.
     * Switching the activity theme before `super.onCreate` fixes that for every screen.
     */
    fun platformThemeRes(context: Context): Int =
        if (palette(context).isDark) R.style.Theme_PairSpace_Dark else R.style.Theme_PairSpace
}

/** Shared base for every screen: wiring, palette, background and small helpers. */
abstract class BaseActivity : Activity() {
    protected val app: App get() = application as App
    protected val repos get() = app.repos
    protected val settings get() = app.settings
    protected val providers get() = app.providers

    protected lateinit var palette: Palette
        private set

    /** The palette the current view tree was built from (Q-02 mixed-palette guard). */
    private var builtWithPalette: Palette? = null

    /** Set when `onResume` asked the framework to refresh this screen after a theme change. */
    private var themeChangeRequested = false

    /**
     * The splash screen draws its own branded window background from the manifest, so it
     * must not have the palette theme pushed over the top of it.
     */
    protected open val usePalettePlatformTheme: Boolean get() = true

    override fun onCreate(savedInstanceState: Bundle?) {
        if (usePalettePlatformTheme) {
            setTheme(ThemeManager.platformThemeRes(this))
        }
        super.onCreate(savedInstanceState)
        applyAppLockSecureFlag()
    }

    /**
     * H-2: an app-locked session must not be capturable. `FLAG_SECURE` on the window makes the
     * recents task snapshot blank and blocks screenshots on **every** screen from one place, so
     * the per-screen copies are only belt-and-braces. The flag is removed again when the user
     * turns the lock off (the window is re-created anyway, this keeps it deterministic).
     */
    private fun applyAppLockSecureFlag() {
        runCatching {
            val enabled = settings.appLockEnabled
            if (enabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyAppLockSecureFlag()
        // H-3: maintain the background anchor and re-check the gate on every resume; the
        // AppLock helper debounces so an in-app screen change is not a background event.
        runCatching { AppLock.onScreenResumed(this) }
        val current = ThemeManager.palette(this)
        if (::palette.isInitialized && builtWithPalette != null && current != builtWithPalette) {
            // Q-02: the theme changed while this screen sat in the back stack. Every view
            // (and the captured `Ui` helper) still uses the old palette, which mixes
            // near-white ink onto white cards. Refreshing the screen is the only safe fix.
            palette = current
            builtWithPalette = current
            themeChangeRequested = true
            recreate()
            return
        }
        palette = current
        ThemeManager.applyWindow(this, palette)
    }

    override fun onPause() {
        // H-3: the last screen to pause stamps the background time (debounced in AppLock).
        runCatching { AppLock.onScreenPaused(this) }
        super.onPause()
    }

    /** True while this instance is being thrown away for a palette change. */
    protected fun themeChangePending(): Boolean = themeChangeRequested

    /** True when the activity can no longer be touched safely from an async callback. */
    protected fun isGone(): Boolean = isFinishing || isDestroyed

    protected fun initialisePalette() {
        palette = ThemeManager.palette(this)
        builtWithPalette = palette
        ThemeManager.applyWindow(this, palette)
    }

    protected fun runIo(block: () -> Unit) {
        app.io.execute(block)
    }

    protected fun runOnUi(block: () -> Unit) {
        runOnUiThread(block)
    }

    protected fun backendIsRemote(): Boolean = settings.backendMode == BackendMode.REMOTE
}






