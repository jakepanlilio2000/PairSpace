// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.providers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.pairspace.app.core.Clock
import com.pairspace.app.core.Logx
import com.pairspace.app.core.Outcome
import com.pairspace.app.data.Repositories
import com.pairspace.app.data.SettingsStore
import com.pairspace.app.domain.LocationPoint
import com.pairspace.app.domain.User
import com.pairspace.app.domain.WeatherSnapshot
import com.pairspace.app.features.location.MapStyleStore
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

class LocalAuthProvider(private val repos: Repositories) : AuthProvider {
    override val id = "local"
    override fun register(email: String, password: String, nickname: String) =
        repos.register(email, password, nickname)
    override fun login(email: String, password: String) = repos.login(email, password)
    override fun signOut() = repos.signOut()
}

/** Fully functional offline backend: the partner simulation lives on this device. */
class LocalBackendProvider(
    private val repos: Repositories,
    private val clock: Clock,
) : BackendProvider {
    override val id = "local"
    override val displayName = "Local (this device)"
    override fun isConfigured() = true

    override fun pushLocation(point: LocationPoint): Outcome<Unit> {
        repos.recordLocation(point)
        repos.arrivedPlace(point)?.let { place ->
            // Q-17: the inbox body carries an exact place/user marker so de-dup never keys
            // off the human-readable title.
            val userId = repos.currentUser()?.id
            val body = if (userId == null) {
                "You are within ${place.radiusMeters} m of ${place.name}."
            } else {
                repos.arrivalInboxBody(place, userId)
            }
            repos.addInbox("Arrived at ${place.name}", body, com.pairspace.app.domain.InboxKind.PLACE)
        }
        return Outcome.Ok(Unit)
    }

    override fun fetchPartnerLocation(): Outcome<LocationPoint?> = Outcome.Ok(null)

    override fun healthCheck(): Outcome<String> =
        Outcome.Ok("Local provider ready — ${repos.messages.count()} messages stored")
}

/**
 * Deterministic sample weather so the home screen is complete with no network.
 * Values vary by day and latitude, clearly labelled as a sample.
 */
class MockWeatherProvider(private val clock: Clock) : WeatherProvider {
    override val id = "mock"

    override fun current(latitude: Double, longitude: Double, label: String): Outcome<WeatherSnapshot> {
        val day = LocalDate.now().toEpochDay()
        val seed = abs((day * 31 + (latitude * 100).roundToInt()).toInt())
        val temperature = 12 + seed % 15
        val codes = intArrayOf(100, 101, 103, 104, 305, 300, 500)
        val code = codes[seed % codes.size]
        return Outcome.Ok(
            WeatherSnapshot(
                temperatureC = temperature,
                code = code,
                label = WeatherLabels.forCode(code),
                locationLabel = label,
                fetchedAt = clock.nowMs(),
            )
        )
    }
}

/** QWeather/HeFeng code families observed in the original APK's weather icon set. */
object WeatherLabels {
    fun forCode(code: Int): String = when (code) {
        100 -> "Clear"
        101, 102, 103 -> "Partly cloudy"
        104 -> "Overcast"
        150, 151, 152, 153 -> "Clear night"
        300, 301, 302, 303, 304 -> "Showers"
        305, 306, 307, 308, 309, 310, 311, 312, 313, 314, 315, 316, 317, 318 -> "Rain"
        350, 351, 399 -> "Rain"
        400, 401, 402, 403, 404, 405, 406, 407, 408, 409, 410 -> "Snow"
        456, 457 -> "Sleet"
        499 -> "Snow"
        500, 501, 502, 503, 504, 507, 508, 509, 510, 511, 512, 513, 514, 515 -> "Fog and haze"
        800, 801, 802, 803, 804, 805, 806, 807 -> "Cloudy"
        900 -> "Hot"
        901 -> "Cold"
        999 -> "Unknown"
        else -> "Weather"
    }
}

/** Local file storage for picked images, inside app-private storage (SEC-07 / Q-01). */
class LocalStorageProvider(private val root: File) : StorageProvider {
    override val id = "local"

    /**
     * Q-01: never persist a full sensor-resolution JPEG. The bytes are decoded with
     * `inJustDecodeBounds` + `inSampleSize`, scaled so the longest edge is at most
     * [MAX_EDGE_PX], and re-encoded as JPEG q[QUALITY]. Oversized inputs are refused with a
     * typed error instead of being copied to disk (and later decoded into an OOM).
     */
    override fun saveImage(bytes: ByteArray, extension: String): Outcome<String> {
        if (bytes.isEmpty()) {
            return Outcome.Err("empty_image", "That photo was empty. Pick another one.")
        }
        if (bytes.size > MAX_INPUT_BYTES) {
            return Outcome.Err("image_too_large", "That photo is larger than 25 MB. Pick a smaller one.")
        }
        val bitmap = runCatching { downscale(bytes) }.getOrNull()
            ?: return Outcome.Err("decode_failed", "That file could not be read as a photo.")
        var file: File? = null
        return try {
            val dir = File(root, "photos").apply { mkdirs() }
            val target = File(dir, "img_${System.currentTimeMillis()}_${counter.incrementAndGet()}.jpg")
            file = target
            val written = FileOutputStream(target).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
            }
            if (!written) {
                target.delete()
                Outcome.Err("storage", "Could not encode the photo.")
            } else {
                Outcome.Ok(target.absolutePath)
            }
        } catch (e: Exception) {
            runCatching { file?.delete() }
            Logx.w("Could not save image", e)
            Outcome.Err("storage", e.message ?: "Could not save the image")
        } finally {
            bitmap.recycle()
        }
    }

    override fun readImage(path: String): ByteArray? = runCatching { File(path).readBytes() }.getOrNull()

    override fun delete(path: String): Boolean = runCatching { File(path).delete() }.getOrDefault(false)

    /** Decodes at a bounded size; returns null for anything that is not a readable image. */
    private fun downscale(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= MAX_EDGE_PX) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        val longestEdge = maxOf(decoded.width, decoded.height)
        if (longestEdge <= MAX_EDGE_PX) return decoded
        val scale = MAX_EDGE_PX.toFloat() / longestEdge
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).roundToInt().coerceAtLeast(1),
            (decoded.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    companion object {
        /** Longest-edge cap for a stored photo, so every decode path stays small. */
        const val MAX_EDGE_PX = 1600

        /** Hard input limit; anything bigger is rejected before it can be decoded. */
        const val MAX_INPUT_BYTES = 25 * 1024 * 1024

        private const val QUALITY = 85
        private val counter = AtomicInteger(0)
    }
}

/** No analytics by default. The operator can opt into a purely local event log. */
class NoopAnalytics : AnalyticsProvider {
    override val id = "none"
    override fun event(name: String, properties: Map<String, String>) = Unit
    override fun error(message: String, throwable: Throwable?) = Unit
}

/**
 * Opt-in, device-local diagnostics: writes to a bounded in-app file.
 * Nothing is transmitted. Used only when the user enables diagnostics.
 */
class LocalAnalytics(private val file: File) : AnalyticsProvider {
    override val id = "local-file"

    override fun event(name: String, properties: Map<String, String>) {
        append("event $name $properties")
    }

    override fun error(message: String, throwable: Throwable?) {
        append("error $message ${throwable?.message ?: ""}")
    }

    private fun append(line: String) {
        runCatching {
            if (file.length() > 256 * 1024) file.writeText("")
            file.appendText("${System.currentTimeMillis()} $line\n")
        }
    }
}

/**
 * Tile template provider; empty template means: render the offline grid only.
 *
 * v3: an optional [templateAccessor] lets the map-style store supply one template per style
 * (Standard/Satellite) without refreshing the registry. Tiles support `{z}`, `{x}`, `{y}` and
 * `{s}` (a/b/c subdomain, chosen by `(x + y) mod 3` — the OSM-family satellite convention).
 */
class TemplateMapTileProvider(
    private val store: SettingsStore,
    private val templateAccessor: (() -> String?)? = null,
    private val styleLabel: String = "",
) : MapTileProvider {
    override val id = "template"

    /** The template currently in force: the per-style override first, settings second. */
    private val template: String
        get() = templateAccessor?.invoke() ?: store.mapTileUrl

    override fun isConfigured(): Boolean = template.isNotBlank()

    override fun tileUrl(zoom: Int, x: Int, y: Int): String? {
        val value = template
        if (value.isBlank()) return null
        var url = value
            .replace("{z}", zoom.toString())
            .replace("{x}", x.toString())
            .replace("{y}", y.toString())
        if (url.contains("{s}")) {
            val subdomain = SUBDOMAINS[Math.floorMod(x + y, SUBDOMAINS.size)]
            url = url.replace("{s}", subdomain)
        }
        return url
    }

    override val attribution: String
        get() {
            val prefix = if (styleLabel.isBlank()) "" else "$styleLabel · "
            return if (isConfigured()) "${prefix}Tiles: configured provider"
            else "${prefix}Offline grid (no tile provider configured)"
        }

    private companion object {
        /** Subdomain letters accepted by most OSM-family tile endpoints. */
        val SUBDOMAINS = arrayOf("a", "b", "c")
    }
}

/** Keeps credentials out of source and out of the APK. */
class ProviderRegistry(
    val settings: SettingsStore,
    val repos: Repositories,
    clock: Clock,
    filesDir: File,
    appContext: android.content.Context,
) {
    val auth: AuthProvider = LocalAuthProvider(repos)
    val analytics: AnalyticsProvider =
        if (settings.analyticsEnabled) LocalAnalytics(File(filesDir, "diagnostics.log")) else NoopAnalytics()
    val weather: WeatherProvider =
        if (settings.weatherMode == com.pairspace.app.data.WeatherMode.OPEN_METEO)
            OpenMeteoWeatherProvider(clock) else MockWeatherProvider(clock)
    val map: MapTileProvider = TemplateMapTileProvider(settings)

    /**
     * Map-style/tile-template accessor shared by the Places tab and the Love Map: it owns the
     * `pairspace_map` preferences (selected style, the two per-style templates, Live travel) and
     * resolves one tile provider per style. Kept here so every screen uses the same wiring.
     */
    val mapStyles: MapStyleStore = MapStyleStore(appContext, settings)
    val storage: StorageProvider = LocalStorageProvider(filesDir)
    val notifier: Notifier = com.pairspace.app.features.notify.LocalNotifier(appContext)

    fun ensureNotifications() = notifier.ensureChannels()
    val backend: BackendProvider =
        if (settings.backendMode == com.pairspace.app.data.BackendMode.REMOTE) {
            HttpBackendProvider(settings)
        } else {
            LocalBackendProvider(repos, clock)
        }
}

/**
 * Bounded read-through disk cache for map tiles (gap 2d), stored under `cacheDir/tiles`.
 *
 * Before this existed the tile cache was memory-only ([com.pairspace.app.ui.MapCanvas] holds
 * an `LruCache`), so a process death threw away every tile and the next offline launch showed
 * only the grid fallback even for tiles that had already been fetched. [MapCanvas] reads this
 * cache on its tile workers (never on the UI thread) and writes every successful response back.
 *
 * Contract:
 * * filenames are a SHA-256 hex of the full tile **URL**, so the standard and satellite styles
 *   (or two template edits) can never serve each other's tiles, and no host/template string is
 *   written to the filesystem;
 * * every operation is best-effort — any IO error is a cache miss, never a crash;
 * * the directory is bounded to [MAX_BYTES] (~20 MB): after a write, the oldest tiles (by
 *   `lastModified`) are deleted until it is back under 3/4 of the cap;
 * * a single tile over [MAX_TILE_BYTES] is refused (corrupt/oversized response), and a zero-byte
 *   entry is deleted on read;
 * * clearing is explicit ([clear]) — style switches do not wipe the cache because keys are
 *   URL-specific; `App.wipeAllData()` already deletes `cacheDir/tiles` on a full wipe.
 */
class TileDiskCache(
    private val dir: File,
    private val maxBytes: Long = MAX_BYTES,
) {

    /** Cached bytes for [key], or `null` on a miss / unreadable entry. */
    fun read(key: String): ByteArray? = runCatching {
        val file = fileFor(key)
        if (!file.isFile) return null
        val length = file.length()
        if (length <= 0L || length > MAX_TILE_BYTES) {
            file.delete()
            return null
        }
        file.readBytes()
    }.onFailure { Logx.w("Could not read the tile cache", it) }.getOrNull()

    /** Stores [bytes] for [key] and trims the directory; never throws. */
    @Synchronized
    fun write(key: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_TILE_BYTES) return
        runCatching {
            if (!dir.isDirectory && !dir.mkdirs()) return
            fileFor(key).writeBytes(bytes)
            trim()
        }.onFailure { Logx.w("Could not write the tile cache", it) }
    }

    /** Best-effort delete of the oldest tiles until the directory is under 3/4 of the cap. */
    private fun trim() {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val target = maxBytes * 3 / 4
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= target) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    /** Deletes every cached tile (used by a full data wipe; MapCanvas does not need it). */
    fun clear() {
        runCatching { dir.listFiles()?.forEach { it.delete() } }
    }

    private fun fileFor(key: String): File = File(dir, hash(key) + ".tile")

    /** SHA-256 hex of the URL: filesystem-safe and style/template specific. */
    private fun hash(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt()
            hex.append(HEX[(value shr 4) and 0xF]).append(HEX[value and 0xF])
        }
        return hex.toString()
    }

    companion object {
        /** ~20 MB cap for the on-disk tile cache. */
        const val MAX_BYTES = 20L * 1024 * 1024

        /** A single tile larger than 512 KB is treated as corrupt. */
        private const val MAX_TILE_BYTES = 512 * 1024

        private val HEX = "0123456789abcdef".toCharArray()
    }
}



