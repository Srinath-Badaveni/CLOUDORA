package com.presentplus.app.feature.planner

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDecoration
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.PlannerEvent
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import com.presentplus.app.domain.repository.PlannerRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class PlannerUiState(
    val tasks: List<Task> = emptyList(),
    val events: List<PlannerEvent> = emptyList()
)

@HiltViewModel
class PlannerViewModel @Inject constructor(
    private val plannerRepository: PlannerRepository,
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val uiState: StateFlow<PlannerUiState> = combine(
        plannerRepository.observeTasks(),
        plannerRepository.observeEvents()
    ) { tasks, events ->
        PlannerUiState(tasks = tasks, events = events)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PlannerUiState())

    fun addTask(title: String, notes: String, priority: Int) {
        viewModelScope.launch {
            plannerRepository.saveTask(Task(title = title, notes = notes, priority = priority))
        }
    }

    fun toggleTask(task: Task) {
        viewModelScope.launch {
            plannerRepository.toggleTaskCompleted(task)
            if (!task.isCompleted) {
                lifeRepository.incrementAchievement("FIRST_TASK")
            }
        }
    }

    fun deleteTask(task: Task) {
        viewModelScope.launch { plannerRepository.deleteTask(task) }
    }

    fun addEvent(title: String, location: String) {
        val now = System.currentTimeMillis()
        viewModelScope.launch {
            plannerRepository.saveEvent(
                PlannerEvent(
                    title = title,
                    location = location,
                    startAt = now + 3600_000L,
                    endAt = now + 7200_000L
                )
            )
        }
    }

    fun deleteEvent(event: PlannerEvent) {
        viewModelScope.launch { plannerRepository.deleteEvent(event) }
    }
}

@Composable
fun PlannerScreen(
    onNavigateBack: () -> Unit,
    viewModel: PlannerViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showAddDialog by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var priority by remember { mutableIntStateOf(1) }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Planner & Tasks", onNavigateBack = onNavigateBack) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Add task")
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
            item { PresentSectionHeader(title = "Tasks (${state.tasks.count { !it.isCompleted }} pending)") }

            if (state.tasks.isEmpty()) {
                item {
                    PresentEmptyState(
                        icon = Icons.Rounded.CheckCircle,
                        title = "No tasks yet",
                        description = "Tap + to add your first task for today.",
                        actionLabel = "Add Task",
                        onAction = { showAddDialog = true }
                    )
                }
            } else {
                items(state.tasks, key = { "task_${it.id}" }) { task ->
                    PresentCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.toggleTask(task) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (task.isCompleted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (task.isCompleted) colors.success else colors.secondaryText
                            )
                            Spacer(modifier = Modifier.width(PresentSpacing.md))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = task.title,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        textDecoration = if (task.isCompleted) TextDecoration.LineThrough else null
                                    ),
                                    color = if (task.isCompleted) colors.secondaryText else colors.primaryText
                                )
                                if (task.notes.isNotBlank()) {
                                    Text(task.notes, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                                }
                            }
                            PresentStatusBadge(
                                text = when (task.priority) { 2 -> "High"; 0 -> "Low"; else -> "Med" },
                                color = when (task.priority) { 2 -> colors.error; 0 -> colors.secondaryText; else -> colors.warning }
                            )
                            IconButton(onClick = { viewModel.deleteTask(task) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                            }
                        }
                    }
                }
            }

            if (state.events.isNotEmpty()) {
                item { PresentSectionHeader(title = "Scheduled Events") }
                items(state.events, key = { "event_${it.id}" }) { event ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Event, contentDescription = null, tint = colors.secondary)
                            Spacer(modifier = Modifier.width(PresentSpacing.md))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(event.title, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(
                                    "${DateTimeUtils.formatDateTime(event.startAt)}${if (event.location.isNotBlank()) " • ${event.location}" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                            IconButton(onClick = { viewModel.deleteEvent(event) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("New Task") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Task title") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("Notes (optional)") }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf(0 to "Low", 1 to "Medium", 2 to "High").forEach { (p, label) ->
                            FilterChip(
                                selected = priority == p,
                                onClick = { priority = p },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = title.isNotBlank(),
                    onClick = {
                        viewModel.addTask(title.trim(), notes.trim(), priority)
                        title = ""
                        notes = ""
                        showAddDialog = false
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Cancel") }
            }
        )
    }
}
