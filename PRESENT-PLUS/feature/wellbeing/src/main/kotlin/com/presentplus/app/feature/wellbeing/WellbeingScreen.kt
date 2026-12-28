package com.presentplus.app.feature.wellbeing

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.AppLimit
import com.presentplus.app.domain.model.AppUsageRecord
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class WellbeingUiState(
    val hasPermission: Boolean = false,
    val totalScreenTimeMs: Long = 0L,
    val usageList: List<AppUsageRecord> = emptyList(),
    val appLimits: List<AppLimit> = emptyList()
)

@HiltViewModel
class WellbeingViewModel @Inject constructor(
    private val repository: WellbeingRepository
) : ViewModel() {

    private val permissionFlow = MutableStateFlow(repository.hasUsageStatsPermission())

    val uiState: StateFlow<WellbeingUiState> = combine(
        permissionFlow,
        repository.observeTotalScreenTimeToday(),
        repository.observeUsageToday(),
        repository.observeAppLimits()
    ) { hasPerm, totalMs, usage, limits ->
        WellbeingUiState(
            hasPermission = hasPerm,
            totalScreenTimeMs = totalMs,
            usageList = usage,
            appLimits = limits
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WellbeingUiState())

    init {
        refreshUsage()
    }

    fun refreshUsage() {
        viewModelScope.launch {
            val granted = repository.hasUsageStatsPermission()
            permissionFlow.value = granted
            if (granted) {
                repository.syncTodayUsageFromSystem()
            }
        }
    }

    fun setAppLimit(packageName: String, appName: String, minutes: Int) {
        viewModelScope.launch {
            repository.saveAppLimit(
                AppLimit(
                    packageName = packageName,
                    appName = appName,
                    dailyLimitMinutes = minutes.coerceIn(5, 720)
                )
            )
        }
    }

    fun deleteLimit(limit: AppLimit) {
        viewModelScope.launch { repository.deleteAppLimit(limit) }
    }
}

@Composable
fun WellbeingScreen(
    onNavigateBack: () -> Unit,
    viewModel: WellbeingViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    val context = LocalContext.current
    var limitTarget by remember { mutableStateOf<AppUsageRecord?>(null) }
    var limitMinutesInput by remember { mutableStateOf("45") }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            PresentTopBar(
                title = "Digital Wellbeing",
                onNavigateBack = onNavigateBack,
                actions = {
                    IconButton(onClick = { viewModel.refreshUsage() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh usage", tint = colors.primaryText)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            if (!state.hasPermission) {
                item {
                    PresentEmptyState(
                        icon = Icons.Rounded.PhoneAndroid,
                        title = "Usage Access Needed",
                        description = "Grant Usage Access so PRESENT+ can display your real on-device screen time and enforce app limits offline.",
                        actionLabel = "Open Usage Settings",
                        onAction = {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    )
                }
            } else {
                item {
                    PresentCard {
                        Text("Total Screen Time Today", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = Formatters.formatDurationMillis(state.totalScreenTimeMs),
                            style = MaterialTheme.typography.displaySmall,
                            color = colors.primaryText
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "${state.usageList.size} active apps tracked today",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryText
                        )
                    }
                }
            }

            if (state.appLimits.isNotEmpty()) {
                item { PresentSectionHeader(title = "Active App Limits") }
                items(state.appLimits, key = { "limit_${it.id}" }) { limit ->
                    val usedMs = state.usageList.firstOrNull { it.packageName == limit.packageName }?.foregroundTimeMs ?: 0L
                    val usedMin = (usedMs / 60000L).toInt()
                    val progress = (usedMin.toFloat() / limit.dailyLimitMinutes.coerceAtLeast(1)).coerceIn(0f, 1f)
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(limit.appName, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(
                                    "$usedMin / ${limit.dailyLimitMinutes} min",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (usedMin >= limit.dailyLimitMinutes) colors.error else colors.secondaryText
                                )
                            }
                            IconButton(onClick = { viewModel.deleteLimit(limit) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete limit", tint = colors.secondaryText)
                            }
                        }
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        PresentProgressBar(
                            progress = progress,
                            color = if (progress >= 1f) colors.error else colors.primary
                        )
                    }
                }
            }

            if (state.usageList.isNotEmpty()) {
                item { PresentSectionHeader(title = "Today's App Usage") }
                items(state.usageList, key = { it.packageName }) { app ->
                    PresentCard(onClick = {
                        limitTarget = app
                        limitMinutesInput = "45"
                    }) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.appName, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PresentStatusBadge(
                                    text = Formatters.formatDurationMillis(app.foregroundTimeMs),
                                    color = colors.secondary
                                )
                                IconButton(onClick = { limitTarget = app }) {
                                    Icon(Icons.Rounded.Timer, contentDescription = "Set limit", tint = colors.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    limitTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { limitTarget = null },
            title = { Text("Set Daily Limit for ${target.appName}") },
            text = {
                OutlinedTextField(
                    value = limitMinutesInput,
                    onValueChange = { limitMinutesInput = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Daily limit (minutes)") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val mins = limitMinutesInput.toIntOrNull() ?: 45
                    viewModel.setAppLimit(target.packageName, target.appName, mins)
                    limitTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { limitTarget = null }) { Text("Cancel") }
            }
        )
    }
}
