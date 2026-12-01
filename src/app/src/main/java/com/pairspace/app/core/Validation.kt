// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.core

/**
 * Pure validation rules, unit-tested without Android.
 *
 * The `_MAX` constants are the single source of truth for the field limits; the screens
 * mirror them with `InputFilter.LengthFilter` so a value can never be typed past the rule.
 */
object Validation {

    const val NICKNAME_MAX = 24
    const val EMAIL_MAX = 254
    const val TITLE_MAX = 80
    const val NOTE_MAX = 1_000
    const val PLACE_NOTE_MAX = 60
    const val PLACE_NAME_MAX = 60
    const val STORY_MAX = 280
    const val PASSWORD_MAX = 128
    const val INVITE_CODE_LENGTH = 6
    const val URL_MAX = 2_048
    const val RADIUS_DIGITS = 4
    const val MESSAGE_MAX = 2_000

    private val EMAIL = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")

    fun email(raw: String): String? = when {
        raw.isBlank() -> "Enter your email address."
        !EMAIL.matches(raw.trim()) -> "Enter a valid email address."
        raw.trim().length > EMAIL_MAX -> "That email address is too long."
        else -> null
    }

    fun password(raw: String): String? = when {
        raw.isEmpty() -> "Enter a password."
        raw.length < 8 -> "Use at least 8 characters."
        raw.length > PASSWORD_MAX -> "Use 128 characters or fewer."
        raw.isBlank() -> "Use at least one non-space character."
        raw.all { it.isDigit() } -> "Add a letter so the password is not only digits."
        raw.none { it.isLetter() } -> "Add at least one letter so the password is not only symbols."
        else -> null
    }

    fun confirmPassword(password: String, confirm: String): String? =
        if (password != confirm) "Passwords do not match." else null

    fun nickname(raw: String): String? = when {
        raw.isBlank() -> "Tell us what to call you."
        raw.trim().length > NICKNAME_MAX -> "Keep it under $NICKNAME_MAX characters."
        else -> null
    }

    fun inviteCode(raw: String): String? {
        val normalized = Ids.normalizeInviteCode(raw)
        if (normalized.isEmpty()) return "Enter an invite code."
        if (normalized.length != INVITE_CODE_LENGTH) return "Use a 6-character invite code."
        if (normalized.any { it !in "ABCDEFGHJKMNPQRSTUVWXYZ23456789" }) {
            return "That code contains characters that are not used in invite codes."
        }
        return null
    }

    fun title(raw: String): String? = when {
        raw.isBlank() -> "Give this a title."
        raw.trim().length > TITLE_MAX -> "Keep the title under $TITLE_MAX characters."
        else -> null
    }

    fun storyText(raw: String): String? = when {
        raw.isBlank() -> "Write something first."
        raw.trim().length > STORY_MAX -> "Keep it under $STORY_MAX characters."
        else -> null
    }

    fun radiusMeters(raw: String): Int? {
        val value = raw.trim().toIntOrNull() ?: return null
        return value.takeIf { it in 50..5_000 }
    }

    /** Whole-degree range check shared by every coordinate entry point. */
    fun latitudeInRange(value: Double): Boolean = !value.isNaN() && !value.isInfinite() && value in -90.0..90.0

    fun longitudeInRange(value: Double): Boolean = !value.isNaN() && !value.isInfinite() && value in -180.0..180.0

    /**
     * Parses a latitude, rejecting blank input, non-numeric text, NaN/Infinity and values
     * outside the valid range. Pure, so the JVM tests cover the same code the screens use.
     */
    fun parseLatitude(raw: String): Double? {
        val value = raw.trim().toDoubleOrNull() ?: return null
        return value.takeIf { latitudeInRange(it) }
    }

    /** Parses a longitude; see [parseLatitude] for the rejection rules. */
    fun parseLongitude(raw: String): Double? {
        val value = raw.trim().toDoubleOrNull() ?: return null
        return value.takeIf { longitudeInRange(it) }
    }
}


