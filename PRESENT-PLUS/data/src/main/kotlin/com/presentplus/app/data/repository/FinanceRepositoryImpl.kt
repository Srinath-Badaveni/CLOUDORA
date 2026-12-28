package com.presentplus.app.data.repository

import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.database.dao.KnowledgeFinanceDao
import com.presentplus.app.core.database.entity.BudgetEntity
import com.presentplus.app.core.database.entity.ExpenseEntity
import com.presentplus.app.core.database.entity.SavingsGoalEntity
import com.presentplus.app.domain.model.Budget
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.SavingsGoal
import com.presentplus.app.domain.repository.FinanceRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FinanceRepositoryImpl @Inject constructor(
    private val dao: KnowledgeFinanceDao
) : FinanceRepository {

    override fun observeExpenses(): Flow<List<Expense>> =
        dao.observeExpenses().map { list ->
            list.map {
                Expense(
                    id = it.id,
                    title = it.title,
                    amount = it.amount,
                    type = it.type,
                    category = it.category,
                    paymentMethod = it.paymentMethod,
                    notes = it.notes,
                    timestamp = it.timestamp
                )
            }
        }

    override suspend fun saveExpense(expense: Expense): Long =
        dao.insertExpense(
            ExpenseEntity(
                id = expense.id,
                title = expense.title,
                amount = expense.amount,
                type = expense.type,
                category = expense.category,
                paymentMethod = expense.paymentMethod,
                notes = expense.notes,
                timestamp = expense.timestamp
            )
        )

    override suspend fun deleteExpense(expense: Expense) {
        dao.deleteExpense(
            ExpenseEntity(
                id = expense.id,
                title = expense.title,
                amount = expense.amount,
                type = expense.type,
                category = expense.category,
                paymentMethod = expense.paymentMethod,
                notes = expense.notes,
                timestamp = expense.timestamp
            )
        )
    }

    override fun observeBudgets(monthKey: String): Flow<List<Budget>> =
        dao.observeBudgetsForMonth(monthKey).map { list ->
            list.map {
                Budget(
                    id = it.id,
                    category = it.category,
                    limitAmount = it.limitAmount,
                    monthKey = it.monthKey
                )
            }
        }

    override suspend fun saveBudget(budget: Budget) {
        dao.upsertBudget(
            BudgetEntity(
                id = budget.id,
                category = budget.category,
                limitAmount = budget.limitAmount,
                monthKey = budget.monthKey
            )
        )
    }

    override suspend fun deleteBudget(budget: Budget) {
        dao.deleteBudget(
            BudgetEntity(
                id = budget.id,
                category = budget.category,
                limitAmount = budget.limitAmount,
                monthKey = budget.monthKey
            )
        )
    }

    override fun observeSavingsGoals(): Flow<List<SavingsGoal>> =
        dao.observeSavingsGoals().map { list ->
            list.map {
                SavingsGoal(
                    id = it.id,
                    name = it.name,
                    targetAmount = it.targetAmount,
                    currentAmount = it.currentAmount,
                    targetDateIso = it.targetDateIso
                )
            }
        }

    override suspend fun saveSavingsGoal(goal: SavingsGoal) {
        dao.upsertSavingsGoal(
            SavingsGoalEntity(
                id = goal.id,
                name = goal.name,
                targetAmount = goal.targetAmount,
                currentAmount = goal.currentAmount,
                targetDateIso = goal.targetDateIso
            )
        )
    }

    override suspend fun deleteSavingsGoal(goal: SavingsGoal) {
        dao.deleteSavingsGoal(
            SavingsGoalEntity(
                id = goal.id,
                name = goal.name,
                targetAmount = goal.targetAmount,
                currentAmount = goal.currentAmount,
                targetDateIso = goal.targetDateIso
            )
        )
    }

    override suspend fun exportExpensesCsv(): String {
        val expenses = dao.observeExpenses().first()
        val sb = StringBuilder()
        sb.appendLine("ID,Date,Title,Type,Category,Amount,PaymentMethod,Notes")
        expenses.forEach { e ->
            val dateStr = DateTimeUtils.formatFullDate(e.timestamp)
            val safeTitle = "\"${e.title.replace("\"", "\"\"")}\""
            val safeNotes = "\"${e.notes.replace("\"", "\"\"")}\""
            sb.appendLine("${e.id},$dateStr,$safeTitle,${e.type},${e.category},${e.amount},${e.paymentMethod},$safeNotes")
        }
        return sb.toString()
    }
}
