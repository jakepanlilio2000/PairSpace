// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.chat

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.core.Validation
import com.pairspace.app.domain.Message
import com.pairspace.app.domain.MessageKind
import com.pairspace.app.domain.MessageState
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

class ChatActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var subtitle: TextView
    private val handler = Handler(Looper.getMainLooper())

    /** Per-send tokens so a duplicated callback cannot insert the same partner reply twice. */
    private val repliedTokens = ConcurrentHashMap.newKeySet<Long>()
    private var nextReplyToken = 0L

    /** Bumped on every render so a slow load cannot repaint a newer screen (Q-21). */
    private var renderGeneration = 0

    private data class ChatSnapshot(
        val selfId: String,
        val partnerName: String?,
        val messages: List<Message>,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // D2: no unconditional FLAG_SECURE here. The flag is owned by BaseActivity and set only
        // while the app lock is on; when the lock is off this screen stays capturable but
        // observed (see onResume + ScreenCaptureGuard).
        initialisePalette()
        ui = Ui(this, palette)
        val couple = repos.currentCouple()
        val partner = couple?.partner

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
        }
        val top = ui.horizontal().apply { setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(6)) }
        val back = ui.text("←", 24f, palette.ink, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), ui.dp(4), ui.dp(12), ui.dp(4))
            isClickable = true
            setOnClickListener { finish() }
        }
        ui.minTarget(back)
        top.addView(back)
        top.addView(
            ui.vertical(0).apply {
                addView(ui.text(partner?.nickname ?: "Chat", 17f, palette.ink, medium = true))
                subtitle = ui.text(if (partner != null) PARTNER_IDLE else "No partner connected", 11f, palette.inkFaint)
                addView(subtitle)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val overflow = ui.text("⋯", 22f, palette.inkSoft, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), 0, ui.dp(6), 0)
            isClickable = true
            setOnClickListener {
                ui.confirm(getString(R.string.chat_menu_clear), getString(R.string.chat_clear_confirm), "Clear") {
                    clearThread()
                }
            }
        }
        ui.minTarget(overflow)
        top.addView(overflow)
        root.addView(top)

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(16))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(list)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(scroll)

        val composer = ui.horizontal().apply {
            setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(12))
            setBackgroundColor(palette.surface)
        }
        input = ui.input(
            getString(R.string.chat_hint),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            maxLength = Validation.MESSAGE_MAX,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ui.dp(8)
                bottomMargin = 0
            }
            setText(savedInstanceState?.getString(KEY_DRAFT) ?: "")
            setSelection(text.length)
        }
        val send = ui.text(getString(R.string.chat_send), 14f, palette.onPrimary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(18), ui.dp(14), ui.dp(18), ui.dp(14))
            minimumHeight = ui.dp(48)
            minimumWidth = ui.dp(48)
            background = GradientDrawable().apply {
                cornerRadius = ui.dp(14).toFloat()
                setColor(palette.primary)
            }
            isClickable = true
            setOnClickListener { sendMessage() }
        }
        composer.addView(input)
        composer.addView(send)
        root.addView(composer)

        setContentView(root)
        loadThread(scrollToBottom = true)
    }

    override fun onResume() {
        super.onResume()
        // D2: window flags are settled by now (BaseActivity applied the app-lock FLAG_SECURE in
        // its own onResume), so this is where a dead registration cannot happen. Idempotent.
        com.pairspace.app.features.security.ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::list.isInitialized) loadThread(scrollToBottom = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Q-05: the composer draft survives rotation and process death.
        if (::input.isInitialized) outState.putString(KEY_DRAFT, input.text.toString())
    }

    override fun onDestroy() {
        // Q-19: the 900 ms partner-reply callback used to fire after finish()/rotation and
        // touch dead views. Drop every queued callback with the instance.
        handler.removeCallbacksAndMessages(null)
        repliedTokens.clear()
        super.onDestroy()
    }

    private fun sendMessage() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        // Clearing synchronously keeps a rapid second tap from sending the same line twice.
        input.setText("")
        runIo {
            when (val result = repos.sendMessage(text)) {
                is Outcome.Ok -> {
                    val snapshot = loadSnapshot()
                    runOnUi {
                        if (isGone()) return@runOnUi
                        snapshot?.let { renderMessages(it, scrollToBottom = true) }
                        simulatePartnerTyping(text)
                    }
                }
                is Outcome.Err -> runOnUi {
                    if (isGone()) return@runOnUi
                    ui.toast(result.message)
                }
            }
        }
    }

    private fun clearThread() {
        runIo {
            repos.messages.clear(repos.threadId())
            val snapshot = loadSnapshot()
            runOnUi {
                if (isGone()) return@runOnUi
                snapshot?.let { renderMessages(it, scrollToBottom = true) }
            }
        }
    }

    /**
     * Q-19: a delayed, token-guarded partner reply. The DB write happens off the main
     * thread; the view work only runs while this instance is still the live one.
     */
    private fun simulatePartnerTyping(sentText: String) {
        val partner = repos.currentCouple()?.partner ?: return
        val token = ++nextReplyToken
        subtitle.text = getString(R.string.chat_typing)
        handler.postDelayed({
            if (!repliedTokens.add(token)) return@postDelayed
            if (isGone() || themeChangePending()) {
                // The screen is gone; keep the conversation coherent by persisting only.
                runIo {
                    repos.schedulePartnerReply(partner, sentText)
                    repos.markThreadRead()
                }
                return@postDelayed
            }
            runIo {
                repos.schedulePartnerReply(partner, sentText)
                val snapshot = loadSnapshot()
                runOnUi {
                    if (isGone() || themeChangePending()) return@runOnUi
                    subtitle.text = PARTNER_IDLE
                    snapshot?.let { renderMessages(it, scrollToBottom = true) }
                }
            }
        }, PARTNER_REPLY_DELAY_MS)
    }

    /** Reads the thread and marks it read; safe on any thread. */
    private fun loadSnapshot(): ChatSnapshot? {
        val user = repos.currentUser() ?: return null
        val messages = repos.messages.thread(repos.threadId())
        repos.markThreadRead()
        return ChatSnapshot(user.id, repos.currentCouple()?.partner?.nickname, messages)
    }

    /** Q-07: the thread query and the read-mark write no longer run on the UI thread. */
    private fun loadThread(scrollToBottom: Boolean) {
        val generation = ++renderGeneration
        runIo {
            val snapshot = runCatching { loadSnapshot() }.getOrNull()
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                if (snapshot == null) {
                    list.removeAllViews()
                    list.addView(ui.empty(getString(R.string.chat_empty)))
                    return@runOnUi
                }
                renderMessages(snapshot, scrollToBottom)
            }
        }
    }

    private fun renderMessages(snapshot: ChatSnapshot, scrollToBottom: Boolean) {
        list.removeAllViews()
        if (snapshot.messages.isEmpty()) {
            list.addView(ui.empty(getString(R.string.chat_empty)))
            return
        }
        var lastDay: LocalDate? = null
        snapshot.messages.forEach { message ->
            val day = TimeFmt.toDate(message.createdAt)
            if (day != lastDay) {
                list.addView(dayDivider(day))
                lastDay = day
            }
            list.addView(bubble(message, message.senderId == snapshot.selfId, snapshot.partnerName ?: "Partner"))
        }
        scroll.post {
            if (scrollToBottom && !isGone()) scroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun dayDivider(day: LocalDate): View {
        val label = when (day) {
            LocalDate.now() -> getString(R.string.chat_today)
            LocalDate.now().minusDays(1) -> getString(R.string.chat_yesterday)
            else -> "${day.dayOfMonth} ${day.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }}"
        }
        return ui.text(label, 11f, palette.inkFaint, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(12), 0, ui.dp(8))
        }
    }

    private fun bubble(message: Message, mine: Boolean, partnerName: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(0, ui.dp(3), 0, ui.dp(3))
        }
        if (message.kind == MessageKind.SYSTEM) {
            row.addView(ui.text(message.text, 12f, palette.inkFaint).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = ui.dp(12).toFloat()
                    setColor(palette.surfaceAlt)
                }
            })
            return row
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(8))
            background = if (mine) {
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(palette.heroStart, palette.heroEnd),
                ).apply { cornerRadius = ui.dp(18).toFloat() }
            } else {
                GradientDrawable().apply {
                    cornerRadius = ui.dp(18).toFloat()
                    setColor(palette.surface)
                    setStroke(ui.dp(1), palette.line)
                }
            }
        }
        bubble.addView(ui.text(message.text, 15f, if (mine) palette.onHero else palette.ink).apply {
            maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        })
        val metaText = buildString {
            append(TimeFmt.shortTimestamp(message.createdAt))
            if (mine) {
                append("  ")
                append(
                    when {
                        message.readAt != null -> getString(R.string.chat_read)
                        message.state == MessageState.SENDING -> "…"
                        else -> getString(R.string.chat_sent)
                    }
                )
            }
        }
        // D-06: the hardcoded 80 %-white meta line measured 1.85:1 on the dark peach bubble.
        // The palette's onPrimary is high-contrast in both palettes (4.87:1 / 7.99:1).
        bubble.addView(ui.text(metaText, 10f, if (mine) palette.onHero else palette.inkFaint).apply {
            setPadding(0, ui.dp(4), 0, 0)
            gravity = if (mine) Gravity.END else Gravity.START
        })
        row.addView(bubble)
        return row
    }

    private companion object {
        const val KEY_DRAFT = "chat_draft"
        const val PARTNER_REPLY_DELAY_MS = 900L
        const val PARTNER_IDLE = "Local demo partner"
    }
}





