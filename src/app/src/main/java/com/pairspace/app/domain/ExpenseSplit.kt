// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/** Who paid a shared expense. */
enum class Payer { SELF, PARTNER }

/**
 * One shared expense. [amountMinor] is the absolute amount in the currency's minor unit
 * (cents for CNY/USD/EUR/GBP, whole yen for JPY), so every calculation stays in `Long`
 * and no floating point rounding can appear.
 */
data class ExpenseEntry(
    val id: String,
    val description: String,
    val amountMinor: Long,
    val currency: String,
    val payer: Payer,
    val date: LocalDate,
    val createdAt: Long = 0L,
)

/**
 * Pure rules for the shared-money module.
 *
 * The couple logs expenses in different currencies and wants a single "who owes whom" line
 * for each currency. Money is always a `Long` in minor units: additions, per-currency
 * grouping and the split of one expense stay exact. Separate currencies are never added to
 * each other — [balance] rejects a mixed list and [totalsByCurrency] keeps them apart.
 */
object ExpenseSplit {

    /** Result of splitting one expense. The two parts always add up to the original amount. */
    data class Split(val selfMinor: Long, val partnerMinor: Long) {
        val totalMinor: Long get() = selfMinor + partnerMinor
    }

    private val SYMBOLS = mapOf(
        "CNY" to "¥",
        "USD" to "$",
        "EUR" to "€",
        "GBP" to "£",
        "JPY" to "¥",
        "KRW" to "₩",
    )

    private val MINOR_DIGITS = mapOf(
        "CNY" to 2,
        "USD" to 2,
        "EUR" to 2,
        "GBP" to 2,
        "JPY" to 0,
        "KRW" to 0,
    )

    private const val MAX_RATIO = 10_000L
    private const val MAX_WHOLE_DIGITS = 15

    /** A currency code as stored: trimmed and upper-cased. */
    fun normalize(currency: String): String = currency.trim().uppercase(Locale.ROOT)

    /** Number of decimal digits used by [currency]'s minor unit (JPY has none). */
    fun minorDigits(currency: String): Int = MINOR_DIGITS[normalize(currency)] ?: 2

    /** Display prefix for [currency]; unknown codes fall back to a code-and-space prefix. */
    fun symbol(currency: String): String {
        val code = normalize(currency)
        return SYMBOLS[code] ?: "$code "
    }

    /**
     * Splits [amountMinor] by integer ratios, without drift: `partnerMinor` is the rounded
     * down share and the remaining minor unit (at most one) stays with the payer's side
     * (`selfMinor`). The two parts always sum to [amountMinor]. A pair of zero ratios means
     * an even split, and a negative amount is treated as zero.
     */
    fun split(amountMinor: Long, ratioSelf: Long, ratioPartner: Long): Split {
        val amount = amountMinor.coerceAtLeast(0L)
        var selfRatio = ratioSelf.coerceAtLeast(0L)
        var partnerRatio = ratioPartner.coerceAtLeast(0L)
        if (selfRatio == 0L && partnerRatio == 0L) {
            selfRatio = 1L
            partnerRatio = 1L
        }
        require(selfRatio <= MAX_RATIO && partnerRatio <= MAX_RATIO) { "split ratios are too large" }
        val totalRatio = selfRatio + partnerRatio
        // (amount / total) * ratio + ((amount % total) * ratio) / total is exactly the
        // floor of amount * ratio / total and cannot overflow for realistic amounts.
        val partner = (amount / totalRatio) * partnerRatio +
            ((amount % totalRatio) * partnerRatio) / totalRatio
        return Split(amount - partner, partner)
    }

    /** Distinct currencies present in [entries], sorted. Zero-value rows are ignored. */
    fun currencies(entries: List<ExpenseEntry>): List<String> =
        entries.asSequence()
            .filter { it.amountMinor > 0L }
            .map { normalize(it.currency) }
            .distinct()
            .sorted()
            .toList()

    /** True when the list mixes currencies and therefore cannot be added up as one number. */
    fun isMixedCurrency(entries: List<ExpenseEntry>): Boolean = currencies(entries).size > 1

    /**
     * Net amount paid by self minus the amount paid by partner, in minor units, for a list
     * that uses exactly one currency. Positive means self paid more.
     *
     * @throws IllegalArgumentException when [entries] contains more than one currency.
     */
    fun balance(entries: List<ExpenseEntry>): Long {
        val present = currencies(entries)
        require(present.size <= 1) { "mixed currencies cannot be added: $present" }
        return balance(entries, present.firstOrNull() ?: "CNY")
    }

    /** Net amount paid by self minus the amount paid by partner, within [currency]. */
    fun balance(entries: List<ExpenseEntry>, currency: String): Long {
        val code = normalize(currency)
        var total = 0L
        for (entry in entries) {
            if (entry.amountMinor <= 0L) continue
            if (normalize(entry.currency) != code) continue
            total += if (entry.payer == Payer.SELF) entry.amountMinor else -entry.amountMinor
        }
        return total
    }

    /** Signed net per currency, suitable for a "who owes whom" line per currency. */
    fun balancesByCurrency(entries: List<ExpenseEntry>): Map<String, Long> {
        val result = sortedMapOf<String, Long>()
        for (entry in entries) {
            if (entry.amountMinor <= 0L) continue
            val code = normalize(entry.currency)
            val signed = if (entry.payer == Payer.SELF) entry.amountMinor else -entry.amountMinor
            result[code] = (result[code] ?: 0L) + signed
        }
        return result
    }

    /** Sum of every paid amount per currency (no currency is combined with another). */
    fun totalsByCurrency(entries: List<ExpenseEntry>): Map<String, Long> {
        val result = sortedMapOf<String, Long>()
        for (entry in entries) {
            if (entry.amountMinor <= 0L) continue
            val code = normalize(entry.currency)
            result[code] = (result[code] ?: 0L) + entry.amountMinor
        }
        return result
    }

    /**
     * What the partner owes self under the given split ratios, in minor units, for a
     * single-currency list. Positive = partner owes self; negative = self owes partner.
     *
     * @throws IllegalArgumentException when [entries] mixes currencies.
     */
    fun settlement(entries: List<ExpenseEntry>, ratioSelf: Long = 1L, ratioPartner: Long = 1L): Long {
        val present = currencies(entries)
        require(present.size <= 1) { "mixed currencies cannot be settled as one balance: $present" }
        return settlement(entries, present.firstOrNull() ?: "CNY", ratioSelf, ratioPartner)
    }

    /** What the partner owes self under the split ratios, within [currency] only. */
    fun settlement(
        entries: List<ExpenseEntry>,
        currency: String,
        ratioSelf: Long = 1L,
        ratioPartner: Long = 1L,
    ): Long {
        val code = normalize(currency)
        var owedToSelf = 0L
        for (entry in entries) {
            if (entry.amountMinor <= 0L) continue
            if (normalize(entry.currency) != code) continue
            val parts = split(entry.amountMinor, ratioSelf, ratioPartner)
            owedToSelf += if (entry.payer == Payer.SELF) parts.partnerMinor else -parts.selfMinor
        }
        return owedToSelf
    }

    /** Total spent in [currency] during [month]; other currencies and months are ignored. */
    fun totalForMonth(entries: List<ExpenseEntry>, currency: String, month: YearMonth): Long {
        val code = normalize(currency)
        var total = 0L
        for (entry in entries) {
            if (entry.amountMinor <= 0L) continue
            if (normalize(entry.currency) != code) continue
            if (YearMonth.from(entry.date) != month) continue
            total += entry.amountMinor
        }
        return total
    }

    /**
     * Parses a user-entered decimal amount into exact minor units. Returns `null` for an
     * empty value, a sign, separators other than one dot, more decimal places than the
     * currency allows, an overflow-sized value, or a zero amount. A missing whole part
     * (".50") and a missing fraction ("12.") are accepted.
     */
    fun parseAmountToMinor(raw: String, currency: String): Long? {
        val digits = minorDigits(currency)
        val text = raw.trim().replace(" ", "")
        if (text.isEmpty()) return null
        if (!text.matches(Regex("""\d*(\.\d*)?"""))) return null
        val parts = text.split(".")
        if (parts.size > 2) return null
        val whole = parts[0]
        val fraction = if (parts.size == 2) parts[1] else ""
        if (whole.isEmpty() && fraction.isEmpty()) return null
        if (whole.length > MAX_WHOLE_DIGITS) return null
        if (fraction.length > digits) return null
        val wholeMinor = if (whole.isEmpty()) 0L else whole.toLongOrNull() ?: return null
        val scale = pow10(digits)
        val padded = fraction.padEnd(digits, '0')
        val fractionMinor = if (digits == 0) 0L else padded.toLongOrNull() ?: return null
        val minor = wholeMinor * scale + fractionMinor
        return minor.takeIf { it > 0L }
    }

    /** Formats exact minor units with the currency prefix, e.g. `¥12.50` or `-¥1.50`. */
    fun formatMinor(amountMinor: Long, currency: String): String {
        val code = normalize(currency)
        val digits = minorDigits(code)
        val scale = pow10(digits)
        val negative = amountMinor < 0L
        val magnitude = if (amountMinor == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(amountMinor)
        val whole = magnitude / scale
        val fraction = magnitude % scale
        val body = if (digits == 0) {
            whole.toString()
        } else {
            whole.toString() + "." + fraction.toString().padStart(digits, '0')
        }
        return (if (negative) "-" else "") + symbol(code) + body
    }

    /** Budget progress 0..100; no cap or negative spend reads as 0. */
    fun budgetPercent(spentMinor: Long, capMinor: Long): Int {
        if (capMinor <= 0L || spentMinor <= 0L) return 0
        val ratio = spentMinor.toDouble() / capMinor.toDouble()
        return (ratio * 100.0).toInt().coerceIn(0, 100)
    }

    /** Savings-goal progress 0..100; a missing target reads as 0. */
    fun goalPercent(savedMinor: Long, targetMinor: Long): Int {
        if (targetMinor <= 0L || savedMinor <= 0L) return 0
        val ratio = savedMinor.toDouble() / targetMinor.toDouble()
        return (ratio * 100.0).toInt().coerceIn(0, 100)
    }

    private fun pow10(digits: Int): Long {
        var value = 1L
        repeat(digits) { value *= 10L }
        return value
    }
}
