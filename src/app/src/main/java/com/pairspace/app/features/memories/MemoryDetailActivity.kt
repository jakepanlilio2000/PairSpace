// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.memories

import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout
import com.pairspace.app.R
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.system.WidgetRefresh
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui

class MemoryDetailActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // D2: no unconditional FLAG_SECURE here. BaseActivity sets it only while the app lock is
        // on; when the lock is off the screen is observed instead of silently blocking capture.
        initialisePalette()
        val ui = Ui(this, palette)
        val id = intent.getStringExtra(EXTRA_MEMORY_ID)
        val memory = id?.let { repos.memories.byId(it) }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
        }
        page.addView(ui.topBar(getString(R.string.memories_title)) { finish() })

        if (memory == null) {
            page.addView(ui.empty("This memory is no longer available."))
            setContentView(ui.scroll(page))
            return
        }

        val user = repos.currentUser()
        val couple = repos.currentCouple()
        var milestone = runCatching { repos.memories.milestoneOf(memory.id) }.getOrNull()

        page.addView(ui.space(10))
        page.addView(ui.label(TimeFmt.humanDay(TimeFmt.startOfDayMs(memory.date))))
        page.addView(ui.space(4))
        // v3: author attribution ("You" / partner nickname) — previously dead data.
        page.addView(
            ui.text(
                MemoryAuthor.label(
                    authorId = memory.authorId,
                    selfId = user?.id,
                    partnerId = couple?.partner?.id,
                    partnerName = couple?.partner?.nickname,
                ),
                12f,
                palette.inkFaint,
            )
        )
        page.addView(ui.space(6))
        page.addView(ui.display(memory.title))
        page.addView(ui.space(8))
        val milestoneRow = ui.horizontal()
        page.addView(milestoneRow)
        run {
            fun renderMilestone() {
                milestoneRow.removeAllViews()
                val badge = milestone
                if (!badge.isNullOrBlank()) {
                    milestoneRow.addView(milestoneBadge(ui, badge))
                    milestoneRow.addView(ui.hgap(8))
                }
                milestoneRow.addView(
                    ui.text(getString(R.string.memory_milestone_set), 12f, palette.primary, medium = true).apply {
                        gravity = android.view.Gravity.CENTER
                        setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                        ui.minTarget(this, 48)
                        isClickable = true
                        setOnClickListener {
                            val input = ui.input(
                                getString(R.string.memory_milestone_hint),
                                maxLength = com.pairspace.app.core.Validation.TITLE_MAX,
                            ).apply { setText(milestone ?: "") }
                            ui.confirmWithView(
                                title = getString(R.string.memory_milestone_set),
                                content = input,
                                positive = getString(R.string.save),
                                onConfirm = {
                                    val value = input.text.toString().trim().takeIf { it.isNotEmpty() }
                                    runIo {
                                        runCatching { repos.setMemoryMilestone(memory.id, value) }
                                        runOnUi {
                                            if (isGone()) return@runOnUi
                                            milestone = value
                                            WidgetRefresh.requestAll(this@MemoryDetailActivity)
                                            renderMilestone()
                                        }
                                    }
                                },
                            )
                        }
                    }
                )
                if (!badge.isNullOrBlank()) {
                    milestoneRow.addView(
                        ui.text(getString(R.string.memory_milestone_clear), 12f, palette.inkFaint).apply {
                            gravity = android.view.Gravity.CENTER
                            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
                            ui.minTarget(this, 48)
                            isClickable = true
                            setOnClickListener {
                                runIo {
                                    runCatching { repos.setMemoryMilestone(memory.id, null) }
                                    runOnUi {
                                        if (isGone()) return@runOnUi
                                        milestone = null
                                        WidgetRefresh.requestAll(this@MemoryDetailActivity)
                                        renderMilestone()
                                    }
                                }
                            }
                        }
                    )
                }
            }
            renderMilestone()
        }
        if (memory.place.isNotBlank()) {
            page.addView(ui.space(6))
            page.addView(ui.text("◦ ${memory.place}", 13f, palette.inkSoft))
        }
        page.addView(ui.space(16))

        // Q-01: placeholders keep the photo order stable while the bounded decodes (≤1024 px
        // long edge, off the UI thread) come back.
        val slots = memory.photoUris.map { path ->
            val image = ImageView(this).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = ui.dp(10) }
            }
            page.addView(image)
            image to path
        }
        slots.forEach { (image, path) ->
            runIo {
                val bitmap = ImageDecode.sampled(path, ImageDecode.DETAIL_PX)
                runOnUi {
                    if (isGone() || !image.isAttachedToWindow) {
                        bitmap?.recycle()
                        return@runOnUi
                    }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }

        if (memory.note.isNotBlank()) {
            page.addView(ui.card(16).apply { addView(ui.body(memory.note)) })
        }
        page.addView(ui.space(12))
        page.addView(ui.ghostButton(getString(R.string.memory_delete_confirm)) {
            ui.confirm(getString(R.string.delete), getString(R.string.memory_delete_confirm), getString(R.string.delete)) {
                repos.deleteMemory(memory.id)
                finish()
            }
        })
        setContentView(ui.scroll(page))
    }

    override fun onResume() {
        super.onResume()
        // D2: install only after the window flags are settled (BaseActivity re-applies the
        // app-lock FLAG_SECURE in its onResume). Idempotent, so repeated resumes are safe; when
        // the lock is on the window is uncapturable and the guard legitimately skips.
        ScreenCaptureGuard.install(this)
    }

    companion object {
        const val EXTRA_MEMORY_ID = "memoryId"
    }
}


