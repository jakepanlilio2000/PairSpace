// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import com.pairspace.app.ui.Ui

/**
 * Small "milestone" pill shared by the journal list, the detail screen and the memory calendar's
 * day sheet. Kept in one place so the badge never renders three different ways.
 */
fun milestoneBadge(ui: Ui, label: String): TextView =
    ui.text(label, 11f, ui.p.primaryDark, medium = true).apply {
        setPadding(ui.dp(9), ui.dp(3), ui.dp(9), ui.dp(3))
        background = GradientDrawable().apply {
            cornerRadius = ui.dp(100).toFloat()
            setColor(ui.p.surfaceAlt)
        }
    }


