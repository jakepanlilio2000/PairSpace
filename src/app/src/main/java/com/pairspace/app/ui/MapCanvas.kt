// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.LruCache
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.pairspace.app.core.Logx
import com.pairspace.app.domain.ActivityKind
import com.pairspace.app.domain.ActivityLabel
import com.pairspace.app.providers.MapTileProvider
import com.pairspace.app.providers.TileDiskCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/** The two map renderings the app offers; each one has its own configurable tile template. */
enum class MapStyle { STANDARD, SATELLITE }

/**
 * Resolves the tile provider for a [MapStyle]. The canvas keeps the resolved provider cached
 * and only refreshes it when the style changes, so a style switch evicts the tile cache once
 * instead of once per frame.
 */
fun interface MapStyleAccessor {
    fun providerFor(style: MapStyle): MapTileProvider
}

/**
 * A marker dot with an optional activity badge. [label] is drawn to the right of the dot;
 * [activity] adds a small glyph bubble above it (`ActivityLabel.badge`), never an image asset.
 */
data class MapMarker(
    val latitude: Double,
    val longitude: Double,
    val color: Int,
    val label: String = "",
    val activity: ActivityKind? = null,
)

/** A projected polyline (Love Map trail / location history), drawn under the markers. */
data class MapTrail(
    val points: List<Pair<Double, Double>>,
    val color: Int,
    val widthDp: Float = 3f,
    val dashed: Boolean = false,
)

/**
 * Slippy-map canvas without any map SDK.
 * Draws Web-Mercator tiles when a tile URL is configured, and falls back to a
 * legible offline grid otherwise. Tap reports a coordinate; pinch zooms.
 *
 * Q-06/Q-29: the tile cache is bounded (an LruCache sized from the heap), tile fetches
 * run on a private two-thread executor with a concurrency cap and a failure backoff, the
 * view stops touching its cache once detached, and fetching is scheduled outside `onDraw`.
 */
class MapCanvas @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var tileProvider: MapTileProvider? = null
        set(value) {
            field = value
            tiles.evictAll()
            failedUntil.clear()
            invalidate()
            schedulePrefetch()
        }

    /**
     * Optional per-style tile accessor ("Standard"/"Satellite"). When set, it wins over
     * [tileProvider] and [mapStyle] switches the template without refreshing the view.
     */
    var styleProvider: MapStyleAccessor? = null
        set(value) {
            field = value
            styledProvider = value?.providerFor(mapStyle)
            tiles.evictAll()
            failedUntil.clear()
            invalidate()
            schedulePrefetch()
        }

    var mapStyle: MapStyle = MapStyle.STANDARD
        set(value) {
            if (field == value) return
            field = value
            styledProvider = styleProvider?.providerFor(value)
            tiles.evictAll()
            failedUntil.clear()
            invalidate()
            schedulePrefetch()
        }

    /** Fired when the hosting window's visibility changes (used to pause Live-travel ticks). */
    var windowVisibilityListener: ((visibility: Int) -> Unit)? = null

    var onMapTap: ((lat: Double, lon: Double) -> Unit)? = null
    var onZoomChanged: ((zoom: Int) -> Unit)? = null

    /** The provider actually used for tiles: the style-specific one when configured. */
    private var styledProvider: MapTileProvider? = null
    private val activeTileProvider: MapTileProvider? get() = styledProvider ?: tileProvider

    private val palette = ThemeManager.palette(context)

    /** Bounded tile cache: ~1/8 of the heap, recycled as it is evicted. */
    private val tiles = object : LruCache<String, Bitmap>(tileCacheBudgetBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount

        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (evicted) oldValue.recycle()
        }
    }

    private val loading: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val failedUntil = ConcurrentHashMap<String, Long>()
    private val inFlight = AtomicInteger(0)

    /**
     * Read-through disk cache (gap 2d) under `cacheDir/tiles`; best-effort and bounded to ~20 MB.
     * It is only touched from the tile workers: a tile fetched in a previous process is painted
     * offline instead of the grid fallback. Keys are the full URL, so the two styles never mix.
     */
    private val tileDiskCache: TileDiskCache by lazy { TileDiskCache(File(context.cacheDir, "tiles")) }

    /**
     * I-M3: the worker pool is disposable and re-created lazily. A host may detach and re-attach
     * the same canvas (tab caching / a future `setContentView` swap); shutting the executor down
     * for good on detach used to make the map silently stop loading tiles forever.
     */
    private var tileExecutor: ExecutorService? = null

    private fun ensureTileExecutor(): ExecutorService =
        synchronized(this) {
            val current = tileExecutor
            if (current != null && !current.isShutdown) {
                current
            } else {
                Executors.newFixedThreadPool(MAX_TILE_WORKERS).also { tileExecutor = it }
            }
        }

    private val paintGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (palette.isDark) 0x22FFFFFF else 0x14000000
        strokeWidth = context.dpf(1f)
        style = Paint.Style.STROKE
    }
    private val paintTile = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paintMarkerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintMarkerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpf(2f)
        color = Color.WHITE
    }
    private val paintLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(11f)
        color = palette.ink
    }
    private val paintTrail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = palette.sky
    }
    private val paintBadgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintBadgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10f)
        textAlign = Paint.Align.CENTER
        color = palette.ink
    }
    private val paintCaption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10f)
        color = palette.inkFaint
    }

    private var centerLat: Double = 48.8566
    private var centerLon: Double = 2.3522
    private var zoom: Int = 12
    private val markers = mutableListOf<MapMarker>()
    private val trails = mutableListOf<MapTrail>()

    private val prefetchRunnable = Runnable { prefetchVisibleTiles() }
    private var prefetchScheduled = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val target = if (detector.scaleFactor > 1f) zoom + 1 else zoom - 1
            setZoom(target)
            return true
        }
    })

    fun setCenter(latitude: Double, longitude: Double) {
        centerLat = latitude.coerceIn(-85.0, 85.0)
        centerLon = longitude.coerceIn(-180.0, 180.0)
        invalidate()
        schedulePrefetch()
    }

    fun center(): Pair<Double, Double> = centerLat to centerLon

    fun setZoom(value: Int) {
        val clamped = value.coerceIn(3, 18)
        if (clamped == zoom) return
        zoom = clamped
        onZoomChanged?.invoke(zoom)
        invalidate()
        schedulePrefetch()
    }

    fun currentZoom(): Int = zoom

    fun setMarkers(items: List<MapMarker>) {
        markers.clear()
        markers.addAll(items)
        invalidate()
    }

    /** Replaces every trail polyline drawn under the markers. */
    fun setTrails(items: List<MapTrail>) {
        trails.clear()
        trails.addAll(items)
        invalidate()
    }

    /**
     * Convenience single trail (the Love Map and the location history use this). Fewer than
     * two points cannot form a line, so it clears the trail instead of drawing a dot.
     */
    fun setTrail(points: List<Pair<Double, Double>>) {
        setTrails(if (points.size < 2) emptyList() else listOf(MapTrail(points, palette.sky)))
    }

    /** Evicts the tile cache and re-fetches with the current templates (after a template edit). */
    fun reloadTiles() {
        tiles.evictAll()
        failedUntil.clear()
        invalidate()
        schedulePrefetch()
    }

    /**
     * Fits [points] into the viewport: picks the highest zoom (3..18) whose projected extent
     * fits inside the padded view and centres on the extent's midpoint. A single point just
     * centres at street zoom. Safe to call before layout (falls back to the average centre).
     */
    fun fitBounds(points: List<Pair<Double, Double>>, paddingDp: Int = 24) {
        val valid = points.filter { !it.first.isNaN() && !it.second.isNaN() }
        if (valid.isEmpty()) return
        if (valid.size == 1) {
            setCenter(valid[0].first, valid[0].second)
            setZoom(14)
            return
        }
        if (width <= 0 || height <= 0) {
            setCenter(valid.sumOf { it.first } / valid.size, valid.sumOf { it.second } / valid.size)
            return
        }
        val pad = context.dp(paddingDp)
        val usableW = (width - 2 * pad).coerceAtLeast(1)
        val usableH = (height - 2 * pad).coerceAtLeast(1)
        var bestZoom = 3
        for (z in 18 downTo 3) {
            val xs = valid.map { projectX(it.second, z) }
            val ys = valid.map { projectY(it.first, z) }
            val spanX = xs.max() - xs.min()
            val spanY = ys.max() - ys.min()
            if (spanX <= usableW && spanY <= usableH) {
                bestZoom = z
                break
            }
        }
        val z = bestZoom
        val xs = valid.map { projectX(it.second, z) }
        val ys = valid.map { projectY(it.first, z) }
        val (lat, lon) = unproject((xs.min() + xs.max()) / 2.0, (ys.min() + ys.max()) / 2.0, z)
        setCenter(lat, lon)
        setZoom(bestZoom)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisibilityListener?.invoke(visibility)
    }

    // ------------------------------------------------------------ projection

    private fun worldSize(z: Int): Double = 256.0 * (1 shl z)

    private fun projectX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * worldSize(z)

    private fun projectY(lat: Double, z: Int): Double {
        val clamped = lat.coerceIn(-85.05112878, 85.05112878)
        val rad = Math.toRadians(clamped)
        val y = ln(tan(rad) + 1.0 / cos(rad))
        return (1.0 - y / PI) / 2.0 * worldSize(z)
    }

    private fun unproject(x: Double, y: Double, z: Int): Pair<Double, Double> {
        val size = worldSize(z)
        val lon = x / size * 360.0 - 180.0
        val n = PI - 2.0 * PI * y / size
        val lat = Math.toDegrees(atan(sinh(n)))
        return lat to lon
    }

    // ---------------------------------------------------------------- drawing

    private data class TileRef(
        val key: String,
        val zoom: Int,
        val x: Int,
        val y: Int,
        val pixelX: Float,
        val pixelY: Float,
    )

    /** The tiles covering the current viewport; shared by drawing and prefetching. */
    private fun visibleTiles(): List<TileRef> {
        if (width <= 0 || height <= 0) return emptyList()
        val z = zoom
        val centerX = projectX(centerLon, z)
        val centerY = projectY(centerLat, z)
        val offsetX = width / 2f - centerX.toFloat()
        val offsetY = height / 2f - centerY.toFloat()
        val left = centerX - width / 2.0
        val top = centerY - height / 2.0
        val firstTileX = floor(left / TILE_SIZE).toInt()
        val firstTileY = floor(top / TILE_SIZE).toInt()
        val lastTileX = floor((left + width) / TILE_SIZE).toInt()
        val lastTileY = floor((top + height) / TILE_SIZE).toInt()
        val maxTile = 1 shl z
        val result = ArrayList<TileRef>((lastTileX - firstTileX + 1) * (lastTileY - firstTileY + 1))
        for (tx in firstTileX..lastTileX) {
            for (ty in firstTileY..lastTileY) {
                if (ty < 0 || ty >= maxTile) continue
                val wrappedX = ((tx % maxTile) + maxTile) % maxTile
                result.add(
                    TileRef(
                        key = "$z/$wrappedX/$ty",
                        zoom = z,
                        x = wrappedX,
                        y = ty,
                        pixelX = tx * TILE_SIZE + offsetX,
                        pixelY = ty * TILE_SIZE + offsetY,
                    )
                )
            }
        }
        return result
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        canvas.drawColor(palette.background)
        val z = zoom
        val centerX = projectX(centerLon, z)
        val centerY = projectY(centerLat, z)
        val offsetX = width / 2f - centerX.toFloat()
        val offsetY = height / 2f - centerY.toFloat()
        val provider = activeTileProvider
        val configured = provider?.isConfigured() == true
        var drewAnyTile = false
        var missing = 0

        for (tile in visibleTiles()) {
            val bitmap = tiles.get(tile.key)
            if (bitmap != null) {
                canvas.drawBitmap(
                    bitmap,
                    null,
                    android.graphics.RectF(
                        tile.pixelX,
                        tile.pixelY,
                        tile.pixelX + TILE_SIZE,
                        tile.pixelY + TILE_SIZE,
                    ),
                    paintTile,
                )
                drewAnyTile = true
            } else {
                missing++
                if (configured) {
                    canvas.drawRect(
                        tile.pixelX,
                        tile.pixelY,
                        tile.pixelX + TILE_SIZE,
                        tile.pixelY + TILE_SIZE,
                        paintGrid,
                    )
                }
            }
        }

        if (!configured) drawGridPaper(canvas)
        if (missing > 0) schedulePrefetch()

        drawTrails(canvas, z, offsetX, offsetY)

        // markers
        for (marker in markers) {
            val mx = projectX(marker.longitude, z) + offsetX
            val my = projectY(marker.latitude, z) + offsetY
            if (mx < -50 || my < -50 || mx > width + 50 || my > height + 50) continue
            paintMarkerFill.color = marker.color
            canvas.drawCircle(mx.toFloat(), my.toFloat(), context.dpf(7f), paintMarkerFill)
            canvas.drawCircle(mx.toFloat(), my.toFloat(), context.dpf(7f), paintMarkerRing)
            marker.activity?.let { drawActivityBadge(canvas, mx.toFloat(), my.toFloat(), it) }
            if (marker.label.isNotBlank()) {
                canvas.drawText(marker.label, mx.toFloat() + context.dpf(11f), my.toFloat() + context.dpf(4f), paintLabel)
            }
        }

        // caption
        val caption = provider?.attribution ?: "Offline grid"
        canvas.drawText(caption, context.dpf(10f), height - context.dpf(10f), paintCaption)
    }

    /** Activity glyph bubble beside a marker (the "activity badge"). */
    private fun drawActivityBadge(canvas: Canvas, mx: Float, my: Float, kind: ActivityKind) {
        val cx = mx + context.dpf(10f)
        val cy = my - context.dpf(10f)
        val radius = context.dpf(8f)
        paintBadgeFill.color = palette.surface
        canvas.drawCircle(cx, cy, radius, paintBadgeFill)
        canvas.drawCircle(cx, cy, radius, paintMarkerRing)
        // Vertically centre the glyph on the bubble (baseline sits below the centre).
        canvas.drawText(ActivityLabel.badge(kind), cx, cy + context.dpf(3.5f), paintBadgeText)
    }

    /**
     * Draws every trail under the markers. Segments are projected with the same
     * [projectX]/[projectY] as the tiles; a segment that jumps more than roughly half a
     * viewport (a gap in the track or a date-line wrap) starts a new sub-path instead of
     * drawing a long diagonal across the map.
     */
    private fun drawTrails(canvas: Canvas, z: Int, offsetX: Float, offsetY: Float) {
        if (trails.isEmpty()) return
        val jumpLimit = width * 0.6f
        for (trail in trails) {
            if (trail.points.size < 2) continue
            val path = Path()
            var previousX = 0f
            var previousY = 0f
            var started = false
            for ((latitude, longitude) in trail.points) {
                if (latitude.isNaN() || longitude.isNaN()) continue
                val x = (projectX(longitude, z) + offsetX).toFloat()
                val y = (projectY(latitude, z) + offsetY).toFloat()
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else if (abs(x - previousX) > jumpLimit || abs(y - previousY) > jumpLimit) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
                previousX = x
                previousY = y
            }
            paintTrail.color = trail.color
            paintTrail.strokeWidth = context.dpf(trail.widthDp)
            paintTrail.pathEffect = if (trail.dashed) {
                DashPathEffect(floatArrayOf(context.dpf(7f), context.dpf(5f)), 0f)
            } else {
                null
            }
            canvas.drawPath(path, paintTrail)
            drawTrailEnds(canvas, trail, z, offsetX, offsetY)
        }
        paintTrail.pathEffect = null
    }

    /** Start/end rings so a trail's direction is readable (mirrors the original route markers). */
    private fun drawTrailEnds(canvas: Canvas, trail: MapTrail, z: Int, offsetX: Float, offsetY: Float) {
        val first = trail.points.firstOrNull() ?: return
        val last = trail.points.lastOrNull() ?: return
        for (point in listOf(first, last)) {
            val x = (projectX(point.second, z) + offsetX).toFloat()
            val y = (projectY(point.first, z) + offsetY).toFloat()
            if (x < -20 || y < -20 || x > width + 20 || y > height + 20) continue
            paintMarkerFill.color = trail.color
            canvas.drawCircle(x, y, context.dpf(5f), paintMarkerFill)
            canvas.drawCircle(x, y, context.dpf(5f), paintMarkerRing)
        }
    }

    private fun drawGridPaper(canvas: Canvas) {
        val step = context.dpf(56f)
        var x = 0f
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), paintGrid)
            x += step
        }
        var y = 0f
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, paintGrid)
            y += step
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        schedulePrefetch()
    }

    // ------------------------------------------------------------------ tiles

    /** Coalesces prefetch requests so a burst of invalidations only schedules one pass. */
    private fun schedulePrefetch() {
        if (prefetchScheduled || !isAttachedToWindow || width <= 0 || height <= 0) return
        prefetchScheduled = true
        post(prefetchRunnable)
    }

    private fun prefetchVisibleTiles() {
        prefetchScheduled = false
        if (!isAttachedToWindow || width <= 0 || height <= 0) return
        val provider = activeTileProvider ?: return
        if (!provider.isConfigured()) return
        val now = System.currentTimeMillis()
        for (tile in visibleTiles()) {
            if (inFlight.get() >= MAX_CONCURRENT_TILE_REQUESTS) break
            if (tiles.get(tile.key) != null) continue
            if (loading.contains(tile.key)) continue
            val retryAt = failedUntil[tile.key] ?: 0L
            if (retryAt > now) continue
            val url = provider.tileUrl(tile.zoom, tile.x, tile.y) ?: continue
            requestTile(tile.key, url)
        }
    }

    private fun requestTile(key: String, url: String) {
        if (!loading.add(key)) return
        inFlight.incrementAndGet()
        // I-M3: the pool may have been shut down by an earlier detach; recreate it lazily.
        val submitted = runCatching {
            ensureTileExecutor().execute { fetchTile(key, url) }
        }.isSuccess
        if (!submitted) {
            loading.remove(key)
            inFlight.decrementAndGet()
        }
    }

    private fun fetchTile(key: String, url: String) {
        var connection: HttpURLConnection? = null
        try {
            // Read-through disk cache first: a tile fetched before a process death is painted
            // offline instead of the grid fallback (gap 2d). This runs on a tile worker only.
            val cached = tileDiskCache.read(url)
            if (cached != null && deliverTile(key, decodeTile(cached))) return
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "PairSpace/1.0 (map tile fetch)")
                setRequestProperty("Accept", "image/*")
            }
            if (connection.responseCode in 200..299) {
                // Read the bytes once: they are written to the disk cache and decoded in memory.
                val bytes = connection.inputStream.use { it.readBytes() }
                val bitmap = decodeTile(bytes)
                if (bitmap != null) {
                    tileDiskCache.write(url, bytes)
                    deliverTile(key, bitmap)
                } else {
                    markFailed(key)
                }
            } else {
                markFailed(key)
            }
        } catch (e: Exception) {
            Logx.w("Tile fetch failed", e)
            markFailed(key)
        } finally {
            loading.remove(key)
            inFlight.decrementAndGet()
            connection?.disconnect()
        }
    }

    private fun decodeTile(bytes: ByteArray): Bitmap? =
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()

    /**
     * Hands a decoded tile to the UI thread (and its memory cache). Returns `false` when there is
     * nothing to deliver; a bitmap is recycled if the canvas went away before the post ran.
     */
    private fun deliverTile(key: String, bitmap: Bitmap?): Boolean {
        if (bitmap == null) return false
        post {
            if (!isAttachedToWindow) {
                bitmap.recycle()
                return@post
            }
            loading.remove(key)
            failedUntil.remove(key)
            tiles.put(key, bitmap)
            invalidate()
            schedulePrefetch()
        }
        return true
    }

    /** Q-29: remember failures so a broken template is not retried on every single draw. */
    private fun markFailed(key: String) {
        failedUntil[key] = System.currentTimeMillis() + TILE_RETRY_BACKOFF_MS
        post {
            if (isAttachedToWindow) invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        schedulePrefetch()
    }

    override fun onDetachedFromWindow() {
        // Q-06: stop posting invalidations, cancel queued work, drop the bitmaps. I-M3: the
        // executor is shut down but not forgotten — ensureTileExecutor() re-creates it on the
        // next attach, so a re-attached canvas loads tiles again.
        removeCallbacks(prefetchRunnable)
        prefetchScheduled = false
        synchronized(this) {
            tileExecutor?.shutdownNow()
            tileExecutor = null
        }
        tiles.evictAll()
        failedUntil.clear()
        loading.clear()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------ input

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
            val z = zoom
            val centerX = projectX(centerLon, z)
            val centerY = projectY(centerLat, z)
            val worldX = centerX + (event.x - width / 2f)
            val worldY = centerY + (event.y - height / 2f)
            val (lat, lon) = unproject(worldX, worldY, z)
            centerLat = lat
            centerLon = lon
            onMapTap?.invoke(lat, lon)
            invalidate()
            schedulePrefetch()
        }
        return true
    }

    companion object {
        private const val TILE_SIZE = 256f
        private const val MAX_TILE_WORKERS = 2
        private const val MAX_CONCURRENT_TILE_REQUESTS = 3
        private const val TILE_RETRY_BACKOFF_MS = 60_000L
        private const val CACHE_HEAP_FRACTION = 8

        /** ~1/8 of the app heap, clamped so the LruCache size fits in an Int. */
        private fun tileCacheBudgetBytes(): Int {
            val budget = Runtime.getRuntime().maxMemory() / CACHE_HEAP_FRACTION
            return budget.coerceIn(2L * 1024 * 1024, 32L * 1024 * 1024).toInt()
        }
    }
}



