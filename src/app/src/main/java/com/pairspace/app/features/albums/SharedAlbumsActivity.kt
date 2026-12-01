// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.albums

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.R
import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Album
import com.pairspace.app.domain.AlbumItem
import com.pairspace.app.domain.Albums
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.ImageDecode
import com.pairspace.app.ui.Ui
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * F7 — shared albums.
 *
 * Every write goes through `Repositories` (`createAlbum`, `addAlbumItem`, `deleteAlbumItem`,
 * `deleteAlbum`); renames use the existing `AlbumDao.save` upsert because no
 * `Repositories.renameAlbum` write path exists yet (handed off to the data owner rather than
 * duplicated here). Photo bytes are read with a bounded stream copy, handed to
 * `addAlbumItem`, which copies them into `filesDir/albums`; the grid only ever decodes a
 * sampled thumbnail off the main thread and keeps it in an [LruCache].
 *
 * On This Day reuses `Repositories.onThisDay`, i.e. `Albums.onThisDay`/`Albums.isOnThisDay`
 * (today ± 1 day, years strictly earlier, at most ten years back) — no date matching lives here.
 */
class SharedAlbumsActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var listHost: LinearLayout

    private var albums: List<Album> = emptyList()
    private var albumItems: List<AlbumItem> = emptyList()
    private var onThisDayItems: List<AlbumItem> = emptyList()
    private var selectedId: String? = null
    private var pendingAlbumId: String? = null
    private var renderGeneration = 0

    private lateinit var thumbs: LruCache<String, Bitmap>

    private val zone: ZoneId get() = ZoneId.systemDefault()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        selectedId = savedInstanceState?.getString(KEY_SELECTED)
        pendingAlbumId = savedInstanceState?.getString(KEY_PENDING_ALBUM)
        val cacheKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtLeast(4 * 1024)
        thumbs = object : LruCache<String, Bitmap>(cacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.rm_albums_title)) { finish() })
        page.addView(ui.text(getString(R.string.rm_albums_subtitle), 13f, palette.inkSoft))
        page.addView(ui.space(6))
        listHost = ui.vertical(0)
        page.addView(listHost)
        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SELECTED, selectedId)
        outState.putString(KEY_PENDING_ALBUM, pendingAlbumId)
    }

    override fun onDestroy() {
        if (::thumbs.isInitialized) thumbs.evictAll()
        super.onDestroy()
    }

    // ------------------------------------------------------------------- loading

    private fun reload() {
        val generation = ++renderGeneration
        runIo {
            val loadedAlbums = runCatching { repos.albumList() }.getOrDefault(emptyList())
            val selected = selectedId?.takeIf { id -> loadedAlbums.any { it.id == id } }
                ?: loadedAlbums.firstOrNull()?.id
            val loadedItems = selected
                ?.let { id -> runCatching { repos.albumItems(id) }.getOrDefault(emptyList()) }
                .orEmpty()
            val loadedOnThisDay = runCatching { repos.onThisDay() }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                albums = loadedAlbums
                selectedId = selected
                albumItems = loadedItems
                onThisDayItems = loadedOnThisDay
                render()
            }
        }
    }

    // -------------------------------------------------------------------- render

    private fun render() {
        if (!::listHost.isInitialized) return
        listHost.removeAllViews()

        if (onThisDayItems.isNotEmpty()) {
            listHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_albums_on_this_day), palette.accent4) })
            listHost.addView(ui.text(getString(R.string.rm_albums_on_this_day_hint), 12f, palette.inkSoft))
            addPhotoGrid(listHost, onThisDayItems, showYear = true)
        }

        listHost.addView(Colorful.run { ui.coloredSection(getString(R.string.rm_albums_section), palette.accent2) })
        listHost.addView(
            ui.primaryButton(getString(R.string.rm_albums_create)) {
                showCreateDialog()
            }
        )

        if (albums.isEmpty()) {
            listHost.addView(ui.empty(getString(R.string.rm_albums_empty)))
            return
        }

        for (album in albums) {
            listHost.addView(albumCard(album))
        }
    }

    private fun albumCard(album: Album): LinearLayout {
        val selected = album.id == selectedId
        val card = if (selected) {
            Colorful.run { ui.tintedCard(palette.accent2) }
        } else {
            ui.card(16)
        }
        val subtitle = if (selected) photoCountLabel(albumItems.size) else getString(R.string.rm_albums_open)
        card.addView(ui.row(album.title, subtitle) {
            selectedId = if (selected) null else album.id
            if (selected) {
                render()
            } else {
                albumItems = emptyList()
                render()
                reloadSelectedOnly()
            }
        })

        val actions = ui.horizontal()
        actions.addView(weighted(ui.secondaryButton(getString(R.string.rm_albums_add_photo)) {
            pendingAlbumId = album.id
            selectedId = album.id
            pickPhoto()
        }))
        actions.addView(ui.hgap(8))
        actions.addView(weighted(ui.ghostButton(getString(R.string.rm_albums_rename)) {
            showRenameDialog(album)
        }))
        actions.addView(ui.hgap(8))
        actions.addView(weighted(ui.ghostButton(getString(R.string.rm_albums_delete)) {
            confirmDeleteAlbum(album)
        }))
        card.addView(actions)

        if (selected) {
            card.addView(ui.space(10))
            if (albumItems.isEmpty()) {
                card.addView(ui.text(getString(R.string.rm_albums_no_photos), 13f, palette.inkFaint))
            } else {
                addPhotoGrid(card, albumItems, showYear = false)
            }
        }
        return card
    }

    /** Re-reads only the selected album's items so a selection tap stays cheap. */
    private fun reloadSelectedOnly() {
        val albumId = selectedId ?: return
        val generation = ++renderGeneration
        runIo {
            val items = runCatching { repos.albumItems(albumId) }.getOrDefault(emptyList())
            runOnUi {
                if (isGone() || themeChangePending() || generation != renderGeneration) return@runOnUi
                if (selectedId == albumId) {
                    albumItems = items
                    render()
                }
            }
        }
    }

    private fun addPhotoGrid(host: LinearLayout, items: List<AlbumItem>, showYear: Boolean) {
        val side = cellSidePx()
        var index = 0
        while (index < items.size) {
            val row = ui.horizontal()
            for (column in 0 until GRID_COLUMNS) {
                val item = items.getOrNull(index++) ?: break
                row.addView(photoCell(item, side, showYear), LinearLayout.LayoutParams(side, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = ui.dp(6)
                    topMargin = ui.dp(6)
                })
            }
            host.addView(row)
        }
    }

    private fun cellSidePx(): Int {
        val full = resources.displayMetrics.widthPixels
        val horizontalPadding = ui.dp(40)
        val gaps = ui.dp(6 * GRID_COLUMNS)
        return ((full - horizontalPadding - gaps) / GRID_COLUMNS).coerceAtLeast(ui.dp(72))
    }

    private fun photoCell(item: AlbumItem, sidePx: Int, showYear: Boolean): LinearLayout {
        val cell = ui.vertical(0)
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(palette.surfaceAlt)
            layoutParams = LinearLayout.LayoutParams(sidePx, sidePx)
            contentDescription = item.caption.ifBlank { getString(R.string.rm_albums_photo) }
        }
        loadThumbnail(item.filePath, image)
        cell.addView(image)
        val meta = when {
            item.caption.isNotBlank() -> item.caption
            showYear -> yearLabel(item)
            else -> item.createdAt.takeIf { it > 0L }?.let { dateLabel(it) } ?: ""
        }
        if (meta.isNotBlank()) {
            cell.addView(
                ui.text(meta, 10f, palette.inkFaint).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, ui.dp(3), 0, 0)
                }
            )
        }
        cell.isClickable = true
        ui.minTarget(cell)
        cell.setOnClickListener { showPhotoDialog(item) }
        return cell
    }

    private fun loadThumbnail(path: String, target: ImageView) {
        if (path.isBlank()) return
        val cached = thumbs.get(path)
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        runIo {
            val bitmap = ImageDecode.sampled(path, ImageDecode.THUMB_PX)
            runOnUi {
                if (bitmap == null || isGone()) return@runOnUi
                thumbs.put(path, bitmap)
                if (target.isAttachedToWindow) target.setImageBitmap(bitmap)
            }
        }
    }

    // -------------------------------------------------------------------- dialogs

    private fun showCreateDialog() {
        val input = ui.input(getString(R.string.rm_albums_new_name), maxLength = Albums.TITLE_MAX)
        val wrapper = ui.vertical(16).apply { addView(input) }
        ui.confirmWithView(
            title = getString(R.string.rm_albums_create),
            content = wrapper,
            positive = getString(R.string.rm_albums_create),
            validate = {
                val error = Albums.normalizeTitle(input.text.toString()) == null
                if (error) ui.toast(getString(R.string.rm_albums_name_required))
                !error
            },
            onConfirm = {
                val title = input.text.toString()
                runIo {
                    val result = runCatching { repos.createAlbum(title) }
                    runOnUi {
                        if (isGone()) return@runOnUi
                        result.onSuccess { outcome ->
                            when (outcome) {
                                is Outcome.Ok -> {
                                    selectedId = outcome.value.id
                                    ui.toast(getString(R.string.rm_albums_created))
                                    reload()
                                }
                                is Outcome.Err -> ui.toast(outcome.message)
                            }
                        }.onFailure { ui.toast(getString(R.string.rm_albums_save_failed)) }
                    }
                }
            },
        )
    }

    private fun showRenameDialog(album: Album) {
        val input = ui.prefilledInput(
            getString(R.string.rm_albums_new_name),
            album.title,
            maxLength = Albums.TITLE_MAX,
        )
        val wrapper = ui.vertical(16).apply { addView(input) }
        ui.confirmWithView(
            title = getString(R.string.rm_albums_rename),
            content = wrapper,
            positive = getString(R.string.rm_albums_rename),
            validate = {
                val ok = Albums.normalizeTitle(input.text.toString()) != null
                if (!ok) ui.toast(getString(R.string.rm_albums_name_required))
                ok
            },
            onConfirm = {
                val newTitle = Albums.normalizeTitle(input.text.toString()) ?: return@confirmWithView
                runIo {
                    // No Repositories.renameAlbum write path exists yet; this is the same DAO
                    // upsert createAlbum uses, so FieldCipher still owns the title at rest.
                    val saved = runCatching {
                        repos.albumStore.save(album.copy(title = newTitle, updatedAt = System.currentTimeMillis()))
                    }.isSuccess
                    runOnUi {
                        if (isGone()) return@runOnUi
                        if (saved) {
                            ui.toast(getString(R.string.rm_albums_renamed))
                            reload()
                        } else {
                            ui.toast(getString(R.string.rm_albums_save_failed))
                        }
                    }
                }
            },
        )
    }

    private fun showPhotoDialog(item: AlbumItem) {
        val caption = item.caption.ifBlank { getString(R.string.rm_albums_no_caption) }
        val date = item.takenAtMs?.let { dateLabel(it) }
        val message = if (date != null) "$caption\n$date" else caption
        ui.confirm(getString(R.string.rm_albums_photo), message, getString(R.string.delete)) {
            deleteItem(item)
        }
    }

    private fun confirmDeleteAlbum(album: Album) {
        ui.confirm(
            getString(R.string.rm_albums_delete_title),
            getString(R.string.rm_albums_delete_message),
            getString(R.string.delete),
        ) {
            runIo {
                runCatching { repos.deleteAlbum(album.id) }
                if (selectedId == album.id) selectedId = null
                runOnUi {
                    if (isGone()) return@runOnUi
                    ui.toast(getString(R.string.rm_albums_deleted))
                    reload()
                }
            }
        }
    }

    private fun deleteItem(item: AlbumItem) {
        runIo {
            runCatching { repos.deleteAlbumItem(item.id) }
            runOnUi {
                if (isGone()) return@runOnUi
                ui.toast(getString(R.string.rm_albums_photo_deleted))
                reload()
            }
        }
    }

    // --------------------------------------------------------------------- picker

    private fun pickPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, RC_ALBUM_PHOTO)
    }

    @Deprecated("Framework result API keeps this app free of AndroidX dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_ALBUM_PHOTO || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val albumId = pendingAlbumId
        if (albumId == null) {
            ui.toast(getString(R.string.rm_albums_save_failed))
            return
        }
        val extension = extensionFor(uri)
        runIo {
            val takenAtMs = takenAtMs(uri)
            when (val read = readBounded(uri, MAX_PHOTO_BYTES)) {
                is PhotoRead.Ok -> runOnUi {
                    if (isGone()) return@runOnUi
                    askCaption(albumId, read.bytes, extension, takenAtMs)
                }
                PhotoRead.TooLarge -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_albums_too_large))
                }
                PhotoRead.Failed -> runOnUi {
                    if (!isGone()) ui.toast(getString(R.string.rm_albums_unreadable))
                }
            }
        }
    }

    private fun askCaption(albumId: String, bytes: ByteArray, extension: String, takenAtMs: Long?) {
        val input = ui.input(getString(R.string.rm_albums_caption_hint), maxLength = Albums.CAPTION_MAX)
        val wrapper = ui.vertical(16).apply { addView(input) }
        ui.confirmWithView(
            title = getString(R.string.rm_albums_add_photo),
            content = wrapper,
            positive = getString(R.string.rm_albums_add),
            onConfirm = {
                val caption = input.text.toString()
                runIo {
                    val result = runCatching {
                        repos.addAlbumItem(albumId, bytes, extension, caption, takenAtMs)
                    }
                    runOnUi {
                        if (isGone()) return@runOnUi
                        result.onSuccess { outcome ->
                            when (outcome) {
                                is Outcome.Ok -> {
                                    selectedId = albumId
                                    pendingAlbumId = null
                                    ui.toast(getString(R.string.rm_albums_photo_added))
                                    reload()
                                }
                                is Outcome.Err -> ui.toast(outcome.message)
                            }
                        }.onFailure { ui.toast(getString(R.string.rm_albums_save_failed)) }
                    }
                }
            },
        )
    }

    private fun extensionFor(uri: Uri): String =
        when (contentResolver.getType(uri)?.lowercase(Locale.ROOT)) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic", "image/heif" -> "heic"
            else -> "jpg"
        }

    /** Reads `DATE_TAKEN`, falling back to `DATE_MODIFIED`; null when the provider has neither. */
    private fun takenAtMs(uri: Uri): Long? = runCatching {
        val columns = arrayOf(MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED)
        contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val taken = if (cursor.isNull(0)) 0L else cursor.getLong(0)
            if (taken > 0L) return@use taken
            val modified = if (cursor.isNull(1)) 0L else cursor.getLong(1)
            if (modified > 0L) modified * 1_000L else null
        }
    }.getOrNull()

    /** SEC-07 style bounded stream copy: never `readBytes()` an unbounded content stream. */
    private fun readBounded(uri: Uri, limitBytes: Int): PhotoRead = try {
        val stream = contentResolver.openInputStream(uri) ?: return PhotoRead.Failed
        stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limitBytes) return PhotoRead.TooLarge
                output.write(buffer, 0, read)
            }
            if (total == 0) PhotoRead.Failed else PhotoRead.Ok(output.toByteArray())
        }
    } catch (e: Exception) {
        PhotoRead.Failed
    }

    // --------------------------------------------------------------------- helpers

    private fun weighted(button: TextView): TextView {
        button.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        return button
    }

    private fun photoCountLabel(count: Int): String = when (count) {
        0 -> getString(R.string.rm_albums_no_photos)
        1 -> getString(R.string.rm_albums_photo_count, count)
        else -> getString(R.string.rm_albums_photos_count, count)
    }

    private fun yearLabel(item: AlbumItem): String {
        val day = item.takenDay ?: item.takenAtMs?.let { Albums.itemDay(it, zone) } ?: return ""
        return getString(R.string.rm_albums_year, day.year)
    }

    private fun dateLabel(epochMs: Long): String {
        val day: LocalDate = Albums.itemDay(epochMs, zone)
        return "${day.dayOfMonth} ${day.month.name.take(3).lowercase(Locale.ROOT).replaceFirstChar { it.uppercase(Locale.ROOT) }} ${day.year}"
    }

    private sealed class PhotoRead {
        class Ok(val bytes: ByteArray) : PhotoRead()
        object TooLarge : PhotoRead()
        object Failed : PhotoRead()
    }

    private companion object {
        const val RC_ALBUM_PHOTO = 4_401
        const val GRID_COLUMNS = 3
        const val MAX_PHOTO_BYTES = 15 * 1024 * 1024

        const val KEY_SELECTED = "albums_selected"
        const val KEY_PENDING_ALBUM = "albums_pending_album"
    }
}
