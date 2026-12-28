package com.presentplus.app.feature.automation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.AutomationRule
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AutomationViewModel @Inject constructor(
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val rules: StateFlow<List<AutomationRule>> = lifeRepository.observeAutomationRules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addRule(name: String, triggerType: String, actionType: String) {
        viewModelScope.launch {
            lifeRepository.saveAutomationRule(
                AutomationRule(
                    name = name,
                    triggerType = triggerType,
                    triggerValue = "Default",
                    actionType = actionType,
                    actionValue = "Enabled"
                )
            )
        }
    }

    fun toggleRule(rule: AutomationRule) {
        viewModelScope.launch { lifeRepository.toggleAutomationRule(rule) }
    }

    fun deleteRule(rule: AutomationRule) {
        viewModelScope.launch { lifeRepository.deleteAutomationRule(rule) }
    }
}

@Composable
fun AutomationScreen(
    onNavigateBack: () -> Unit,
    viewModel: AutomationViewModel = hiltViewModel()
) {
    val rules by viewModel.rules.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showAdd by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var triggerType by remember { mutableStateOf("MORNING_ROUTINE") }
    var actionType by remember { mutableStateOf("ENABLE_FOCUS") }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Smart Routines", onNavigateBack = onNavigateBack) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAdd = true },
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Add routine")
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
            if (rules.isEmpty()) {
                item {
                    PresentEmptyState(
                        icon = Icons.Rounded.AutoAwesome,
                        title = "Event-Driven Routines",
                        description = "Create battery-friendly offline trigger-action routines without polling.",
                        actionLabel = "Create Routine",
                        onAction = { showAdd = true }
                    )
                }
            } else {
                items(rules, key = { it.id }) { rule ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rule.name, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(
                                    "${rule.triggerType.replace("_", " ")} → ${rule.actionType.replace("_", " ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(checked = rule.isEnabled, onCheckedChange = { viewModel.toggleRule(rule) })
                                IconButton(onClick = { viewModel.deleteRule(rule) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("New Smart Routine") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Routine name") }, singleLine = true)
                    Text("Trigger", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf("MORNING_ROUTINE", "FOCUS_START").forEach { t ->
                            FilterChip(selected = triggerType == t, onClick = { triggerType = t }, label = { Text(t.substringBefore("_")) })
                        }
                    }
                    Text("Action", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf("ENABLE_FOCUS", "REMIND").forEach { a ->
                            FilterChip(selected = actionType == a, onClick = { actionType = a }, label = { Text(a.replace("_", " ")) })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        viewModel.addRule(name.trim(), triggerType, actionType)
                        name = ""
                        showAdd = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("Cancel") } }
        )
    }
}
