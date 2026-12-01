// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.ExpenseEntry
import com.pairspace.app.domain.ExpenseSplit
import com.pairspace.app.domain.Payer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

/**
 * Contract for the shared-money rules (`domain/ExpenseSplit.kt`).
 *
 * Every amount is a `Long` in minor units, so the properties that matter are: a split always
 * adds back up to the original amount (no lost or invented minor unit), currencies are never
 * silently added together, the settlement is exactly the difference of the two shares, and
 * parsing/formatting round-trip without floating point drift.
 */
class ExpenseSplitTest {

    private val day = LocalDate.of(2026, 12, 1)

    private fun entry(
        amount: Long,
        payer: Payer = Payer.SELF,
        currency: String = "CNY",
        date: LocalDate = day,
        id: String = "entry-${amount}-${payer.name}-$currency-${date}",
    ): ExpenseEntry = ExpenseEntry(
        id = id,
        description = "shared expense",
        amountMinor = amount,
        currency = currency,
        payer = payer,
        date = date,
        createdAt = 0L,
    )

    // --------------------------------------------------------------------------- split

    @Test
    fun `split keeps the exact total`() {
        val odd = ExpenseSplit.split(1001L, 1L, 1L)
        assertEquals("the odd minor unit stays with the paying side", 501L, odd.selfMinor)
        assertEquals(500L, odd.partnerMinor)
        assertEquals("a split must not lose a minor unit", 1001L, odd.totalMinor)

        val even = ExpenseSplit.split(1000L, 1L, 1L)
        assertEquals(500L, even.selfMinor)
        assertEquals(500L, even.partnerMinor)
        assertEquals(1000L, even.totalMinor)
    }

    @Test
    fun `split respects uneven ratios`() {
        val oneToTwo = ExpenseSplit.split(1000L, 1L, 2L)
        assertEquals(334L, oneToTwo.selfMinor)
        assertEquals(666L, oneToTwo.partnerMinor)
        assertEquals(1000L, oneToTwo.totalMinor)

        val twoToOne = ExpenseSplit.split(1000L, 2L, 1L)
        assertEquals(667L, twoToOne.selfMinor)
        assertEquals(333L, twoToOne.partnerMinor)
        assertEquals(1000L, twoToOne.totalMinor)
    }

    @Test
    fun `split falls back to an even split when both ratios are zero`() {
        assertEquals(ExpenseSplit.split(501L, 1L, 1L), ExpenseSplit.split(501L, 0L, 0L))
        assertEquals(501L, ExpenseSplit.split(501L, 0L, 0L).totalMinor)
    }

    @Test
    fun `split never loses a minor unit for any small amount`() {
        for (amount in 0L..500L) {
            val parts = ExpenseSplit.split(amount, 1L, 1L)
            assertEquals("amount $amount", amount, parts.totalMinor)
            assertTrue("self share must not be smaller: $parts", parts.selfMinor >= parts.partnerMinor)
        }
    }

    @Test
    fun `split treats a negative amount as zero`() {
        val parts = ExpenseSplit.split(-500L, 1L, 1L)
        assertEquals(0L, parts.selfMinor)
        assertEquals(0L, parts.partnerMinor)
        assertEquals(0L, parts.totalMinor)
    }

    // ------------------------------------------------------------------------- balance

    @Test
    fun `balance nets what each side paid`() {
        val entries = listOf(
            entry(1000L),
            entry(250L),
            entry(400L, payer = Payer.PARTNER),
        )
        assertEquals("self paid 1250, partner paid 400", 850L, ExpenseSplit.balance(entries))
        assertEquals(850L, ExpenseSplit.balance(entries, "CNY"))
    }

    @Test
    fun `balance rejects mixed currencies`() {
        val mixed = listOf(entry(1000L, currency = "CNY"), entry(500L, currency = "USD"))
        val error = assertThrows(IllegalArgumentException::class.java) {
            ExpenseSplit.balance(mixed)
        }
        assertTrue("message should name the currencies: ${error.message}", error.message.orEmpty().contains("CNY"))
        assertTrue("isMixedCurrency must agree", ExpenseSplit.isMixedCurrency(mixed))
        assertFalse(ExpenseSplit.isMixedCurrency(listOf(entry(1L), entry(2L))))
    }

    @Test
    fun `balance ignores zero and negative rows`() {
        val entries = listOf(entry(0L), entry(-500L), entry(1000L))
        assertEquals(1000L, ExpenseSplit.balance(entries))
        assertEquals(0L, ExpenseSplit.balance(emptyList()))
    }

    // ---------------------------------------------------------------------- settlement

    @Test
    fun `settlement is half the difference`() {
        val entries = listOf(entry(1000L), entry(400L, payer = Payer.PARTNER))
        assertEquals("partner owes 500, self owes 200", 300L, ExpenseSplit.settlement(entries))
    }

    @Test
    fun `settlement of an odd amount never invents a unit`() {
        val entries = listOf(entry(1001L))
        assertEquals(500L, ExpenseSplit.settlement(entries))
        assertEquals(1001L, ExpenseSplit.split(1001L, 1L, 1L).totalMinor)
    }

    @Test
    fun `settlement supports uneven ratios`() {
        val entries = listOf(entry(1000L))
        assertEquals(666L, ExpenseSplit.settlement(entries, 1L, 2L))
        val partnerPaid = listOf(entry(1000L, payer = Payer.PARTNER))
        assertEquals("self owes its 2/3 share", -667L, ExpenseSplit.settlement(partnerPaid, 2L, 1L))
    }

    @Test
    fun `settlement per currency ignores the other currency`() {
        val entries = listOf(
            entry(1000L, currency = "CNY"),
            entry(500L, payer = Payer.PARTNER, currency = "USD"),
        )
        assertEquals(500L, ExpenseSplit.settlement(entries, "CNY"))
        assertEquals(-250L, ExpenseSplit.settlement(entries, "USD"))
    }

    // ------------------------------------------------------------------ per currency

    @Test
    fun `totals by currency never combine currencies`() {
        val entries = listOf(
            entry(1000L, currency = "CNY"),
            entry(500L, currency = "CNY"),
            entry(200L, currency = "USD"),
        )
        assertEquals(mapOf("CNY" to 1500L, "USD" to 200L), ExpenseSplit.totalsByCurrency(entries))
        assertEquals(1700L, ExpenseSplit.totalsByCurrency(entries).values.sum())
    }

    @Test
    fun `balances by currency keeps the sign per currency`() {
        val entries = listOf(
            entry(1000L, currency = "CNY"),
            entry(400L, payer = Payer.PARTNER, currency = "CNY"),
            entry(200L, payer = Payer.PARTNER, currency = "USD"),
        )
        assertEquals(mapOf("CNY" to 600L, "USD" to -200L), ExpenseSplit.balancesByCurrency(entries))
    }

    @Test
    fun `currency codes are normalized and listed once`() {
        val entries = listOf(
            entry(10L, currency = "cny"),
            entry(20L, currency = "USD"),
            entry(30L, currency = "CNY"),
        )
        assertEquals(listOf("CNY", "USD"), ExpenseSplit.currencies(entries))
        assertEquals("yen has no decimal part", 0, ExpenseSplit.minorDigits("JPY"))
        assertEquals(0, ExpenseSplit.minorDigits("jpy"))
        assertEquals(2, ExpenseSplit.minorDigits("CNY"))
    }

    // --------------------------------------------------------------- parse and format

    @Test
    fun `parse amounts into exact minor units`() {
        assertEquals(1250L, ExpenseSplit.parseAmountToMinor("12.50", "CNY"))
        assertEquals(1250L, ExpenseSplit.parseAmountToMinor("12.5", "CNY"))
        assertEquals(50L, ExpenseSplit.parseAmountToMinor(".5", "CNY"))
        assertEquals(1200L, ExpenseSplit.parseAmountToMinor("12.", "CNY"))
        assertEquals(1L, ExpenseSplit.parseAmountToMinor("0.01", "CNY"))
    }

    @Test
    fun `parse rejects malformed or zero values`() {
        val invalid = listOf("", "   ", "abc", "-2.00", "1,50", "1.234", ".", "0", "0.00")
        for (raw in invalid) {
            assertNull("'$raw' must not parse", ExpenseSplit.parseAmountToMinor(raw, "CNY"))
        }
        assertNull("16 whole digits are too large", ExpenseSplit.parseAmountToMinor("1234567890123456", "CNY"))
    }

    @Test
    fun `parse uses the currency decimal size`() {
        assertEquals(500L, ExpenseSplit.parseAmountToMinor("500", "JPY"))
        assertNull("yen has no fraction", ExpenseSplit.parseAmountToMinor("5.5", "JPY"))
        assertEquals(500L, ExpenseSplit.parseAmountToMinor("500", "KRW"))
    }

    @Test
    fun `format amounts without float drift`() {
        assertEquals("¥0.00", ExpenseSplit.formatMinor(0L, "CNY"))
        assertEquals("¥1.50", ExpenseSplit.formatMinor(150L, "CNY"))
        assertEquals("¥1234.56", ExpenseSplit.formatMinor(123456L, "CNY"))
        assertEquals("-¥1.50", ExpenseSplit.formatMinor(-150L, "CNY"))
        assertEquals("$0.05", ExpenseSplit.formatMinor(5L, "USD"))
        assertEquals("¥500", ExpenseSplit.formatMinor(500L, "JPY"))
    }

    @Test
    fun `format and parse round trip`() {
        for (amount in listOf(1L, 99L, 100L, 150L, 123456L, 9_999_999L)) {
            val text = ExpenseSplit.formatMinor(amount, "CNY")
            val parsed = ExpenseSplit.parseAmountToMinor(text.removePrefix("¥"), "CNY")
            assertEquals("round trip failed for $text", amount, parsed)
        }
    }

    // ------------------------------------------------------------------ budget/month

    @Test
    fun `month total filters currency and month`() {
        val entries = listOf(
            entry(1000L, date = LocalDate.of(2026, 12, 1)),
            entry(500L, date = LocalDate.of(2026, 11, 30)),
            entry(250L, date = LocalDate.of(2026, 12, 20)),
            entry(700L, currency = "USD", date = LocalDate.of(2026, 12, 2)),
        )
        assertEquals(
            1250L,
            ExpenseSplit.totalForMonth(entries, "CNY", YearMonth.of(2026, 12)),
        )
        assertEquals(
            500L,
            ExpenseSplit.totalForMonth(entries, "CNY", YearMonth.of(2026, 11)),
        )
        assertEquals(
            700L,
            ExpenseSplit.totalForMonth(entries, "USD", YearMonth.of(2026, 12)),
        )
    }

    @Test
    fun `budget percent is clamped`() {
        assertEquals(0, ExpenseSplit.budgetPercent(0L, 10_000L))
        assertEquals(25, ExpenseSplit.budgetPercent(2_500L, 10_000L))
        assertEquals(100, ExpenseSplit.budgetPercent(10_000L, 10_000L))
        assertEquals(100, ExpenseSplit.budgetPercent(20_000L, 10_000L))
        assertEquals("no cap reads as zero", 0, ExpenseSplit.budgetPercent(2_000L, 0L))
        assertEquals("negative spend reads as zero", 0, ExpenseSplit.budgetPercent(-100L, 10_000L))
    }

    @Test
    fun `goal percent is clamped`() {
        assertEquals(25, ExpenseSplit.goalPercent(2_500L, 10_000L))
        assertEquals(0, ExpenseSplit.goalPercent(0L, 10_000L))
        assertEquals(0, ExpenseSplit.goalPercent(100L, 0L))
        assertEquals(100, ExpenseSplit.goalPercent(15_000L, 10_000L))
        assertEquals(0, ExpenseSplit.goalPercent(-50L, 10_000L))
    }

    @Test
    fun `large sums stay exact`() {
        val entries = (0 until 1_000).map { position ->
            entry(7L, date = day.plusDays((position % 28).toLong()), id = "row-$position")
        }
        assertEquals(7_000L, ExpenseSplit.totalsByCurrency(entries)["CNY"])
        assertEquals(7_000L, ExpenseSplit.balance(entries))
        val splitTotal = entries.sumOf { ExpenseSplit.split(it.amountMinor, 1L, 1L).totalMinor }
        assertEquals(7_000L, splitTotal)
    }
}
