// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.ui

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.roundToInt

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
fun Context.sp(value: Float): Float = value * resources.displayMetrics.scaledDensity

fun Context.dpf(value: Float): Float = value * resources.displayMetrics.density

/** Small programmatic design system. Keeps every screen consistent and themeable. */
class Ui(val context: Context, val p: Palette) {

    fun dp(value: Int): Int = context.dp(value)

    private fun rounded(
        fill: Int,
        radiusDp: Float,
        stroke: Int? = null,
        strokeWidthDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dpf(radiusDp)
        setColor(fill)
        if (stroke != null) setStroke(context.dp(strokeWidthDp), stroke)
    }

    private fun pressable(background: GradientDrawable, rippleColor: Int = 0x33FFFFFF): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), background, null)

    /** Q-14: glyph and chip affordances must still offer a 48 dp touch target. */
    fun minTarget(view: View, sizeDp: Int = 48): View {
        view.minimumWidth = dp(sizeDp)
        view.minimumHeight = dp(sizeDp)
        return view
    }

    fun vertical(
        paddingDp: Int = 0,
        background: Int = Color.TRANSPARENT,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
        setBackgroundColor(background)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    fun horizontal(gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            this.gravity = gravity
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    fun text(
        value: CharSequence,
        sizeSp: Float = 15f,
        color: Int = p.ink,
        medium: Boolean = false,
        light: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = when {
            light -> Typeface.create("sans-serif-light", Typeface.NORMAL)
            medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
        includeFontPadding = false
    }

    fun display(value: CharSequence): TextView = text(value, 30f, p.ink, light = true).apply {
        letterSpacing = -0.01f
    }

    fun headline(value: CharSequence): TextView = text(value, 21f, p.ink, medium = true)

    fun body(value: CharSequence): TextView = text(value, 15f, p.inkSoft).apply {
        setLineSpacing(context.dpf(3f), 1f)
    }

    fun label(value: String): TextView =
        text(value.uppercase(Locale.ROOT), 11f, p.inkFaint, medium = true).apply {
            letterSpacing = 0.12f
        }

    fun input(
        hint: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true,
        maxLength: Int? = null,
    ): EditText =
        EditText(context).apply {
            this.hint = hint
            this.inputType = inputType
            isSingleLine = singleLine
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(p.ink)
            setHintTextColor(p.inkFaint)
            // Q-12: a 1 dp `line` border was 1.23:1 and read as flat text. The `inkFaint`
            // stroke is ≥4.9:1 against both surfaces, so the field boundary is visible.
            background = rounded(p.surface, 14f, p.inkFaint, 1)
            setPaddingRelative(dp(16), dp(14), dp(16), dp(14))
            if (maxLength != null) filters = arrayOf(InputFilter.LengthFilter(maxLength))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

    /**
     * Q-24: a field pre-filled from stored settings. Select-all-on-focus means a fresh tap
     * replaces the value instead of inserting in the middle of it (the numeric-field bug's
     * string siblings).
     */
    fun prefilledInput(
        hint: String,
        value: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true,
        maxLength: Int? = null,
    ): EditText = input(hint, inputType, singleLine, maxLength).apply {
        setText(value)
        setSelectAllOnFocus(true)
    }

    fun primaryButton(value: String, onClick: () -> Unit): TextView = button(value, p.primary, p.onPrimary, onClick)

    fun secondaryButton(value: String, onClick: () -> Unit): TextView =
        button(value, p.surfaceAlt, p.primaryDark, onClick)

    fun ghostButton(value: String, onClick: () -> Unit): TextView = button(value, Color.TRANSPARENT, p.primary, onClick)

    /**
     * Single-flight primary button: a second tap while [action] runs is ignored and the
     * button is disabled/visually dimmed. Call the supplied `release` only when the
     * attempt failed, so the user can retry.
     */
    fun submitButton(value: String, action: (release: () -> Unit) -> Unit): TextView =
        submitButton(value, false, action)

    fun submitSecondaryButton(value: String, action: (release: () -> Unit) -> Unit): TextView =
        submitButton(value, true, action)

    private fun submitButton(value: String, secondary: Boolean, action: (release: () -> Unit) -> Unit): TextView {
        val button = if (secondary) secondaryButton(value) {} else primaryButton(value) {}
        var inFlight = false
        button.setOnClickListener {
            if (inFlight) return@setOnClickListener
            inFlight = true
            setSubmitting(button, true)
            action {
                inFlight = false
                setSubmitting(button, false)
            }
        }
        return button
    }

    private fun setSubmitting(button: TextView, submitting: Boolean) {
        button.isEnabled = !submitting
        button.alpha = if (submitting) 0.6f else 1f
    }

    private fun button(value: String, fill: Int, textColor: Int, onClick: () -> Unit): TextView =
        text(value, 16f, textColor, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(15), dp(20), dp(15))
            minimumHeight = dp(48)
            background = pressable(rounded(fill, 16f, if (fill == Color.TRANSPARENT) p.line else null, 1))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    fun card(paddingDp: Int = 18): LinearLayout = vertical(paddingDp, p.surface).apply {
        background = rounded(p.surface, 20f, p.line, 1)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    fun avatar(name: String, hue: Int, sizeDp: Int = 48): TextView {
        val color = Color.HSVToColor(floatArrayOf(hue.toFloat().coerceIn(0f, 360f), 0.32f, 0.82f))
        // Q-13: white on the pastel disc measured 1.70-2.47:1. The pastel always stays
        // light in both palettes, so a fixed dark ink letter clears 8:1 for every hue.
        // (Q-39 folded in: take a whole code point so an emoji initial is not split.)
        return text(firstGlyph(name), (sizeDp / 2.4f), AVATAR_INK, medium = true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                marginEnd = dp(12)
            }
        }
    }

    private fun firstGlyph(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "?"
        val first = trimmed.codePointAt(0)
        return String(Character.toChars(first)).uppercase(Locale.ROOT)
    }

    /**
     * Profile avatar: the cropped photo at [uri] when it exists, otherwise the pastel monogram
     * disc from [avatar]. [uri] is an absolute path in app-private storage (v5 `users.avatar_uri`).
     *
     * The sampled decode and the circular mask run on a shared background worker and are posted
     * back to the holder view, so this stays a one-line call on any screen and never touches a
     * bitmap on the main thread (AGENTS §6). A missing/undecodable file silently keeps the
     * monogram fallback.
     */
    fun avatarImage(uri: String?, name: String, hue: Int, sizeDp: Int = 48): View {
        val size = dp(sizeDp)
        val holder = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
        }
        val fallback = avatar(name, hue, sizeDp).apply {
            layoutParams = FrameLayout.LayoutParams(size, size)
        }
        holder.addView(fallback)
        if (uri.isNullOrBlank()) return holder
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(size, size)
            visibility = View.INVISIBLE
            contentDescription = name
        }
        holder.addView(image)
        holder.tag = uri
        AVATAR_LOADER.execute {
            val circular = runCatching { circularAvatar(uri, size) }.getOrNull()
            holder.post {
                if (holder.tag != uri) {
                    circular?.recycle()
                    return@post
                }
                if (circular != null) {
                    image.setImageBitmap(circular)
                    image.visibility = View.VISIBLE
                    fallback.visibility = View.INVISIBLE
                }
            }
        }
        return holder
    }

    /** Center-crops [path] to a square and masks it to a circle; runs off the UI thread. */
    private fun circularAvatar(path: String, sizePx: Int): Bitmap? {
        if (sizePx <= 0) return null
        val source = ImageDecode.sampled(path, sizePx * 2) ?: return null
        val square = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(square)
        val side = minOf(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        canvas.drawBitmap(
            source,
            Rect(left, top, left + side, top + side),
            Rect(0, 0, sizePx, sizePx),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
        canvas.drawCircle(
            sizePx / 2f,
            sizePx / 2f,
            sizePx / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            },
        )
        if (source !== square) source.recycle()
        return square
    }

    fun chip(value: String, selected: Boolean, onClick: () -> Unit): TextView =
        text(value, 13f, if (selected) p.onPrimary else p.inkSoft, medium = true).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            background = pressable(
                rounded(if (selected) p.primary else p.surfaceAlt, 100f, if (selected) null else p.line, 1)
            )
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { onClick() }
        }

    fun topBar(title: String, onBack: (() -> Unit)? = null): LinearLayout =
        horizontal().apply {
            setPaddingRelative(dp(16), dp(12), dp(16), dp(8))
            if (onBack != null) {
                val back = text("←", 24f, p.ink, medium = true).apply {
                    gravity = Gravity.CENTER
                    setPaddingRelative(dp(8), dp(4), dp(16), dp(4))
                    isClickable = true
                    setOnClickListener { onBack() }
                }
                minTarget(back)
                addView(back)
            }
            addView(text(title, 19f, p.ink, medium = true))
        }

    fun divider(): View = View(context).apply {
        setBackgroundColor(p.line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(10)
            bottomMargin = dp(10)
        }
    }

    fun space(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    /** Fixed-width gap for horizontal rows (never a MATCH_PARENT spacer, which would collapse siblings). */
    fun hgap(widthDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    /** Numeric field that replaces its content when focused, avoiding mid-string insertions. */
    fun numericInput(hint: String, initial: String? = null, maxLength: Int? = null): EditText =
        input(
            hint,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED,
            maxLength = maxLength,
        ).apply {
            if (!initial.isNullOrBlank()) setText(initial)
            setSelectAllOnFocus(true)
        }

    fun empty(message: String): LinearLayout = vertical(24, Color.TRANSPARENT).apply {
        gravity = Gravity.CENTER
        addView(text(message, 15f, p.inkFaint).apply { gravity = Gravity.CENTER })
    }

    fun scroll(content: View): ScrollView = ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(p.background)
        addView(
            content,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun sectionLabel(value: String): TextView = label(value).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(18)
            bottomMargin = dp(8)
        }
    }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun confirm(title: String, message: String, positive: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { dialog, _ ->
                dialog.dismiss()
                onConfirm()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Q-23: the positive button used to dismiss the dialog before the caller validated, so
     * a rejected value threw the whole form away. [validate] now decides whether the dialog
     * closes at all; returning false keeps every typed value on screen.
     */
    fun confirmWithView(
        title: String,
        content: View,
        positive: String,
        onConfirm: () -> Unit,
        validate: () -> Boolean = { true },
    ) {
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(positive, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!validate()) return@setOnClickListener
                onConfirm()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** A full-width tappable row with a title, optional subtitle and trailing chevron. */
    fun row(title: String, subtitle: String? = null, onClick: (() -> Unit)? = null): LinearLayout =
        horizontal().apply {
            setPaddingRelative(dp(18), dp(15), dp(18), dp(15))
            minimumHeight = dp(48)
            addView(
                vertical(0, Color.TRANSPARENT).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(text(title, 16f, p.ink))
                    if (subtitle != null) {
                        addView(text(subtitle, 13f, p.inkFaint).apply {
                            setPaddingRelative(0, dp(3), 0, 0)
                        })
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (onClick != null) {
                addView(text("›", 22f, p.inkFaint))
                isClickable = true
                background = pressable(rounded(p.surface, 0f), 0x14000000)
                setOnClickListener { onClick() }
            }
        }

    private companion object {
        /** Fixed dark ink for the light pastel avatar disc (Q-13); independent of palette. */
        const val AVATAR_INK = 0xFF241D1A.toInt()

        /** Shared single background worker for avatar decodes (small, bounded, off the UI thread). */
        val AVATAR_LOADER: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "avatar-decode").apply { isDaemon = true }
        }
    }
}


