package com.presentplus.app.feature.finance

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.Budget
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.SavingsGoal
import com.presentplus.app.domain.repository.FinanceRepository
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.YearMonth
import javax.inject.Inject

data class FinanceUiState(
    val currencyCode: String = "USD",
    val expenses: List<Expense> = emptyList(),
    val budgets: List<Budget> = emptyList(),
    val savingsGoals: List<SavingsGoal> = emptyList()
) {
    val totalIncome: Double get() = expenses.filter { it.type == "INCOME" }.sumOf { it.amount }
    val totalExpense: Double get() = expenses.filter { it.type == "EXPENSE" }.sumOf { it.amount }
    val balance: Double get() = totalIncome - totalExpense
}

@HiltViewModel
class FinanceViewModel @Inject constructor(
    private val financeRepository: FinanceRepository,
    private val lifeRepository: LifeAndSystemRepository,
    prefsDataSource: PresentPreferencesDataSource
) : ViewModel() {

    private val currentMonth = YearMonth.now().toString()

    val uiState: StateFlow<FinanceUiState> = combine(
        prefsDataSource.preferences,
        financeRepository.observeExpenses(),
        financeRepository.observeBudgets(currentMonth),
        financeRepository.observeSavingsGoals()
    ) { prefs, expenses, budgets, goals ->
        FinanceUiState(
            currencyCode = prefs.currencyCode,
            expenses = expenses,
            budgets = budgets,
            savingsGoals = goals
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FinanceUiState())

    fun addExpense(title: String, amount: Double, type: String, category: String) {
        viewModelScope.launch {
            financeRepository.saveExpense(
                Expense(title = title, amount = amount, type = type, category = category)
            )
            lifeRepository.incrementAchievement("MONEY_MINDFUL")
        }
    }

    fun deleteExpense(expense: Expense) {
        viewModelScope.launch { financeRepository.deleteExpense(expense) }
    }

    fun addSavingsGoal(name: String, target: Double) {
        viewModelScope.launch {
            financeRepository.saveSavingsGoal(SavingsGoal(name = name, targetAmount = target))
        }
    }

    fun contributeToGoal(goal: SavingsGoal, amount: Double) {
        viewModelScope.launch {
            financeRepository.saveSavingsGoal(goal.copy(currentAmount = goal.currentAmount + amount))
        }
    }

    suspend fun generateCsv(): String = financeRepository.exportExpensesCsv()
}

@Composable
fun FinanceScreen(
    onNavigateBack: () -> Unit,
    viewModel: FinanceViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showAddExpense by remember { mutableStateOf(false) }
    var showAddGoal by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("EXPENSE") }
    var category by remember { mutableStateOf("Food") }
    var goalName by remember { mutableStateOf("") }
    var goalTarget by remember { mutableStateOf("") }

    val csvLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val csv = viewModel.generateCsv()
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(csv.toByteArray())
                }
                Toast.makeText(context, "Finance CSV exported", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            PresentTopBar(
                title = "Personal Finance",
                onNavigateBack = onNavigateBack,
                actions = {
                    IconButton(onClick = { csvLauncher.launch("present_plus_finance.csv") }) {
                        Icon(Icons.Rounded.Download, contentDescription = "Export CSV", tint = colors.primaryText)
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddExpense = true },
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Add transaction")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                PresentCard {
                    Text("Net Balance", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = Formatters.formatCurrency(state.balance, state.currencyCode),
                        style = MaterialTheme.typography.displaySmall,
                        color = if (state.balance >= 0) colors.primaryText else colors.error
                    )
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("Income", style = MaterialTheme.typography.labelSmall, color = colors.secondaryText)
                            Text(Formatters.formatCurrency(state.totalIncome, state.currencyCode), style = MaterialTheme.typography.titleMedium, color = colors.success)
                        }
                        Column {
                            Text("Expenses", style = MaterialTheme.typography.labelSmall, color = colors.secondaryText)
                            Text(Formatters.formatCurrency(state.totalExpense, state.currencyCode), style = MaterialTheme.typography.titleMedium, color = colors.error)
                        }
                    }
                }
            }

            item {
                PresentSectionHeader(
                    title = "Savings Goals",
                    actionLabel = "New Goal",
                    onActionClick = { showAddGoal = true }
                )
            }

            if (state.savingsGoals.isEmpty()) {
                item {
                    PresentSecondaryButton(
                        text = "Create Savings Goal",
                        icon = Icons.Rounded.Savings,
                        onClick = { showAddGoal = true },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                items(state.savingsGoals, key = { "goal_${it.id}" }) { goal ->
                    val progress = (goal.currentAmount / goal.targetAmount.coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f)
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(goal.name, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(
                                    "${Formatters.formatCurrency(goal.currentAmount, state.currencyCode)} / ${Formatters.formatCurrency(goal.targetAmount, state.currencyCode)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                            TextButton(onClick = { viewModel.contributeToGoal(goal, 25.0) }) {
                                Text("+25")
                            }
                        }
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        PresentProgressBar(progress = progress)
                    }
                }
            }

            item { PresentSectionHeader(title = "Recent Transactions") }
            items(state.expenses, key = { "exp_${it.id}" }) { expense ->
                PresentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(expense.title, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                            Text("${expense.category} • ${DateTimeUtils.formatFullDate(expense.timestamp)}", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val prefix = if (expense.type == "INCOME") "+" else "-"
                            Text(
                                "$prefix${Formatters.formatCurrency(expense.amount, state.currencyCode)}",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (expense.type == "INCOME") colors.success else colors.error
                            )
                            IconButton(onClick = { viewModel.deleteExpense(expense) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddExpense) {
        AlertDialog(
            onDismissRequest = { showAddExpense = false },
            title = { Text("Add Transaction") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        FilterChip(selected = type == "EXPENSE", onClick = { type = "EXPENSE" }, label = { Text("Expense") })
                        FilterChip(selected = type == "INCOME", onClick = { type = "INCOME" }, label = { Text("Income") })
                    }
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true)
                    OutlinedTextField(value = amountText, onValueChange = { amountText = it }, label = { Text("Amount") }, singleLine = true)
                    OutlinedTextField(value = category, onValueChange = { category = it }, label = { Text("Category") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = title.isNotBlank() && (amountText.toDoubleOrNull() ?: 0.0) > 0.0,
                    onClick = {
                        viewModel.addExpense(
                            title = title.trim(),
                            amount = amountText.toDoubleOrNull() ?: 0.0,
                            type = type,
                            category = category.ifBlank { "General" }
                        )
                        title = ""
                        amountText = ""
                        showAddExpense = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddExpense = false }) { Text("Cancel") } }
        )
    }

    if (showAddGoal) {
        AlertDialog(
            onDismissRequest = { showAddGoal = false },
            title = { Text("New Savings Goal") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(value = goalName, onValueChange = { goalName = it }, label = { Text("Goal name") }, singleLine = true)
                    OutlinedTextField(value = goalTarget, onValueChange = { goalTarget = it }, label = { Text("Target amount") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = goalName.isNotBlank() && (goalTarget.toDoubleOrNull() ?: 0.0) > 0.0,
                    onClick = {
                        viewModel.addSavingsGoal(goalName.trim(), goalTarget.toDoubleOrNull() ?: 100.0)
                        goalName = ""
                        goalTarget = ""
                        showAddGoal = false
                    }
                ) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showAddGoal = false }) { Text("Cancel") } }
        )
    }
}
