// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.providers.TileDiskCache
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Contract for the map tile disk cache (map/widget batch `9c94ae2`,
 * `providers.TileDiskCache`).
 *
 * The cache is the only persistent map artifact, so its documented invariants matter:
 *
 * - keys are the full tile URL, hashed with SHA-256 into `<hex>.tile`: a style/template edit (or
 *   a hostile URL such as `../../etc/passwd`) can never address another tile or escape the cache
 *   directory;
 * - hit/miss/replace are byte exact; an unknown key is a miss, never a cross-tile read;
 * - corrupt entries (zero bytes, over the 512 KB single-tile cap) are misses **and** are deleted,
 *   so a bad response cannot poison the cache forever;
 * - the directory is bounded: after a write the oldest tiles are trimmed back under 3/4 of the
 *   configured cap;
 * - [TileDiskCache.clear] empties the directory without touching anything outside it.
 *
 * Pure JVM test (uses a real temp directory; no Android imports).
 */
class TileDiskCacheTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("pairspace-tile-cache").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun cache(maxBytes: Long = TileDiskCache.MAX_BYTES): TileDiskCache = TileDiskCache(dir, maxBytes)

    private fun sha256Hex(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }

    private fun files(): List<File> = dir.listFiles()?.sortedBy { it.name }.orEmpty()

    // ------------------------------------------------------------------- hit / miss

    @Test
    fun `write then read returns the exact bytes`() {
        val cache = cache()
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 127, -1, -128)
        cache.write("https://tiles.example/1/2/3.png", bytes)
        assertArrayEquals(bytes, cache.read("https://tiles.example/1/2/3.png"))
    }

    @Test
    fun `an unknown key is a miss`() {
        val cache = cache()
        assertNull(cache.read("https://tiles.example/never-written.png"))
    }

    @Test
    fun `keys are scoped by the exact url so styles never cross read`() {
        val cache = cache()
        val standard = byteArrayOf(10, 20, 30)
        cache.write("https://tiles.example/style=standard/1/2/3.png", standard)
        assertNull(
            "the satellite URL must not hit the standard tile",
            cache.read("https://tiles.example/style=satellite/1/2/3.png"),
        )
        assertArrayEquals(standard, cache.read("https://tiles.example/style=standard/1/2/3.png"))
    }

    @Test
    fun `a rewrite replaces the cached tile`() {
        val cache = cache()
        val key = "https://tiles.example/9/9/9.png"
        cache.write(key, byteArrayOf(1, 1, 1))
        cache.write(key, byteArrayOf(2, 2))
        assertArrayEquals("the newer response must win", byteArrayOf(2, 2), cache.read(key))
        assertEquals("a rewrite must not duplicate the entry", 1, files().size)
    }

    @Test
    fun `an empty payload is refused`() {
        val cache = cache()
        cache.write("https://tiles.example/empty.png", ByteArray(0))
        assertNull(cache.read("https://tiles.example/empty.png"))
        assertEquals("nothing may be written for an empty body", 0, files().size)
    }

    @Test
    fun `an oversized payload is refused`() {
        val cache = cache()
        val tooBig = ByteArray(512 * 1024 + 1)
        cache.write("https://tiles.example/huge.png", tooBig)
        assertNull(cache.read("https://tiles.example/huge.png"))
        assertEquals("an oversized tile must not be stored", 0, files().size)
    }

    // ------------------------------------------------------------------- file naming

    @Test
    fun `the cache file is the sha256 hex of the url`() {
        val cache = cache()
        val key = "https://tiles.example/12/34/56.png?token=abc"
        cache.write(key, byteArrayOf(7))
        val expected = sha256Hex(key) + ".tile"
        assertEquals(listOf(expected), files().map { it.name })
        assertTrue("the file name must be a plain hex digest", Regex("""[0-9a-f]{64}\.tile""").matches(expected))
    }

    @Test
    fun `a hostile key cannot escape the cache directory`() {
        val cache = cache()
        val hostile = "../../etc/passwd"
        cache.write(hostile, byteArrayOf(42))
        assertArrayEquals(byteArrayOf(42), cache.read(hostile))
        assertEquals("only one flat file may exist", 1, files().size)
        assertTrue(
            "the entry must stay inside the cache directory: ${files().map { it.name }}",
            files().all { it.parentFile?.canonicalFile == dir.canonicalFile },
        )
        assertFalse("no traversal path may appear in a file name", files().any { it.name.contains("..") })
    }

    @Test
    fun `two cache instances on one directory agree on the key`() {
        val writer = cache()
        val reader = cache()
        val key = "https://tiles.example/shared/4/5/6.png"
        writer.write(key, byteArrayOf(9, 8, 7))
        assertArrayEquals(
            "the delimiter/protocol state must be stable across instances and launches",
            byteArrayOf(9, 8, 7),
            reader.read(key),
        )
    }

    // ---------------------------------------------------------------- corrupt entries

    @Test
    fun `a zero byte entry is a miss and is deleted`() {
        val cache = cache()
        val key = "https://tiles.example/zero.png"
        val file = File(dir, sha256Hex(key) + ".tile")
        file.writeBytes(ByteArray(0))
        assertNull(cache.read(key))
        assertFalse("a corrupt empty entry must not survive the read", file.exists())
    }

    @Test
    fun `an oversized entry on disk is a miss and is deleted`() {
        val cache = cache()
        val key = "https://tiles.example/corrupt.png"
        val file = File(dir, sha256Hex(key) + ".tile")
        file.writeBytes(ByteArray(512 * 1024 + 1))
        assertNull(cache.read(key))
        assertFalse("a corrupt oversized entry must not survive the read", file.exists())
    }

    // ------------------------------------------------------------------------- trim

    @Test
    fun `writes trim the directory back under three quarters of the cap`() {
        // 4 x 300 B = 1200 B crosses the 1000 B cap, which is when the documented trim runs:
        // it deletes the oldest tiles until the directory is under 3/4 of the cap.
        val cap = 1_000L
        val cache = cache(maxBytes = cap)
        for (index in 0 until 4) {
            cache.write("https://tiles.example/$index.png", ByteArray(300) { index.toByte() })
        }
        val trimmed = files().sumOf { it.length() }
        assertTrue("the trim must run once the cap is crossed, total=$trimmed", trimmed <= cap * 3 / 4)
        assertTrue("the cache must stay bounded, total=$trimmed", trimmed <= cap)

        // Every following write keeps the directory inside the cap; the trim is not cumulative.
        for (index in 4 until 20) {
            cache.write("https://tiles.example/$index.png", ByteArray(300) { index.toByte() })
            val total = files().sumOf { it.length() }
            assertTrue("write $index pushed the cache past the cap: $total", total <= cap)
        }
        assertTrue("the cache must keep at least one tile", files().isNotEmpty())
    }

    @Test
    fun `clear empties the cache`() {
        val cache = cache()
        cache.write("https://tiles.example/a.png", byteArrayOf(1))
        cache.write("https://tiles.example/b.png", byteArrayOf(2))
        assertEquals(2, files().size)
        cache.clear()
        assertEquals("clear must delete every tile", 0, files().size)
        assertNull(cache.read("https://tiles.example/a.png"))
    }

    @Test
    fun `reading a missing directory is a miss not a crash`() {
        val missing = File(dir, "not-created-yet")
        val cache = TileDiskCache(missing)
        assertNull(cache.read("https://tiles.example/1.png"))
    }
}



