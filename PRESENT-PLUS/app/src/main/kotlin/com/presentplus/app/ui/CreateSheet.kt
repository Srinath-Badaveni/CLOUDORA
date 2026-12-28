package com.presentplus.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.Note
import com.presentplus.app.domain.model.PlannerEvent
import com.presentplus.app.domain.model.Reminder
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.FinanceRepository
import com.presentplus.app.domain.repository.KnowledgeRepository
import com.presentplus.app.domain.repository.PlannerRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CreateViewModel @Inject constructor(
    private val plannerRepository: PlannerRepository,
    private val knowledgeRepository: KnowledgeRepository,
    private val financeRepository: FinanceRepository
) : ViewModel() {

    fun createItem(type: String, title: String, secondary: String, amount: String) {
        viewModelScope.launch {
            when (type) {
                "TASK" -> plannerRepository.saveTask(Task(title = title, notes = secondary))
                "NOTE" -> knowledgeRepository.saveNote(Note(title = title, content = secondary, noteType = "NOTE"))
                "JOURNAL" -> knowledgeRepository.saveNote(Note(title = title, content = secondary, noteType = "JOURNAL"))
                "CHECKLIST" -> knowledgeRepository.saveNote(Note(title = title, content = secondary, noteType = "CHECKLIST"))
                "REMINDER" -> plannerRepository.saveReminder(
                    Reminder(
                        title = title,
                        description = secondary,
                        triggerAt = System.currentTimeMillis() + 30 * 60_000L
                    )
                )
                "EXPENSE" -> financeRepository.saveExpense(
                    Expense(
                        title = title,
                        amount = amount.toDoubleOrNull() ?: 0.0,
                        category = secondary.ifBlank { "General" }
                    )
                )
                "HABIT" -> plannerRepository.saveHabit(Habit(title = title, description = secondary))
                "EVENT" -> {
                    val now = System.currentTimeMillis()
                    plannerRepository.saveEvent(
                        PlannerEvent(title = title, location = secondary, startAt = now + 3600_000L, endAt = now + 7200_000L)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CreateBottomSheet(
    initialType: String = "TASK",
    onDismiss: () -> Unit,
    viewModel: CreateViewModel = hiltViewModel()
) {
    val colors = PresentTheme.colors
    var selectedType by remember(initialType) { mutableStateOf(initialType) }
    var title by remember { mutableStateOf("") }
    var secondary by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }

    val types = listOf(
        "TASK" to "Task",
        "NOTE" to "Note",
        "REMINDER" to "Reminder",
        "EXPENSE" to "Expense",
        "HABIT" to "Habit",
        "EVENT" to "Event",
        "JOURNAL" to "Journal",
        "CHECKLIST" to "Checklist"
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PresentSpacing.xl, vertical = PresentSpacing.md),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)
        ) {
            Text(
                text = "Quick Create",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(PresentSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(PresentSpacing.xs)
            ) {
                types.forEach { (key, label) ->
                    FilterChip(
                        selected = selectedType == key,
                        onClick = { selectedType = key },
                        label = { Text(label) }
                    )
                }
            }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("Title") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            if (selectedType == "EXPENSE") {
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it },
                    label = { Text("Amount") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
            OutlinedTextField(
                value = secondary,
                onValueChange = { secondary = it },
                label = {
                    Text(
                        when (selectedType) {
                            "EXPENSE" -> "Category (e.g. Food)"
                            "EVENT" -> "Location (optional)"
                            "REMINDER" -> "Details (schedules +30m)"
                            else -> "Notes / Content"
                        }
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                minLines = if (selectedType in listOf("NOTE", "JOURNAL", "CHECKLIST")) 3 else 1
            )
            Spacer(modifier = Modifier.height(PresentSpacing.xs))
            PresentPrimaryButton(
                text = "Save ${types.first { it.first == selectedType }.second}",
                enabled = title.isNotBlank() && (selectedType != "EXPENSE" || (amount.toDoubleOrNull() ?: 0.0) > 0.0),
                onClick = {
                    viewModel.createItem(selectedType, title.trim(), secondary.trim(), amount.trim())
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(PresentSpacing.xl))
        }
    }
}
