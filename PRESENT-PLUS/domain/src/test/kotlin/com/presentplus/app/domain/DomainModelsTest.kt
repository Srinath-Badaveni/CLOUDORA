package com.presentplus.app.domain

import com.presentplus.app.domain.model.Budget
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.Task
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun expenseAndBudgetCalculations_areAccurate() {
        val entries = listOf(
            Expense(title = "Salary", amount = 3000.0, type = "INCOME", category = "Work"),
            Expense(title = "Groceries", amount = 120.5, type = "EXPENSE", category = "Food"),
            Expense(title = "Coffee", amount = 4.5, type = "EXPENSE", category = "Food")
        )
        val totalIncome = entries.filter { it.type == "INCOME" }.sumOf { it.amount }
        val totalExpense = entries.filter { it.type == "EXPENSE" }.sumOf { it.amount }
        val netBalance = totalIncome - totalExpense
        val foodBudget = Budget(category = "Food", limitAmount = 200.0, monthKey = "2026-12")

        assertEquals(3000.0, totalIncome, 0.001)
        assertEquals(125.0, totalExpense, 0.001)
        assertEquals(2875.0, netBalance, 0.001)
        assertTrue(totalExpense < foodBudget.limitAmount)
    }

    @Test
    fun taskSerialization_roundTripsCleanly() {
        val task = Task(id = 42L, title = "Verify offline backup", priority = 2, isCompleted = true)
        val encoded = json.encodeToString(task)
        val decoded = json.decodeFromString<Task>(encoded)
        assertEquals(task, decoded)
    }
}
