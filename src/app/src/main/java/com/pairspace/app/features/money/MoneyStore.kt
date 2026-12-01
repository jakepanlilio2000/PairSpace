// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.money

import com.pairspace.app.domain.CurrencyCatalog

import android.content.Context
import com.pairspace.app.domain.ExpenseEntry
import com.pairspace.app.domain.ExpenseSplit
import com.pairspace.app.domain.Payer
import com.pairspace.app.features.beta.BetaStore
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Monthly spending cap for one currency, in minor units. A cap of zero means "not set". */
data class MonthlyBudget(
    val currency: String = "CNY",
    val capMinor: Long = 0L,
)

/** A savings goal in one currency, tracked in minor units. */
data class SavingsGoal(
    val id: String,
    val name: String,
    val targetMinor: Long,
    val savedMinor: Long,
    val currency: String,
    val createdAt: Long,
)

/**
 * Persistence for the shared-money module: expenses, the monthly cap and savings goals live
 * as small JSON blobs in [BetaStore]. Every call is small and meant to run off the main thread
 * from [ExpensesActivity]; unreadable records are skipped instead of failing the whole screen.
 */
class MoneyStore(context: Context) {

    private val beta = BetaStore(context)

    // ------------------------------------------------------------------ expenses

    fun expenses(): List<ExpenseEntry> {
        val root = beta.getJson(BetaStore.MODULE_MONEY, KEY_EXPENSES) ?: return emptyList()
        val items = root.optJSONArray("items") ?: return emptyList()
        val result = ArrayList<ExpenseEntry>(items.length())
        for (position in 0 until items.length()) {
            decodeExpense(items.optJSONObject(position))?.let { result.add(it) }
        }
        return result.sortedWith(compareByDescending<ExpenseEntry> { it.createdAt }.thenBy { it.id })
    }

    fun addExpense(entry: ExpenseEntry) {
        saveExpenses(expenses() + entry)
    }

    fun deleteExpense(entryId: String) {
        saveExpenses(expenses().filterNot { it.id == entryId })
    }

    private fun saveExpenses(entries: List<ExpenseEntry>) {
        val items = JSONArray()
        for (entry in entries) items.put(encodeExpense(entry))
        beta.putJson(BetaStore.MODULE_MONEY, KEY_EXPENSES, JSONObject().put("items", items))
    }

    // -------------------------------------------------------------------- budget

    fun budget(): MonthlyBudget {
        val root = beta.getJson(BetaStore.MODULE_MONEY, KEY_BUDGET) ?: return MonthlyBudget()
        val currency = ExpenseSplit.normalize(root.optString("currency", "CNY"))
        val cap = root.optLong("capMinor", 0L).coerceAtLeast(0L)
        return MonthlyBudget(currency, cap)
    }

    fun saveBudget(budget: MonthlyBudget) {
        beta.putJson(
            BetaStore.MODULE_MONEY,
            KEY_BUDGET,
            JSONObject()
                .put("currency", ExpenseSplit.normalize(budget.currency))
                .put("capMinor", budget.capMinor.coerceAtLeast(0L)),
        )
    }

    // --------------------------------------------------------------------- goals

    fun goals(): List<SavingsGoal> {
        val root = beta.getJson(BetaStore.MODULE_MONEY, KEY_GOALS) ?: return emptyList()
        val items = root.optJSONArray("items") ?: return emptyList()
        val result = ArrayList<SavingsGoal>(items.length())
        for (position in 0 until items.length()) {
            decodeGoal(items.optJSONObject(position))?.let { result.add(it) }
        }
        return result.sortedBy { it.createdAt }
    }

    fun replaceGoals(goals: List<SavingsGoal>) {
        val items = JSONArray()
        for (goal in goals) items.put(encodeGoal(goal))
        beta.putJson(BetaStore.MODULE_MONEY, KEY_GOALS, JSONObject().put("items", items))
    }

    // ------------------------------------------------------------------- decoding

    private fun encodeExpense(entry: ExpenseEntry): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("description", entry.description)
        .put("amountMinor", entry.amountMinor)
        .put("currency", ExpenseSplit.normalize(entry.currency))
        .put("payer", entry.payer.name)
        .put("date", entry.date.toString())
        .put("createdAt", entry.createdAt)

    private fun decodeExpense(json: JSONObject?): ExpenseEntry? {
        if (json == null) return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val amount = json.optLong("amountMinor", 0L)
        if (amount <= 0L) return null
        val date = runCatching { LocalDate.parse(json.optString("date")) }.getOrNull() ?: return null
        val payer = runCatching { Payer.valueOf(json.optString("payer", Payer.SELF.name)) }
            .getOrDefault(Payer.SELF)
        val currency = ExpenseSplit.normalize(json.optString("currency", "CNY"))
        return ExpenseEntry(
            id = id,
            description = json.optString("description"),
            amountMinor = amount,
            currency = if (currency.isBlank()) "CNY" else currency,
            payer = payer,
            date = date,
            createdAt = json.optLong("createdAt", 0L),
        )
    }

    private fun encodeGoal(goal: SavingsGoal): JSONObject = JSONObject()
        .put("id", goal.id)
        .put("name", goal.name)
        .put("targetMinor", goal.targetMinor)
        .put("savedMinor", goal.savedMinor)
        .put("currency", ExpenseSplit.normalize(goal.currency))
        .put("createdAt", goal.createdAt)

    private fun decodeGoal(json: JSONObject?): SavingsGoal? {
        if (json == null) return null
        val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val target = json.optLong("targetMinor", 0L)
        if (target <= 0L) return null
        val currency = ExpenseSplit.normalize(json.optString("currency", "CNY"))
        return SavingsGoal(
            id = id,
            name = json.optString("name").ifBlank { "Goal" },
            targetMinor = target,
            savedMinor = json.optLong("savedMinor", 0L).coerceAtLeast(0L),
            currency = if (currency.isBlank()) "CNY" else currency,
            createdAt = json.optLong("createdAt", 0L),
        )
    }

    companion object {
        private const val KEY_EXPENSES = "expenses"
        private const val KEY_BUDGET = "budget"
        private const val KEY_GOALS = "goals"

        /** Currencies offered by the form; [ExpenseSplit] still understands any ISO code. */
        val OFFERED_CURRENCIES: List<String> get() = CurrencyCatalog.commonFirst().map { it.code }
    }
}


