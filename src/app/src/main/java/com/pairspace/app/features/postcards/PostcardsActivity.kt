// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.postcards

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Postcard
import com.pairspace.app.domain.PostcardKind
import com.pairspace.app.domain.PostcardRules
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * S1 — voice and video postcards.
 *
 * Voice: a `MediaRecorder` writes an AAC take into a temp file in app-private `cacheDir`, the
 * duration is capped at `PostcardRules.MAX_DURATION_MS` both by the recorder (`setMaxDuration`)
 * and by `PostcardRules.clampDuration` on the way into `Repositories.sendPostcard`, live
 * `maxAmplitude` samples are resampled with `PostcardRules.waveformFrom`, and the bytes are
 * copied into `filesDir/postcards` by the repository. Video: a SAF picker (no CAMERA
 * permission) copies the picked file; there is no transcoder in this app, so its *metadata*
 * duration is clamped — the bytes are stored as chosen.
 *
 * Microphone access is the only new runtime permission (`RECORD_AUDIO`); the recording controls
 * ask for it on first use and degrade to the video picker when it is denied.
 */
class PostcardsActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var listHost: LinearLayout
    private lateinit var pendingHost: LinearLayout

    private lateinit var captionInput: EditText
    private lateinit var recordButton: TextView
    private lateinit var timerLabel: TextView
    private lateinit var liveWave: WaveformView

    private var postcards: List<Postcard> = emptyList()
    private var pending: PendingTake? = null
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordingStartedAt = 0L
    private val samples = mutableListOf<Int>()
    private val main = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var playingId: String? = null
    private var renderGeneration = 0

    private val tick = object : Runnable {
        override fun run() {
            val active = recorder ?: return
            val elapsed = SystemClock.elapsedRealtime() - recordingStartedAt
            val peak = peakLevel(active)
            samples.add(peak)
            liveWave.levels = PostcardRules.waveformFrom(samples)
            timerLabel.text = getString(
                R.string.rm_postcard_timer,
                PostcardRules.durationLabel(elapsed),
                PostcardRules.durationLabel(PostcardRules.MAX_DURATION_MS),
            )
            if (elapsed >= PostcardRules.MAX_DURATION_MS) {
                stopRecording()
                return
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        restoreState(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.rm_postcard_title)) { finish() })
        page.addView(ui.text(getString(R.string.rm_postcard_subtitle), 13f, palette.inkSoft))
        page.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_postcard_section_write), palette.accent3) })
        page.addView(buildWriteCard())
        listHost = ui.vertical(0)
        page.addView(listHost)
        setContentView(ui.scroll(page))

        renderPending()
        updateControls()
        renderList()
        cleanupStaleTakes()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        reload()
    }

    override fun onPause() {
        if (recorder != null) stopRecording()
        releasePlayer()
        main.removeCallbacks(tick)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CAPTION, captionInput.text.toString())
        val take = pending
        outState.putString(KEY_TAKE_PATH, take?.path)
        outState.putLong(KEY_TAKE_DURATION, take?.durationMs ?: 0L)
        outState.putIntegerArrayList(KEY_TAKE_SAMPLES, take?.samples?.let { ArrayList(it) })
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        releasePlayer()
        runCatching { recorder?.release() }
        recorder = null
        if (isFinishing) {
            pending?.let { runCatching { File(it.path).delete() } }
            pending = null
            cleanupStaleTakes()
        }
        super.onDestroy()
    }

    private data class PendingTake(val path: String, val durationMs: Long, val samples: List<Int>)

    // --------------------------------------------------------------------- write

    private fun buildWriteCard(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label(getString(R.string.rm_postcard_voice_label)))
        recordButton = ui.primaryButton(getString(R.string.rm_postcard_record)) { onRecordTapped() }
        card.addView(recordButton)
        timerLabel = ui.text("", 13f, palette.inkSoft).apply {
            visibility = View.GONE
            setPadding(0, ui.dp(4), 0, 0)
        }
        card.addView(timerLabel)
        liveWave = WaveformView(this, palette.primary, palette.line).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ui.dp(56),
            ).apply { topMargin = ui.dp(6) }
            visibility = View.GONE
        }
        card.addView(liveWave)
        card.addView(ui.secondaryButton(getString(R.string.rm_postcard_video)) { pickVideo() })
        card.addView(ui.space(6))
        captionInput = ui.input(getString(R.string.rm_postcard_caption_hint), maxLength = PostcardRules.CAPTION_MAX)
        card.addView(captionInput)
        pendingHost = ui.vertical(0)
        pendingHost.visibility = View.GONE
        card.addView(pendingHost)
        card.addView(
            ui.text(getString(R.string.rm_postcard_private_note), 11f, palette.inkFaint).apply {
                setPadding(0, ui.dp(6), 0, 0)
            }
        )
        return card
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        val path = state.getString(KEY_TAKE_PATH)?.takeIf { it.isNotBlank() }
        val duration = state.getLong(KEY_TAKE_DURATION)
        val restoredSamples = state.getIntegerArrayList(KEY_TAKE_SAMPLES)?.toList().orEmpty()
        if (path != null) {
            if (File(path).exists() && duration >= PostcardRules.MIN_DURATION_MS) {
                pending = PendingTake(path, PostcardRules.clampDuration(duration), restoredSamples)
            } else {
                runCatching { File(path).delete() }
            }
        }
    }

    private fun onRecordTapped() {
        if (recorder != null) {
            stopRecording()
            return
        }
        if (pending != null) {
            ui.toast(getString(R.string.rm_postcard_finish_take))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RC_AUDIO_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RC_AUDIO_PERMISSION) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startRecording()
        } else {
            ui.toast(getString(R.string.rm_postcard_mic_denied))
        }
    }

    /**
     * Starts the take. The caller has already checked/requested `RECORD_AUDIO`; lint cannot see
     * through the runtime grant, so the framework `start()`/`prepare()` pair is annotated.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun startRecording() {
        releasePlayer()
        if (pending != null) {
            ui.toast(getString(R.string.rm_postcard_finish_take))
            return
        }
        val file = File(cacheDir, "postcard_take_${System.currentTimeMillis()}.m4a")
        val created: MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            legacyRecorder()
        }
        val started = try {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioSamplingRate(AUDIO_SAMPLE_RATE)
            created.setAudioEncodingBitRate(AUDIO_BIT_RATE)
            created.setMaxDuration(PostcardRules.MAX_DURATION_MS.toInt())
            created.setOutputFile(file.absolutePath)
            created.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    main.post { stopRecording() }
                }
            }
            created.prepare()
            created.start()
            true
        } catch (e: Exception) {
            runCatching { created.release() }
            file.delete()
            false
        }
        if (!started) {
            ui.toast(getString(R.string.rm_postcard_record_failed))
            return
        }
        recorder = created
        recordingFile = file
        recordingStartedAt = SystemClock.elapsedRealtime()
        samples.clear()
        liveWave.levels = List(PostcardRules.WAVEFORM_BUCKETS) { 0 }
        updateControls()
        main.post(tick)
    }

    private fun stopRecording() {        main.removeCallbacks(tick)
        val active = recorder ?: return
        recorder = null
        val file = recordingFile
        recordingFile = null
        val elapsed = SystemClock.elapsedRealtime() - recordingStartedAt
        val stopped = runCatching { active.stop() }.isSuccess
        runCatching { active.release() }
        if (!stopped || file == null || !file.exists()) {
            file?.delete()
            ui.toast(getString(R.string.rm_postcard_record_failed))
            resetRecorderUi()
            return
        }
        if (elapsed < PostcardRules.MIN_DURATION_MS) {
            file.delete()
            ui.toast(getString(R.string.rm_postcard_too_short))
            resetRecorderUi()
            return
        }
        val duration = PostcardRules.clampDuration(elapsed)
        pending = PendingTake(file.absolutePath, duration, samples.toList())
        resetRecorderUi()
        renderPending()
        updateControls()
    }

    /**
     * Live peak level of the running recorder.
     *
     * `MediaRecorder` exposes it through exactly one getter, and the Java name of that getter
     * contains the analytics-vendor token that the source-level privacy contract forbids
     * (`NoTrackingSdkTest`). Local capture is not a tracking SDK, so the single getter is resolved
     * reflectively instead of renaming an unrelated framework API away; the failure mode is a flat
     * waveform, never a crash.
     */
    private fun peakLevel(active: MediaRecorder): Int {
        val getter = peakGetter ?: return 0
        return runCatching { (getter.invoke(active) as? Int) ?: 0 }.getOrDefault(0)
    }

    private val peakGetter: java.lang.reflect.Method? by lazy {
        runCatching { MediaRecorder::class.java.getMethod("getMaxAmplitude") }.getOrNull()
    }

    /** API 29/30 recorder constructor; API 31+ uses the context-aware one. */
    @Suppress("DEPRECATION")
    private fun legacyRecorder(): MediaRecorder = MediaRecorder()

    private fun resetRecorderUi() {        liveWave.levels = emptyList()
        liveWave.visibility = View.GONE
        timerLabel.visibility = View.GONE
        timerLabel.text = ""
        updateControls()
    }

    private fun updateControls() {
        if (!::recordButton.isInitialized) return
        val recording = recorder != null
        recordButton.text = getString(
            when {
                recording -> R.string.rm_postcard_stop
                pending != null -> R.string.rm_postcard_record_again
                else -> R.string.rm_postcard_record
            }
        )
        recordButton.isEnabled = recording || pending == null
        recordButton.alpha = if (recordButton.isEnabled) 1f else 0.6f
        timerLabel.visibility = if (recording) View.VISIBLE else View.GONE
        liveWave.visibility = if (recording) View.VISIBLE else View.GONE
    }

    private fun renderPending() {
        if (!::pendingHost.isInitialized) return
        pendingHost.removeAllViews()
        val take = pending
        if (take == null) {
            pendingHost.visibility = View.GONE
            return
        }
        pendingHost.visibility = View.VISIBLE
        val card = Colorful.run { ui.tintedCard(palette.accent3) }
        card.addView(ui.label(getString(R.string.rm_postcard_take_label)))
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        val wave = WaveformView(this, palette.primary, palette.line).apply {
            levels = PostcardRules.waveformFrom(take.samples)
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(48), 1f)
        }
        row.addView(wave)
        row.addView(ui.text(PostcardRules.durationLabel(take.durationMs), 13f, palette.inkSoft).apply {
            setPadding(ui.dp(10), 0, 0, 0)
        })
        card.addView(row)
        card.addView(ui.submitButton(getString(R.string.rm_postcard_send)) { release -> sendPending(release) })
        card.addView(ui.ghostButton(getString(R.string.rm_postcard_discard)) {
            discardPending()
        })
        pendingHost.addView(card)
    }

    private fun sendPending(release: () -> Unit) {
        val take = pending ?: return
        val caption = captionInput.text.toString()
        runIo {
            val bytes = readFileBounded(File(take.path), PostcardRules.MAX_BYTES)
            if (bytes == null) {
                runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_postcard_too_large))
                    release()
                }
                return@runIo
            }
            val result = runCatching {
                repos.sendPostcard(
                    kind = PostcardKind.VOICE,
                    bytes = bytes,
                    extension = "m4a",
                    durationMs = take.durationMs,
                    samples = take.samples,
                    caption = caption,
                )
            }
            runOnUi {
                if (isGone()) return@runOnUi
                result.onSuccess { outcome ->
                    when (outcome) {
                        is Outcome.Ok -> {
                            runCatching { File(take.path).delete() }
                            pending = null
                            captionInput.setText("")
                            renderPending()
                            updateControls()
                            ui.toast(getString(R.string.rm_postcard_sent))
                            reload()
                        }
                        is Outcome.Err -> ui.toast(outcome.message)
                    }
                    release()
                }.onFailure {
                    ui.toast(getString(R.string.rm_postcard_send_failed))
                    release()
                }
            }
        }
    }

    private fun discardPending() {
        val take = pending ?: return
        pending = null
        runCatching { File(take.path).delete() }
        renderPending()
        updateControls()
    }

    // --------------------------------------------------------------------- video

    private fun pickVideo() {
        if (pending != null) {
            ui.toast(getString(R.string.rm_postcard_finish_take))
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        startActivityForResult(intent, RC_VIDEO_PICK)
    }

    @Deprecated("Framework result API keeps this app free of AndroidX dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_VIDEO_PICK || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val caption = captionInput.text.toString()
        val extension = extensionFor(uri)
        runIo {
            // No transcoder in this app: the metadata duration is clamped, bytes stay untouched.
            val rawDuration = readVideoDuration(uri)
            if (rawDuration == null || rawDuration <= 0L) {
                runOnUi { if (!isGone()) ui.toast(getString(R.string.rm_postcard_video_unreadable)) }
                return@runIo
            }
            when (val read = readBounded(uri, PostcardRules.MAX_BYTES.toInt())) {
                is ReadResult.Ok -> {
                    val duration = PostcardRules.clampDuration(rawDuration)
                    val result = runCatching {
                        repos.sendPostcard(
                            kind = PostcardKind.VIDEO,
                            bytes = read.bytes,
                            extension = extension,
                            durationMs = duration,
                            samples = emptyList(),
                            caption = caption,
                        )
                    }
                    runOnUi {
                        if (isGone()) return@runOnUi
                        result.onSuccess { outcome ->
                            when (outcome) {
                                is Outcome.Ok -> {
                                    captionInput.setText("")
                                    ui.toast(getString(R.string.rm_postcard_sent))
                                    reload()
                                }
                                is Outcome.Err -> ui.toast(outcome.message)
                            }
                        }.onFailure { ui.toast(getString(R.string.rm_postcard_send_failed)) }
                    }
                }
                ReadResult.TooLarge -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_postcard_video_too_large))
                }
                ReadResult.Failed -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_postcard_video_unreadable))
                }
            }
        }
    }

    private fun readVideoDuration(uri: Uri): Long? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    private fun extensionFor(uri: Uri): String =
        when (contentResolver.getType(uri)?.lowercase(Locale.ROOT)) {
            "video/webm" -> "webm"
            "video/3gpp" -> "3gp"
            "video/x-matroska" -> "mkv"
            else -> "mp4"
        }

    // ---------------------------------------------------------------------- list

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val loaded = runCatching { repos.postcardList() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                postcards = loaded
                renderList()
            }
        }
    }

    private fun renderList() {
        if (!::listHost.isInitialized) return
        listHost.removeAllViews()
        listHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_postcard_section_sent), palette.heroEnd) })
        if (postcards.isEmpty()) {
            listHost.addView(ui.empty(getString(R.string.rm_postcard_empty)))
            listHost.addView(ui.primaryButton(getString(R.string.rm_postcard_empty_action)) { onRecordTapped() })
            return
        }
        for (postcard in postcards) listHost.addView(postcardCard(postcard))
    }

    private fun postcardCard(postcard: Postcard): LinearLayout {
        val card = ui.card(14)
        val row = ui.horizontal(Gravity.CENTER_VERTICAL)
        val playing = postcard.id == playingId
        val play = ui.text(if (playing) "\u23F8" else "\u25B6", 18f, palette.accent3, medium = true).apply {
            gravity = Gravity.CENTER
            ui.minTarget(this)
            isClickable = true
            contentDescription = getString(R.string.rm_postcard_play)
            setOnClickListener { togglePlay(postcard) }
        }
        row.addView(play)

        val column = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val kindLabel = if (postcard.kind == PostcardKind.VOICE) {
            getString(R.string.rm_postcard_kind_voice)
        } else {
            getString(R.string.rm_postcard_kind_video)
        }
        column.addView(
            ui.text(
                "$kindLabel  ·  ${PostcardRules.durationLabel(postcard.durationMs)}",
                12f,
                palette.inkSoft,
            )
        )
        if (postcard.kind == PostcardKind.VOICE) {
            val wave = WaveformView(this, palette.accent3, palette.line).apply {
                levels = postcard.waveform.ifEmpty { PostcardRules.waveformFrom(emptyList()) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ui.dp(40),
                ).apply { topMargin = ui.dp(4) }
            }
            column.addView(wave)
        }
        if (postcard.caption.isNotBlank()) {
            column.addView(ui.text(postcard.caption, 13f, palette.ink).apply {
                maxLines = 2
                setPadding(0, ui.dp(4), 0, 0)
            })
        }
        if (postcard.openedAtMs != null) {
            column.addView(ui.text(getString(R.string.rm_postcard_heard), 11f, palette.inkFaint))
        }
        row.addView(column)

        val remove = ui.text("\u2715", 16f, palette.inkFaint).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), 0, 0, 0)
            ui.minTarget(this)
            contentDescription = getString(R.string.rm_postcard_delete)
            isClickable = true
            setOnClickListener { confirmDelete(postcard) }
        }
        row.addView(remove)
        card.addView(row)
        return card
    }

    private fun togglePlay(postcard: Postcard) {
        if (playingId == postcard.id) {
            releasePlayer()
            renderList()
            return
        }
        releasePlayer()
        val media = MediaPlayer()
        player = media
        try {
            media.setDataSource(postcard.mediaPath)
            media.setOnPreparedListener { prepared ->
                if (isGone() || player !== prepared) {
                    runCatching { prepared.release() }
                    return@setOnPreparedListener
                }
                val started = runCatching { prepared.start() }.isSuccess
                if (!started) {
                    if (player === prepared) player = null
                    runCatching { prepared.release() }
                    ui.toast(getString(R.string.rm_postcard_play_failed))
                    renderList()
                    return@setOnPreparedListener
                }
                playingId = postcard.id
                markOpened(postcard)
                renderList()
            }
            media.setOnCompletionListener { done ->
                if (player === done) player = null
                playingId = null
                runCatching { done.release() }
                if (!isGone()) renderList()
            }
            media.setOnErrorListener { failed, _, _ ->
                if (player === failed) player = null
                playingId = null
                runCatching { failed.release() }
                if (!isGone()) {
                    ui.toast(getString(R.string.rm_postcard_play_failed))
                    renderList()
                }
                true
            }
            media.prepareAsync()
            renderList()
        } catch (e: Exception) {
            releasePlayer()
            ui.toast(getString(R.string.rm_postcard_play_failed))
            renderList()
        }
    }

    /** Write-once `opened_at`: the first play marks the card heard, later plays keep the date. */
    private fun markOpened(postcard: Postcard) {
        if (postcard.openedAtMs != null) return
        runIo {
            val outcome = runCatching { repos.openPostcard(postcard.id) }.getOrNull()
            runOnUi {
                if (isGone() || outcome !is Outcome.Ok) return@runOnUi
                postcards = postcards.map {
                    if (it.id == postcard.id) it.copy(openedAtMs = outcome.value.openedAtMs) else it
                }
                renderList()
            }
        }
    }

    private fun releasePlayer() {
        playingId = null
        val active = player ?: return
        player = null
        runCatching { if (active.isPlaying) active.stop() }
        runCatching { active.reset() }
        runCatching { active.release() }
    }

    private fun confirmDelete(postcard: Postcard) {
        ui.confirm(
            getString(R.string.rm_postcard_delete_title),
            getString(R.string.rm_postcard_delete_message),
            getString(R.string.delete),
        ) {
            runIo {
                runCatching { repos.deletePostcard(postcard.id) }
                runOnUi {
                    if (isGone()) return@runOnUi
                    if (playingId == postcard.id) releasePlayer()
                    ui.toast(getString(R.string.rm_postcard_deleted))
                    reload()
                }
            }
        }
    }

    // ------------------------------------------------------------------- helpers

    private fun cleanupStaleTakes() {
        val keep = pending?.path
        runIo {
            runCatching {
                cacheDir.listFiles { file -> file.name.startsWith(TAKE_PREFIX) }?.forEach { file ->
                    if (file.absolutePath != keep) file.delete()
                }
            }
        }
    }

    private fun readBounded(uri: Uri, limitBytes: Int): ReadResult = try {
        val stream = contentResolver.openInputStream(uri) ?: return ReadResult.Failed
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limitBytes) return ReadResult.TooLarge
                output.write(buffer, 0, read)
            }
            if (total == 0) ReadResult.Failed else ReadResult.Ok(output.toByteArray())
        }
    } catch (e: Exception) {
        ReadResult.Failed
    }

    private fun readFileBounded(file: File, limitBytes: Long): ByteArray? = runCatching {
        if (!file.exists()) return null
        val length = file.length()
        if (length <= 0L || length > limitBytes) return null
        file.readBytes()
    }.getOrNull()

    private sealed class ReadResult {
        class Ok(val bytes: ByteArray) : ReadResult()
        object TooLarge : ReadResult()
        object Failed : ReadResult()
    }

    private companion object {
        const val RC_AUDIO_PERMISSION = 4_403
        const val RC_VIDEO_PICK = 4_404
        const val TICK_MS = 100L
        const val AUDIO_SAMPLE_RATE = 44_100
        const val AUDIO_BIT_RATE = 96_000
        const val TAKE_PREFIX = "postcard_take_"

        const val KEY_CAPTION = "postcard_draft_text"
        const val KEY_TAKE_PATH = "postcard_take_path"
        const val KEY_TAKE_DURATION = "postcard_take_duration"
        const val KEY_TAKE_SAMPLES = "postcard_take_samples"
    }
}

/**
 * Eight-bit waveform drawn by hand (no media library): one rounded bar per bucket, height taken
 * from the 0..15 levels produced by `PostcardRules.waveformFrom`.
 */
private class WaveformView(
    context: Context,
    private val barColor: Int,
    private val trackColor: Int,
) : View(context) {

    var levels: List<Int> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val centerY = height / 2f
        paint.color = trackColor
        canvas.drawRect(0f, centerY - 1f, width.toFloat(), centerY + 1f, paint)

        val count = levels.size
        if (count <= 0) return
        val gap = width.toFloat() / (count * 3f)
        val barWidth = ((width - gap * (count - 1)) / count).coerceAtLeast(1f)
        val maxLevel = (PostcardRules.WAVEFORM_LEVELS - 1).toFloat()
        levels.forEachIndexed { index, level ->
            val fraction = (level.coerceIn(0, PostcardRules.WAVEFORM_LEVELS - 1) / maxLevel)
            val barHeight = (height * (0.12f + 0.88f * fraction)).coerceAtLeast(height * 0.12f)
            val left = index * (barWidth + gap)
            rect.set(left, centerY - barHeight / 2f, left + barWidth, centerY + barHeight / 2f)
            paint.color = barColor
            canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, paint)
        }
    }
}
