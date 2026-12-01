// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

import com.pairspace.app.core.Outcome

/**
 * Passphrase policy (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.7), pure JVM.
 *
 * The passphrase is the only key to the user's archive, so the policy is a security control: NFC
 * normalization (so `é` written as `e` + U+0301 opens the same file), 12..1024 code points, no
 * unpaired surrogates, no control characters, not one repeated character, not whitespace only.
 * Strength is advisory only — it never blocks beyond the minimum.
 */
object BackupPolicy {

    const val MIN_CODE_POINTS: Int = 12
    const val MAX_CODE_POINTS: Int = 1_024

    enum class Strength { WEAK, FAIR, STRONG }

    private val COMMON = listOf(
        "password", "passphrase", "123456", "qwerty", "letmein", "iloveyou", "admin",
        "pairspace", "couple", "anniversary", "welcome", "monkey", "dragon", "sunshine",
        "princess", "football", "baseball", "abc123", "password1", "111111", "000000",
        "loveyou", "together", "forever", "secret", "backup", "partner", "honey",
        "default", "changeme", "trustno1", "hello123",
    )

    /** Normalizes to NFC and validates; returns the normalized char array on success. */
    fun validate(raw: CharArray): Outcome<CharArray> {
        val normalized = normalize(raw)
        val text = String(normalized)
        if (text.codePointCount(0, text.length) < MIN_CODE_POINTS) {
            return Outcome.Err("too_short", "Use at least $MIN_CODE_POINTS characters.")
        }
        if (text.codePointCount(0, text.length) > MAX_CODE_POINTS) {
            return Outcome.Err("too_long", "Use at most $MAX_CODE_POINTS characters.")
        }
        if (text.isBlank()) return Outcome.Err("blank", "The passphrase cannot be only spaces.")
        if (text.codePoints().allMatch { it == text.codePointAt(0) }) {
            return Outcome.Err("repeated", "Use more than one repeated character.")
        }
        for (char in text) {
            if (Character.isHighSurrogate(char) || Character.isLowSurrogate(char)) {
                // A valid pair is fine; validate pairs explicitly.
                continue
            }
            val code = char.code
            if ((code in 0x00..0x1F || code in 0x7F..0x9F) && code != 0x20) {
                return Outcome.Err("control", "Control characters are not allowed.")
            }
        }
        if (!isWellFormedSurrogates(text)) return Outcome.Err("surrogate", "This passphrase is not valid text.")
        return Outcome.Ok(normalized)
    }

    /** NFC normalization only (no validation) — used before any comparison or hashing. */
    fun normalize(raw: CharArray): CharArray =
        java.text.Normalizer.normalize(String(raw), java.text.Normalizer.Form.NFC).toCharArray()

    /** Advisory strength score. */
    fun strength(raw: CharArray): Strength {
        val text = String(normalize(raw))
        val lower = text.lowercase()
        if (text.codePointCount(0, text.length) < 12) return Strength.WEAK
        if (COMMON.any { lower == it || lower.startsWith(it) }) return Strength.WEAK
        var classes = 0
        if (text.any { it.isLowerCase() }) classes++
        if (text.any { it.isUpperCase() }) classes++
        if (text.any { it.isDigit() }) classes++
        if (text.any { !it.isLetterOrDigit() }) classes++
        return when {
            text.length >= 20 && classes >= 3 -> Strength.STRONG
            text.length >= 16 && classes >= 2 -> Strength.STRONG
            classes >= 2 -> Strength.FAIR
            else -> Strength.WEAK
        }
    }

    fun iterationsForWriter(): Int = BackupFormat.WRITE_ITERATIONS

    private fun isWellFormedSurrogates(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (Character.isHighSurrogate(char)) {
                if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) return false
                index += 2
            } else if (Character.isLowSurrogate(char)) {
                return false
            } else {
                index++
            }
        }
        return true
    }
}
