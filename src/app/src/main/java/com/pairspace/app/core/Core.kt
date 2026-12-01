// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.core

import android.util.Log
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random

/** Result of an operation that may fail for a documented reason. */
sealed class Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>()
    data class Err(val code: String, val message: String) : Outcome<Nothing>()

    inline fun <R> map(block: (T) -> R): Outcome<R> = when (this) {
        is Ok -> Ok(block(value))
        is Err -> this
    }

    fun valueOrNull(): T? = (this as? Ok)?.value
}

/** Cancellable-free clock abstraction so time-dependent rules stay testable. */
interface Clock {
    fun nowMs(): Long
}

object SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

object Ids {
    fun newId(): String = UUID.randomUUID().toString()

    /** Invite codes avoid look-alike characters (0/O, 1/I/L). */
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    fun inviteCode(random: Random = Random.Default, length: Int = 6): String =
        buildString(length) {
            repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }

    fun normalizeInviteCode(raw: String): String = raw.trim().uppercase()
}

object Logx {
    private const val TAG = "PairSpace"

    fun d(message: String) = Log.d(TAG, message)

    fun w(message: String, error: Throwable? = null) {
        if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
    }
}

object TimeFmt {
    private val zone: ZoneId get() = ZoneId.systemDefault()

    fun today(): LocalDate = LocalDate.now(zone)

    fun toDate(epochMs: Long): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    fun startOfDayMs(date: LocalDate): Long =
        date.atStartOfDay(zone).toInstant().toEpochMilli()

    fun isoDate(date: LocalDate): String = date.toString()

    fun parseDateOrNull(raw: String?): LocalDate? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** "14:32" for today, "Mon 14:32" this week, "12 Nov" otherwise. */
    fun shortTimestamp(epochMs: Long): String {
        val date = toDate(epochMs)
        val today = today()
        val time = Instant.ofEpochMilli(epochMs).atZone(zone)
        val hhmm = "%02d:%02d".format(time.hour, time.minute)
        return when {
            date == today -> hhmm
            date.isAfter(today.minusDays(7)) -> "${date.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} $hhmm"
            else -> "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }}"
        }
    }

    fun relative(epochMs: Long, nowMs: Long): String {
        val delta = (nowMs - epochMs).coerceAtLeast(0)
        val minutes = delta / 60_000
        return when {
            minutes < 1 -> "just now"
            minutes < 60 -> "${minutes}m ago"
            minutes < 60 * 24 -> "${minutes / 60}h ago"
            else -> "${minutes / (60 * 24)}d ago"
        }
    }

    fun humanDay(epochMs: Long): String {
        val date = toDate(epochMs)
        val today = today()
        return when (date) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${date.year}"
        }
    }
}


