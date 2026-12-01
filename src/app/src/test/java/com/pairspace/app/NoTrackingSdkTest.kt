// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level privacy contract (audit control "0 ad / billing / Firebase / Adjust /
 * ThinkingData / Mapbox strings"): the refresh ships no tracking SDK and no embedded key.
 *
 * The scan runs over *code* only — comments and string-literal prose are stripped first —
 * so documentation that says "no Firebase" cannot mask a real SDK reference, and the
 * user-facing "contains no advertising … SDKs" copy is not a false positive.
 */
class NoTrackingSdkTest {

    /** Package/class-shaped identifiers. Case-insensitive. */
    private val forbiddenSdkPatterns = listOf(
        "com\\.google\\.firebase",
        "com\\.google\\.android\\.gms\\.ads",
        "\\bbillingclient\\b",
        "com\\.adjust",
        "\\badjust\\.sdk\\b",
        "thinkingdata",
        "mapbox",
        "appsflyer",
        "mixpanel",
        "amplitude",
        "facebook\\.appevents",
    )

    private val scannedExtensions = setOf("kt", "java", "xml", "pro", "json", "properties")

    private fun moduleDir(): File {
        val workingDir = File("").absoluteFile
        return listOf(File(workingDir, "src/main"), File(workingDir, "app/src/main"))
            .firstOrNull { it.isDirectory }
            ?: error("Cannot find src/main from working dir $workingDir")
    }

    private fun sourceFiles(): List<File> =
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in scannedExtensions }
            .toList()

    /**
     * Removes Kotlin/Java comments and string literals so prose cannot match.
     *
     * Implemented as a single linear scan on purpose. The previous two-regex pass (block
     * comments first, then string literals) mistook the comment opener inside the slash-star
     * MIME type literal used by the photo pickers for a comment, deleted code up to the next
     * comment closer and left an unbalanced quote; the string regex then recursed over the rest
     * of the file and threw `StackOverflowError`. A character scanner cannot backtrack, so that
     * legitimate literal is safe and the contract (only code is scanned) is unchanged.
     */
    private fun codeOnlyKotlin(text: String): String {
        val out = StringBuilder(text.length)
        val n = text.length
        var i = 0
        while (i < n) {
            val c = text[i]
            val next = if (i + 1 < n) text[i + 1] else '\u0000'
            when {
                c == '/' && next == '*' -> {
                    // Block comment, nested like Kotlin allows; never assumes a closing marker.
                    var depth = 1
                    i += 2
                    while (i < n && depth > 0) {
                        if (i + 1 < n && text[i] == '/' && text[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (i + 1 < n && text[i] == '*' && text[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            i++
                        }
                    }
                }
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && text[i] != '\n') i++
                }
                c == '"' -> {
                    out.append("\"\"")
                    if (i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                        // Raw (triple-quoted) string: consume up to the closing triple quote and
                        // any quotes that belong to that final run (a raw string may end in `"`).
                        i += 3
                        while (i < n) {
                            if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                                i += 3
                                while (i < n && text[i] == '"') i++
                                break
                            }
                            i++
                        }
                    } else {
                        i++
                        while (i < n) {
                            val d = text[i]
                            if (d == '\\') {
                                i += 2
                                continue
                            }
                            if (d == '"') {
                                i++
                                break
                            }
                            // An unterminated literal must stop at the end of the line instead of
                            // swallowing the rest of the file (keeps the scan total).
                            if (d == '\n') break
                            i++
                        }
                    }
                }
                c == '\'' -> {
                    // Character literal (may contain a quote or an escape): copy it verbatim.
                    out.append(c)
                    i++
                    while (i < n) {
                        val d = text[i]
                        if (d == '\\' && i + 1 < n) {
                            out.append(d).append(text[i + 1])
                            i += 2
                            continue
                        }
                        out.append(d)
                        i++
                        if (d == '\'' || d == '\n') break
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** Removes XML comments and text nodes, keeping tags and attributes. */
    private fun codeOnlyXml(text: String): String {
        var stripped = text.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        stripped = stripped.replace(Regex(">[^<]*<"), "><")
        return stripped
    }

    private fun codeOnly(file: File, text: String): String = when (file.extension.lowercase()) {
        "kt", "java" -> codeOnlyKotlin(text)
        "xml" -> codeOnlyXml(text)
        else -> text
    }

    private fun scanForbiddenSdks(): List<String> {
        val regexes = forbiddenSdkPatterns.map { Regex(it, RegexOption.IGNORE_CASE) }
        val hits = mutableListOf<String>()
        for (file in sourceFiles()) {
            val raw = runCatching { file.readText() }.getOrNull() ?: continue
            val code = codeOnly(file, raw)
            for (regex in regexes) {
                val match = regex.find(code) ?: continue
                hits.add("${file.name}: '${match.value}'")
            }
        }
        return hits
    }

    @Test
    fun `source tree contains no tracking or billing sdk references`() {
        val files = sourceFiles()
        assertTrue("no sources were scanned", files.size > 20)
        val hits = scanForbiddenSdks()
        assertEquals("tracking SDK references found in code: $hits", emptyList<String>(), hits)
    }

    @Test
    fun `source tree contains no embedded api keys or certificates`() {
        val needles = listOf("AIza", "sk_live_", "BEGIN PRIVATE KEY", "BEGIN RSA PRIVATE KEY")
        val hits = mutableListOf<String>()
        for (file in sourceFiles()) {
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            for (needle in needles) {
                if (text.contains(needle)) hits.add("${file.name}: $needle")
            }
        }
        assertEquals("possible embedded credentials: $hits", emptyList<String>(), hits)
    }

    @Test
    fun `unit test sources stay on the jvm and do not import android framework classes`() {
        // Audit D-21 / L-01: `unitTests.isReturnDefaultValues = true` silently zeroes unmocked
        // android.* calls, so no JVM test may import the framework. Keeps the suite honest.
        val testRoot = testRootDir()
        val testFiles = testRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no test sources were scanned", testFiles.size >= 2)
        val hits = mutableListOf<String>()
        for (file in testFiles) {
            for (line in file.readText().lineSequence()) {
                if (line.trimStart().startsWith("import android.")) hits.add("${file.name}: ${line.trim()}")
            }
        }
        assertEquals("JVM tests must not import android.*: $hits", emptyList<String>(), hits)
    }

    @Test
    fun `the original regression classes remain in the suite`() {
        val names = testRootDir().walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertTrue("DomainRulesTest.kt missing", "DomainRulesTest.kt" in names)
        assertTrue("ValidationAndCryptoTest.kt missing", "ValidationAndCryptoTest.kt" in names)
    }

    private fun testRootDir(): File {
        val workingDir = File("").absoluteFile
        return listOf(File(workingDir, "src/test/java"), File(workingDir, "app/src/test/java"))
            .firstOrNull { it.isDirectory }
            ?: error("Cannot find src/test/java from working dir $workingDir")
    }
}



