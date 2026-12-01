// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.Memory
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui

class MemoriesActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var list: LinearLayout
    private var renderGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
        }
        val top = ui.horizontal()
        top.addView(ui.display(getString(R.string.memories_title)), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(ui.text(getString(R.string.memories_add), 14f, palette.primary, medium = true).apply {
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            ui.minTarget(this, 48)
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                startActivity(AddMemoryActivity.intent(this@MemoriesActivity))
            }
        })
        page.addView(top)
        page.addView(ui.body("Photos, notes and places, kept in order."))
        // v3: the journal is also browsable by month (photo dots + milestones per day).
        page.addView(ui.row(getString(R.string.memories_calendar), getString(R.string.calendar_title)) {
            startActivity(Intent(this, MemoryCalendarActivity::class.java))
        })
        page.addView(ui.space(8))
        list = ui.vertical(0)
        page.addView(list)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        if (themeChangePending() || isGone()) return
        if (::list.isInitialized) render()
    }

    /** Q-07: the memories query runs on a background thread; cards are built on the UI thread. */
    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val memories = runCatching { repos.memories.list() }.getOrDefault(emptyList())
            val milestones = runCatching { repos.memories.milestones() }.getOrDefault(emptyMap())
            val selfId = runCatching { repos.currentUser()?.id }.getOrNull()
            val couple = runCatching { repos.currentCouple() }.getOrNull()
            val partnerId = couple?.partner?.id
            val partnerName = couple?.partner?.nickname
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                list.removeAllViews()
                if (memories.isEmpty()) {
                    list.addView(ui.card(20).apply {
                        addView(ui.empty(getString(R.string.memories_empty)))
                        addView(ui.primaryButton(getString(R.string.memories_add)) {
                            startActivity(AddMemoryActivity.intent(this@MemoriesActivity))
                        })
                    })
                    return@runOnUi
                }
                memories.forEach { memory ->
                    list.addView(
                        card(
                            memory = memory,
                            milestone = milestones[memory.id],
                            author = MemoryAuthor.label(memory.authorId, selfId, partnerId, partnerName),
                        )
                    )
                }
            }
        }
    }

    private fun card(memory: Memory, milestone: String?, author: String): View {
        val card = ui.card(16)
        val row = ui.horizontal(Gravity.TOP)
        if (memory.photoUris.isNotEmpty()) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(ui.dp(72), ui.dp(72)).apply { marginEnd = ui.dp(14) }
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = ui.dp(14).toFloat()
                    setColor(palette.surfaceAlt)
                }
            }
            row.addView(image)
            // Q-01: thumbnail decodes run off the UI thread, sampled to 256 px, and are only
            // applied while the row is still attached.
            val path = memory.photoUris.first()
            runIo {
                val bitmap = ImageDecode.sampled(path, ImageDecode.THUMB_PX)
                runOnUi {
                    if (isGone() || !image.isAttachedToWindow) {
                        bitmap?.recycle()
                        return@runOnUi
                    }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }
        val column = ui.vertical(0)
        val meta = ui.horizontal()
        meta.addView(ui.label(TimeFmt.humanDay(TimeFmt.startOfDayMs(memory.date))))
        meta.addView(ui.hgap(8))
        // v3: `authorId` was stored but never displayed (B_content G3.1).
        meta.addView(ui.text(author, 11f, palette.inkFaint))
        column.addView(meta)
        column.addView(ui.space(5))
        column.addView(ui.text(memory.title, 17f, palette.ink, medium = true))
        if (!milestone.isNullOrBlank()) {
            column.addView(ui.space(6))
            column.addView(milestoneBadge(ui, milestone))
        }
        if (memory.note.isNotBlank()) {
            column.addView(ui.space(5))
            column.addView(ui.body(memory.note))
        }
        if (memory.place.isNotBlank()) {
            column.addView(ui.space(6))
            column.addView(ui.text("◦ ${memory.place}", 12f, palette.inkFaint))
        }
        row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)
        card.isClickable = true
        card.setOnClickListener {
            startActivity(
                Intent(this, MemoryDetailActivity::class.java).putExtra(
                    MemoryDetailActivity.EXTRA_MEMORY_ID,
                    memory.id,
                )
            )
        }
        return card
    }
}



