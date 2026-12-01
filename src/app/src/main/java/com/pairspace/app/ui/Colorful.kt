// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Colourful layer on top of [Ui]: amber/sunset gradient surfaces, per-domain accent tints,
 * progress rings and gradient typography. Additive only — the base [Ui] tokens stay the
 * source of truth, so every screen keeps its spacing, contrast and dark-mode behaviour.
 */
object Colorful {

    /** Rounded card filled with a two-stop gradient. */
    fun Ui.gradientCard(
        start: Int,
        end: Int,
        radiusDp: Float = 24f,
        paddingDp: Int = 20,
    ): LinearLayout = vertical(paddingDp, Color.TRANSPARENT).apply {
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(start, end),
        ).apply { cornerRadius = context.dpf(radiusDp) }
        elevation = context.dpf(3f)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    /** Card with a tinted wash and a 1 dp accent outline: for secondary colour. */
    fun Ui.tintedCard(accent: Int, paddingDp: Int = 16): LinearLayout = card(paddingDp).apply {
        background = GradientDrawable().apply {
            cornerRadius = context.dpf(20f)
            setColor(p.cardTint)
            setStroke(context.dp(1), accent.withAlpha(0x55))
        }
    }

    /** Small rounded glyph tile (emoji or single character) used on rows and shortcuts. */
    fun Ui.tintedIcon(glyph: String, accent: Int, sizeDp: Int = 40): TextView =
        text(glyph, 18f, accent, medium = true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = context.dpf(14f)
                setColor(accent.withAlpha(p.ifDark(0x33, 0x1f)))
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply { rightMargin = dp(12) }
        }

    /** Solid-accent pill used for stats and counts. */
    fun Ui.badge(value: String, accent: Int): TextView = text(value, 11f, p.onPrimary, medium = true).apply {
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = context.dpf(100f)
            setColor(accent)
        }
        setPadding(dp(9), dp(4), dp(9), dp(4))
    }

    /** Stat block: big value over a small caption, on a tinted surface. */
    fun Ui.statPill(value: String, caption: String, accent: Int): LinearLayout =
        vertical(12, Color.TRANSPARENT).apply {
            background = GradientDrawable().apply {
                cornerRadius = context.dpf(18f)
                setColor(accent.withAlpha(p.ifDark(0x22, 0x14)))
            }
            addView(text(value, 20f, accent, medium = true))
            addView(space(2))
            addView(text(caption, 11f, p.inkSoft))
        }

    /** Section header with a short accent bar, replacing the all-caps eyebrow. */
    fun Ui.coloredSection(title: String, accent: Int): LinearLayout =
        horizontal().apply {
            setPadding(0, dp(17), 0, dp(9))
            addView(View(context).apply {
                setBackgroundColor(accent)
                layoutParams = LinearLayout.LayoutParams(dp(4), dp(16)).apply { rightMargin = dp(9) }
            })
            addView(text(title, 15f, p.ink, medium = true))
        }

    /** Button with the sunset gradient and lifted foreground text. */
    fun Ui.gradientButton(label: String, onClick: () -> Unit): TextView =
        text(label, 16f, p.onHero, medium = true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(p.heroStart, p.heroEnd),
            ).apply { cornerRadius = context.dpf(16f) }
            isClickable = true
            isFocusable = true
            setPadding(dp(20), dp(15), dp(20), dp(15))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    /** Paints a horizontal two-stop gradient into a text view (for big ticking numerals). */
    fun gradientText(view: TextView, start: Int, end: Int, widthDp: Int = 320) {
        view.post {
            val width = if (view.width > 0) view.width.toFloat() else view.context.dpf(widthDp.toFloat())
            view.paint.shader = LinearGradient(
                0f, 0f, width, 0f, intArrayOf(start, end), null, Shader.TileMode.CLAMP,
            )
            view.invalidate()
        }
    }

    /**
     * Progress ring (0f..1f) with a soft tinted track. Drawn by hand so it works on every
     * API level without a dependency.
     */
    fun Ui.ring(progress: Float, color: Int, sizeDp: Int = 86, strokeDp: Int = 8, trackAlpha: Int = 0x33): View =
        object : View(context) {
            private val stroke = context.dpf(strokeDp.toFloat())
            private val rect = RectF(stroke / 2f, stroke / 2f, 0f, 0f)
            private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = stroke
                strokeCap = Paint.Cap.ROUND
                this.color = color.withAlpha(trackAlpha)
            }
            private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = stroke
                strokeCap = Paint.Cap.ROUND
                this.color = color
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val size = dp(sizeDp)
                setMeasuredDimension(size, size)
            }

            override fun onDraw(canvas: Canvas) {
                val inset = stroke / 2f
                rect.set(inset, inset, width - inset, height - inset)
                canvas.drawArc(rect, -90f, 360f, false, track)
                canvas.drawArc(rect, -90f, 360f * progress.coerceIn(0f, 1f), false, arc)
            }
        }

    private fun Int.withAlpha(alpha: Int): Int = Color.argb(
        alpha.coerceIn(0, 255), Color.red(this), Color.green(this), Color.blue(this),
    )

    private fun Palette.ifDark(dark: Int, light: Int): Int = if (isDark) dark else light
    
}




