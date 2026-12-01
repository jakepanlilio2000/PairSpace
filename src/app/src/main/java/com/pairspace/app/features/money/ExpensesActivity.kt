// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.money

import android.app.DatePickerDialog
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.pairspace.app.core.Ids
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.ExpenseEntry
import com.pairspace.app.domain.CurrencyCatalog
import com.pairspace.app.domain.ExpenseSplit
import com.pairspace.app.domain.Payer
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui
import java.time.LocalDate
import java.time.YearMonth

/**
 * Shared-money screen (offline private beta module).
 *
 * The couple logs what each of them paid, sees the running "who owes whom" balance per
 * currency, a monthly spending cap with progress, and savings goals. Every amount is a
 * `Long` in minor units from `ExpenseSplit`, so the balance shown here never drifts.
 *
 * Reads and writes go through [MoneyStore] on the shared background executor; drafts in the
 * add form survive a rotation or process death through [onSaveInstanceState].
 */
class ExpensesActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var store: MoneyStore

    private lateinit var headerCard: LinearLayout
    private lateinit var budgetCard: LinearLayout
    private lateinit var goalsList: LinearLayout
    private lateinit var expensesList: LinearLayout
    private lateinit var currencyChoices: LinearLayout
    private lateinit var currencyLabel: android.widget.TextView
    private lateinit var payerChoices: LinearLayout
    private lateinit var dateButton: TextView
    private lateinit var descriptionInput: EditText
    private lateinit var amountInput: EditText
    private lateinit var addButton: TextView

    private var partnerName = "Partner"
    private var formCurrency = "CNY"
    private var formPayer = Payer.SELF
    private var formDate: LocalDate = TimeFmt.today()
    private var renderGeneration = 0

    private var draftDescription: String? = null
    private var draftAmount: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        store = MoneyStore(this)
        restoreDraft(savedInstanceState)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar("Shared money") { finish() })
        page.addView(ui.text("Who paid what, and where the month is going.", 13f, palette.inkSoft))
        page.addView(ui.space(12))

        headerCard = ui.vertical(0)
        page.addView(headerCard)

        page.addView(Colorful.run { ui.coloredSection("Add an expense", palette.accent2) })
        page.addView(buildExpenseForm())

        page.addView(Colorful.run { ui.coloredSection("Monthly cap", palette.accent4) })
        budgetCard = ui.vertical(0)
        page.addView(budgetCard)

        page.addView(Colorful.run { ui.coloredSection("Savings goals", palette.accent3) })
        goalsList = ui.vertical(0)
        page.addView(goalsList)
        page.addView(ui.secondaryButton("Add a savings goal") { showGoalDialog() })

        page.addView(Colorful.run { ui.coloredSection("Recent expenses", palette.primary) })
        expensesList = ui.vertical(0)
        page.addView(expensesList)

        setContentView(ui.scroll(page))
        render()
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        if (::expensesList.isInitialized) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DESCRIPTION, descriptionInput.text.toString())
        outState.putString(KEY_AMOUNT, amountInput.text.toString())
        outState.putString(KEY_CURRENCY, formCurrency)
        outState.putString(KEY_PAYER, formPayer.name)
        outState.putString(KEY_DATE, formDate.toString())
    }

    private fun restoreDraft(state: Bundle?) {
        if (state == null) return
        draftDescription = state.getString(KEY_DESCRIPTION)
        draftAmount = state.getString(KEY_AMOUNT)
        state.getString(KEY_CURRENCY)?.let { raw ->
            if (raw.isNotBlank()) formCurrency = ExpenseSplit.normalize(raw)
        }
        state.getString(KEY_PAYER)?.let { raw ->
            formPayer = runCatching { Payer.valueOf(raw) }.getOrDefault(Payer.SELF)
        }
        TimeFmt.parseDateOrNull(state.getString(KEY_DATE))?.let { formDate = it }
    }

    // ------------------------------------------------------------------ add form

    private fun buildExpenseForm(): LinearLayout {
        val card = ui.card(16)
        card.addView(ui.label("What was it"))
        descriptionInput = ui.input("Dinner, train tickets, groceries", maxLength = 80).apply {
            if (!draftDescription.isNullOrBlank()) setText(draftDescription)
        }
        card.addView(descriptionInput)

        card.addView(ui.label("Amount"))
        amountInput = ui.input("0.00", android.text.InputType.TYPE_CLASS_NUMBER or
            android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL, maxLength = 12).apply {
            if (!draftAmount.isNullOrBlank()) setText(draftAmount)
        }
        card.addView(amountInput)

        card.addView(ui.label("Currency"))
        currencyChoices = ui.horizontal()
        card.addView(choiceScroller(currencyChoices))
        fillChoices(
            currencyChoices,
            CurrencyCatalog.COMMON.map { it to it },
            { formCurrency },
        ) { picked -> formCurrency = picked }
        currencyLabel = ui.text("", 13f, palette.inkSoft)
        card.addView(currencyLabel)
        card.addView(ui.secondaryButton("All currencies (ISO 4217)…") { showCurrencyPicker() })
        updateCurrencyLabel()

        card.addView(ui.space(6))
        card.addView(ui.label("Who paid"))
        payerChoices = ui.horizontal()
        card.addView(choiceScroller(payerChoices))
        fillPayerChoices()

        card.addView(ui.space(6))
        card.addView(ui.label("Date"))
        dateButton = ui.secondaryButton("Date · ${dateLabel(formDate)}") { showDatePicker() }
        card.addView(dateButton)

        card.addView(ui.space(10))
        addButton = ui.primaryButton("Add expense") { submitExpense() }
        card.addView(addButton)
        return card
    }

    private fun fillChoices(
        container: LinearLayout,
        options: List<Pair<String, String>>,
        selected: () -> String,
        onPick: (String) -> Unit,
    ) {
        container.removeAllViews()
        for ((value, label) in options) {
            container.addView(ui.chip(label, value == selected()) {
                onPick(value)
                fillChoices(container, options, selected, onPick)
            })
        }
    }

    private fun fillPayerChoices() {
        fillChoices(
            payerChoices,
            listOf(Payer.SELF.name to "Me", Payer.PARTNER.name to partnerName),
            { formPayer.name },
        ) { picked -> formPayer = runCatching { Payer.valueOf(picked) }.getOrDefault(Payer.SELF) }
    }

    private fun choiceScroller(row: LinearLayout): HorizontalScrollView =
        HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            // The choice row keeps its natural width inside the scroller so narrow screens
            // can swipe the chips instead of clipping the last one.
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(row)
        }

    private fun showDatePicker() {
        DatePickerDialog(
            this,
            { _, year, month, day -> formDate = LocalDate.of(year, month + 1, day); updateDateButton() },
            formDate.year,
            formDate.monthValue - 1,
            formDate.dayOfMonth,
        ).show()
    }

    private fun updateDateButton() {
        dateButton.text = "Date · ${dateLabel(formDate)}"
    }

    private fun dateLabel(date: LocalDate): String =
        "${date.dayOfMonth} ${date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} ${date.year}"

    private fun submitExpense() {
        val description = descriptionInput.text.toString().trim()
        if (description.isEmpty()) {
            ui.toast("Add a short description")
            return
        }
        val amount = ExpenseSplit.parseAmountToMinor(amountInput.text.toString(), formCurrency)
        if (amount == null) {
            ui.toast("Enter an amount greater than zero")
            return
        }
        val entry = ExpenseEntry(
            id = Ids.newId(),
            description = description,
            amountMinor = amount,
            currency = formCurrency,
            payer = formPayer,
            date = formDate,
            createdAt = System.currentTimeMillis(),
        )
        addButton.isEnabled = false
        runIo {
            val result = runCatching { store.addExpense(entry) }
            runOnUi {
                if (isGone()) return@runOnUi
                addButton.isEnabled = true
                result.onSuccess {
                    descriptionInput.setText("")
                    amountInput.setText("")
                    formDate = TimeFmt.today()
                    updateDateButton()
                    ui.toast("Expense saved")
                    render()
                }.onFailure { ui.toast("Could not save the expense") }
            }
        }
    }

    // --------------------------------------------------------------------- render

    private data class Snapshot(
        val expenses: List<ExpenseEntry>,
        val budget: MonthlyBudget,
        val goals: List<SavingsGoal>,
        val partnerName: String,
    )

    private fun render() {
        val generation = ++renderGeneration
        runIo {
            val snapshot = Snapshot(
                expenses = runCatching { store.expenses() }.getOrDefault(emptyList()),
                budget = runCatching { store.budget() }.getOrDefault(MonthlyBudget()),
                goals = runCatching { store.goals() }.getOrDefault(emptyList()),
                partnerName = runCatching { repos.currentCouple()?.partner?.nickname }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "Partner",
            )
            runOnUi {
                if (isGone() || generation != renderGeneration) return@runOnUi
                partnerName = snapshot.partnerName
                fillPayerChoices()
                renderHeader(snapshot.expenses)
                renderBudget(snapshot.expenses, snapshot.budget)
                renderGoals(snapshot.goals)
                renderExpenses(snapshot.expenses)
            }
        }
    }

    private fun renderHeader(expenses: List<ExpenseEntry>) {
        headerCard.removeAllViews()
        val card = Colorful.run { ui.gradientCard(palette.heroStart, palette.heroEnd) }
        card.addView(ui.text("SHARED BALANCE", 11f, palette.onHero, medium = true))
        card.addView(ui.space(6))

        val balances = ExpenseSplit.balancesByCurrency(expenses)
        when {
            expenses.isEmpty() -> {
                card.addView(ui.text("No expenses yet", 24f, palette.onHero, light = true))
                card.addView(ui.space(4))
                card.addView(ui.text("Add the first shared expense below.", 13f, palette.onHero))
            }

            balances.size > 1 -> {
                card.addView(ui.text("Mixed currencies", 24f, palette.onHero, light = true))
                card.addView(ui.space(6))
                for (currency in balances.keys) {
                    val owed = ExpenseSplit.settlement(expenses, currency)
                    card.addView(ui.text(settlementLabel(currency, owed), 13f, palette.onHero))
                }
            }

            else -> {
                val currency = balances.keys.firstOrNull() ?: "CNY"
                val owed = ExpenseSplit.settlement(expenses, currency)
                val headline = when {
                    owed > 0L -> "$partnerName owes you"
                    owed < 0L -> "You owe $partnerName"
                    else -> "All settled"
                }
                card.addView(ui.text(headline, 24f, palette.onHero, light = true))
                if (owed != 0L) {
                    card.addView(ui.space(2))
                    card.addView(
                        ui.text(
                            ExpenseSplit.formatMinor(if (owed < 0L) -owed else owed, currency),
                            30f,
                            palette.onHero,
                            light = true,
                        ),
                    )
                }
                card.addView(ui.space(6))
                card.addView(ui.text(expenseCountLabel(expenses.size), 12f, palette.onHero))
            }
        }
        headerCard.addView(card)
    }

    private fun settlementLabel(currency: String, owed: Long): String = when {
        owed > 0L -> "$currency · $partnerName owes you ${ExpenseSplit.formatMinor(owed, currency)}"
        owed < 0L -> "$currency · you owe $partnerName ${ExpenseSplit.formatMinor(-owed, currency)}"
        else -> "$currency · settled"
    }

    private fun expenseCountLabel(count: Int): String =
        if (count == 1) "1 shared expense" else "$count shared expenses"

    private fun renderBudget(expenses: List<ExpenseEntry>, budget: MonthlyBudget) {
        budgetCard.removeAllViews()
        if (budget.capMinor <= 0L) {
            val card = ui.card(16)
            card.addView(ui.text("No cap set", 16f, palette.ink, medium = true))
            card.addView(ui.space(4))
            card.addView(ui.body("A monthly cap turns the spending list into a simple progress bar."))
            card.addView(ui.secondaryButton("Set a monthly cap") { showBudgetDialog(budget) })
            budgetCard.addView(card)
            return
        }
        val month = YearMonth.now()
        val spent = ExpenseSplit.totalForMonth(expenses, budget.currency, month)
        val percent = ExpenseSplit.budgetPercent(spent, budget.capMinor)
        val card = ui.card(16)
        val top = ui.horizontal(Gravity.CENTER_VERTICAL)
        val title = ui.vertical(0).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        title.addView(ui.text(budget.currency, 12f, palette.inkFaint, medium = true))
        title.addView(ui.text(
            "${ExpenseSplit.formatMinor(spent, budget.currency)} of " +
                ExpenseSplit.formatMinor(budget.capMinor, budget.currency),
            19f,
            palette.ink,
            medium = true,
        ))
        top.addView(title)
        val edit = ui.text("Edit", 13f, palette.primary, medium = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            ui.minTarget(this)
            isClickable = true
            setOnClickListener { showBudgetDialog(budget) }
        }
        top.addView(edit)
        card.addView(top)
        card.addView(progressBar(percent, if (percent >= 100) palette.primary else palette.success))
        val remaining = budget.capMinor - spent
        val caption = when {
            remaining > 0L -> "$percent% used · ${ExpenseSplit.formatMinor(remaining, budget.currency)} left this month"
            remaining == 0L -> "$percent% used · exactly on the cap"
            else -> "$percent% used · over by ${ExpenseSplit.formatMinor(-remaining, budget.currency)}"
        }
        card.addView(ui.text(caption, 12f, palette.inkSoft))
        budgetCard.addView(card)
    }

    private fun renderGoals(goals: List<SavingsGoal>) {
        goalsList.removeAllViews()
        if (goals.isEmpty()) {
            goalsList.addView(ui.empty("No savings goals yet."))
            return
        }
        for (goal in goals) {
            val percent = ExpenseSplit.goalPercent(goal.savedMinor, goal.targetMinor)
            val card = Colorful.run { ui.tintedCard(palette.accent3) }
            card.addView(ui.text(goal.name, 16f, palette.ink, medium = true))
            card.addView(ui.space(3))
            card.addView(ui.text(
                "${ExpenseSplit.formatMinor(goal.savedMinor, goal.currency)} of " +
                    ExpenseSplit.formatMinor(goal.targetMinor, goal.currency),
                12f,
                palette.inkSoft,
            ))
            card.addView(progressBar(percent, palette.accent3))
            card.addView(ui.text("$percent% saved", 12f, palette.inkFaint))
            val actions = ui.horizontal(Gravity.CENTER_VERTICAL)
            actions.addView(ui.text("Add money", 13f, palette.primary, medium = true).apply {
                setPadding(ui.dp(4), ui.dp(8), ui.dp(16), ui.dp(8))
                ui.minTarget(this)
                isClickable = true
                setOnClickListener { showAddToGoalDialog(goal) }
            })
            actions.addView(ui.text("Remove", 13f, palette.inkFaint, medium = true).apply {
                setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
                ui.minTarget(this)
                isClickable = true
                setOnClickListener {
                    ui.confirm("Remove goal", "The goal is deleted on this device.", "Remove") {
                        runIo {
                            val remaining = runCatching { store.goals() }.getOrDefault(emptyList())
                                .filterNot { it.id == goal.id }
                            runCatching { store.replaceGoals(remaining) }
                            runOnUi { if (!isGone()) render() }
                        }
                    }
                }
            })
            card.addView(actions)
            goalsList.addView(card)
        }
    }

    private fun renderExpenses(expenses: List<ExpenseEntry>) {
        expensesList.removeAllViews()
        if (expenses.isEmpty()) {
            expensesList.addView(ui.empty("Nothing logged yet."))
            return
        }
        for (entry in expenses.take(50)) {
            val card = ui.card(14)
            val row = ui.horizontal(Gravity.CENTER_VERTICAL)
            val column = ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            column.addView(ui.text(entry.description, 15f, palette.ink))
            column.addView(ui.text(
                "${payerLabel(entry)} · ${dateLabel(entry.date)}",
                12f,
                palette.inkFaint,
            ))
            row.addView(column)
            row.addView(ui.text(
                ExpenseSplit.formatMinor(entry.amountMinor, entry.currency),
                15f,
                palette.ink,
                medium = true,
            ))
            val remove = ui.text("✕", 16f, palette.inkFaint).apply {
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), 0, 0, 0)
                ui.minTarget(this)
                isClickable = true
                setOnClickListener {
                    ui.confirm("Remove expense", "This entry is deleted on this device.", "Remove") {
                        deleteExpense(entry.id)
                    }
                }
            }
            row.addView(remove)
            card.addView(row)
            expensesList.addView(card)
        }
        if (expenses.size > 50) {
            expensesList.addView(ui.text("Showing the 50 most recent.", 12f, palette.inkFaint))
        }
    }

    private fun payerLabel(entry: ExpenseEntry): String =
        if (entry.payer == Payer.SELF) "Me" else partnerName

    private fun deleteExpense(entryId: String) {
        runIo {
            runCatching { store.deleteExpense(entryId) }
            runOnUi { if (!isGone()) render() }
        }
    }

    private fun progressBar(percent: Int, accent: Int): View = object : View(this) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.line }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }

        override fun onDraw(canvas: Canvas) {
            val barHeight = height.toFloat()
            if (barHeight <= 0f || width <= 0) return
            val radius = barHeight / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), barHeight, radius, radius, trackPaint)
            val fraction = percent.coerceIn(0, 100) / 100f
            if (fraction > 0f) {
                val right = (width * fraction).coerceAtLeast(barHeight).coerceAtMost(width.toFloat())
                canvas.drawRoundRect(0f, 0f, right, barHeight, radius, radius, fillPaint)
            }
        }
    }.apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ui.dp(8),
        ).apply {
            topMargin = ui.dp(9)
            bottomMargin = ui.dp(6)
        }
    }

    // ------------------------------------------------------------------- dialogs

    private fun showBudgetDialog(current: MonthlyBudget) {
        var currency = ExpenseSplit.normalize(current.currency).ifBlank { "CNY" }
        val content = ui.vertical(4)
        content.addView(ui.label("Currency"))
        val currencyRow = ui.horizontal()
        content.addView(choiceScroller(currencyRow))
        val input = ui.numericInput("Monthly cap, e.g. 500", maxLength = 12)
        content.addView(ui.label("Cap"))
        content.addView(input)
        content.addView(ui.text("The cap covers one calendar month.", 12f, palette.inkFaint))
        fillChoices(currencyRow, CurrencyCatalog.COMMON.map { it to it }, { currency }) {
            currency = it
        }
        ui.confirmWithView(
            title = "Monthly cap",
            content = content,
            positive = "Save",
            onConfirm = {
                val cap = ExpenseSplit.parseAmountToMinor(input.text.toString(), currency)
                if (cap != null) {
                    runIo {
                        runCatching { store.saveBudget(MonthlyBudget(currency, cap)) }
                        runOnUi { if (!isGone()) render() }
                    }
                }
            },
            validate = {
                val cap = ExpenseSplit.parseAmountToMinor(input.text.toString(), currency)
                if (cap == null) {
                    ui.toast("Enter an amount greater than zero")
                    false
                } else {
                    true
                }
            },
        )
    }

    private fun showGoalDialog() {
        var currency = formCurrency
        val content = ui.vertical(4)
        val nameInput = ui.input("Holiday fund", maxLength = 40)
        content.addView(ui.label("Goal name"))
        content.addView(nameInput)
        content.addView(ui.label("Target amount"))
        val targetInput = ui.numericInput("0.00", maxLength = 12)
        content.addView(targetInput)
        content.addView(ui.label("Currency"))
        val currencyRow = ui.horizontal()
        content.addView(choiceScroller(currencyRow))
        fillChoices(currencyRow, CurrencyCatalog.COMMON.map { it to it }, { currency }) {
            currency = it
        }
        ui.confirmWithView(
            title = "New savings goal",
            content = content,
            positive = "Add",
            onConfirm = {
                val name = nameInput.text.toString().trim()
                val target = ExpenseSplit.parseAmountToMinor(targetInput.text.toString(), currency)
                if (name.isNotEmpty() && target != null) {
                    val goal = SavingsGoal(
                        id = Ids.newId(),
                        name = name,
                        targetMinor = target,
                        savedMinor = 0L,
                        currency = currency,
                        createdAt = System.currentTimeMillis(),
                    )
                    runIo {
                        val goals = runCatching { store.goals() }.getOrDefault(emptyList()) + goal
                        runCatching { store.replaceGoals(goals) }
                        runOnUi { if (!isGone()) render() }
                    }
                }
            },
            validate = {
                val name = nameInput.text.toString().trim()
                val target = ExpenseSplit.parseAmountToMinor(targetInput.text.toString(), currency)
                when {
                    name.isEmpty() -> {
                        ui.toast("Give the goal a name")
                        false
                    }

                    target == null -> {
                        ui.toast("Enter a target greater than zero")
                        false
                    }

                    else -> true
                }
            },
        )
    }

    private fun showAddToGoalDialog(goal: SavingsGoal) {
        val content = ui.vertical(4)
        val amountInput = ui.numericInput("Amount to add", maxLength = 12)
        content.addView(ui.label("Add to ${goal.name}"))
        content.addView(amountInput)
        ui.confirmWithView(
            title = "Add to goal",
            content = content,
            positive = "Add",
            onConfirm = {
                val amount = ExpenseSplit.parseAmountToMinor(amountInput.text.toString(), goal.currency)
                if (amount != null) {
                    runIo {
                        val goals = runCatching { store.goals() }.getOrDefault(emptyList())
                            .map { if (it.id == goal.id) it.copy(savedMinor = it.savedMinor + amount) else it }
                        runCatching { store.replaceGoals(goals) }
                        runOnUi { if (!isGone()) render() }
                    }
                }
            },
            validate = {
                val amount = ExpenseSplit.parseAmountToMinor(amountInput.text.toString(), goal.currency)
                if (amount == null) {
                    ui.toast("Enter an amount greater than zero")
                    false
                } else {
                    true
                }
            },
        )
    }

    private companion object {
        const val KEY_DESCRIPTION = "money_draft_description"
        const val KEY_AMOUNT = "money_draft_amount"
        const val KEY_CURRENCY = "money_draft_currency"
        const val KEY_PAYER = "money_draft_payer"
        const val KEY_DATE = "money_draft_date"
    }
    /** Searchable ISO 4217 picker: one chip row cannot sensibly hold every currency. */
    private fun showCurrencyPicker() {
        val container = ui.vertical(16)
        val search = android.widget.EditText(this).apply {
            hint = "Search code or name"
            setSingleLine(true)
        }
        container.addView(search)
        val list = android.widget.ListView(this)
        container.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(360)))
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Currency")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .create()
        var shown = CurrencyCatalog.commonFirst()
        fun bind(rows: List<CurrencyCatalog.Currency>) {
            list.adapter = android.widget.ArrayAdapter(
                this@ExpensesActivity, android.R.layout.simple_list_item_1, rows.map { it.label },
            )
        }
        bind(shown)
        list.setOnItemClickListener { _, _, position, _ ->
            val picked = shown.getOrNull(position)?.code ?: return@setOnItemClickListener
            formCurrency = picked
            updateCurrencyLabel()
            dialog.dismiss()
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                shown = CurrencyCatalog.search(s?.toString().orEmpty())
                bind(shown)
            }
        })
        dialog.show()
    }

    private fun updateCurrencyLabel() {
        if (::currencyLabel.isInitialized) {
            currencyLabel.text = "${formCurrency} · ${CurrencyCatalog.name(formCurrency)}"
        }
    }
}


