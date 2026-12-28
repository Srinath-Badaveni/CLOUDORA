package com.presentplus.app.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.LocalDrink
import androidx.compose.material.icons.rounded.NoteAdd
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wallet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateToRoute: (String) -> Unit,
    onOpenQuickCreate: (String) -> Unit,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showCustomizeSheet by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
        contentPadding = PaddingValues(PresentSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = state.dateLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.secondaryText
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${state.greeting}, ${state.preferences.displayName}",
                        style = MaterialTheme.typography.headlineMedium,
                        color = colors.primaryText
                    )
                }
                IconButton(onClick = { showCustomizeSheet = true }) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Customize dashboard",
                        tint = colors.secondaryText
                    )
                }
            }
        }

        // Daily Progress Card
        item {
            PresentCard(onClick = { onNavigateToRoute("planner") }) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Daily Progress",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.primaryText
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${state.completedTasks}/${state.totalTasks} tasks • ${state.habits.count { it.completedToday }}/${state.habits.size} habits • ${state.waterMl} ml water",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryText
                        )
                    }
                    PresentStatusBadge(
                        text = "${(state.dailyProgress * 100).toInt()}%",
                        color = colors.success
                    )
                }
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                PresentProgressBar(progress = state.dailyProgress)
            }
        }

        // Quick Actions
        if (state.preferences.showQuickActionsCard) {
            item {
                PresentSectionHeader(title = "Quick Actions")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    item {
                        QuickActionPill(
                            icon = Icons.Rounded.CenterFocusStrong,
                            label = "Focus",
                            onClick = { onNavigateToRoute("focus") }
                        )
                    }
                    item {
                        QuickActionPill(
                            icon = Icons.Rounded.LocalDrink,
                            label = "+250ml Water",
                            onClick = { viewModel.quickLogWater(250) }
                        )
                    }
                    item {
                        QuickActionPill(
                            icon = Icons.Rounded.NoteAdd,
                            label = "New Note",
                            onClick = { onOpenQuickCreate("NOTE") }
                        )
                    }
                    item {
                        QuickActionPill(
                            icon = Icons.Rounded.Wallet,
                            label = "Log Expense",
                            onClick = { onOpenQuickCreate("EXPENSE") }
                        )
                    }
                }
            }
        }

        // Screen-time & Focus row
        if (state.preferences.showScreenTimeCard || state.preferences.showFocusCard) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PresentSpacing.md)
                ) {
                    if (state.preferences.showScreenTimeCard) {
                        PresentCard(
                            modifier = Modifier.weight(1f),
                            onClick = { onNavigateToRoute("wellbeing") }
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.PhoneAndroid,
                                    contentDescription = null,
                                    tint = colors.secondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Screen Time",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.secondaryText
                                )
                            }
                            Spacer(modifier = Modifier.height(PresentSpacing.sm))
                            Text(
                                text = if (state.hasUsagePermission) {
                                    Formatters.formatDurationMillis(state.totalScreenTimeMs)
                                } else {
                                    "Grant Access"
                                },
                                style = MaterialTheme.typography.titleLarge,
                                color = colors.primaryText
                            )
                            Text(
                                text = if (state.hasUsagePermission) "Today's total" else "Tap to enable",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryText
                            )
                        }
                    }

                    if (state.preferences.showFocusCard) {
                        val isFocusing = state.preferences.activeFocusEndMillis > System.currentTimeMillis()
                        PresentCard(
                            modifier = Modifier.weight(1f),
                            onClick = { onNavigateToRoute("focus") }
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.CenterFocusStrong,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Focus Mode",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.secondaryText
                                )
                            }
                            Spacer(modifier = Modifier.height(PresentSpacing.sm))
                            Text(
                                text = if (isFocusing) "Active" else "Ready",
                                style = MaterialTheme.typography.titleLarge,
                                color = if (isFocusing) colors.primary else colors.primaryText
                            )
                            Text(
                                text = if (isFocusing) state.preferences.activeFocusLabel else "Tap to start",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Upcoming Reminders
        if (state.preferences.showRemindersCard) {
            item {
                PresentSectionHeader(
                    title = "Upcoming Reminders",
                    actionLabel = "View all",
                    onActionClick = { onNavigateToRoute("reminders") }
                )
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                if (state.upcomingReminders.isEmpty()) {
                    PresentCard(onClick = { onOpenQuickCreate("REMINDER") }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Alarm,
                                contentDescription = null,
                                tint = colors.accent
                            )
                            Spacer(modifier = Modifier.width(PresentSpacing.md))
                            Column {
                                Text(
                                    text = "No upcoming reminders",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.primaryText
                                )
                                Text(
                                    text = "Tap to schedule a reminder",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                        }
                    }
                } else {
                    PresentCard {
                        Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                            state.upcomingReminders.forEach { reminder ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = reminder.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.primaryText,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = DateTimeUtils.formatDateTime(reminder.triggerAt),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.secondaryText
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Recent Tasks & Habits
        if (state.preferences.showRecentActivityCard) {
            item {
                PresentSectionHeader(
                    title = "Today's Tasks",
                    actionLabel = "Planner",
                    onActionClick = { onNavigateToRoute("planner") }
                )
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                if (state.recentTasks.isEmpty()) {
                    PresentCard(onClick = { onOpenQuickCreate("TASK") }) {
                        Text(
                            text = "All clear! Tap to add a task for today.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.secondaryText
                        )
                    }
                } else {
                    PresentCard {
                        Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                            state.recentTasks.forEach { task ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { viewModel.toggleTask(task) }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (task.isCompleted) {
                                            Icons.Rounded.CheckCircle
                                        } else {
                                            Icons.Rounded.RadioButtonUnchecked
                                        },
                                        contentDescription = null,
                                        tint = if (task.isCompleted) colors.success else colors.secondaryText,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(PresentSpacing.sm))
                                    Text(
                                        text = task.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            textDecoration = if (task.isCompleted) TextDecoration.LineThrough else null
                                        ),
                                        color = if (task.isCompleted) colors.secondaryText else colors.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(PresentSpacing.xxl)) }
    }

    if (showCustomizeSheet) {
        ModalBottomSheet(
            onDismissRequest = { showCustomizeSheet = false },
            containerColor = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PresentSpacing.xl, vertical = PresentSpacing.md),
                verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)
            ) {
                Text(
                    text = "Customize Home",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.primaryText
                )
                DashboardToggleRow(
                    label = "Quick Actions",
                    checked = state.preferences.showQuickActionsCard,
                    onCheckedChange = { viewModel.updateCardVisibility(quickActions = it) }
                )
                DashboardToggleRow(
                    label = "Screen Time Overview",
                    checked = state.preferences.showScreenTimeCard,
                    onCheckedChange = { viewModel.updateCardVisibility(screenTime = it) }
                )
                DashboardToggleRow(
                    label = "Focus Status",
                    checked = state.preferences.showFocusCard,
                    onCheckedChange = { viewModel.updateCardVisibility(focus = it) }
                )
                DashboardToggleRow(
                    label = "Upcoming Reminders",
                    checked = state.preferences.showRemindersCard,
                    onCheckedChange = { viewModel.updateCardVisibility(reminders = it) }
                )
                DashboardToggleRow(
                    label = "Today's Tasks",
                    checked = state.preferences.showRecentActivityCard,
                    onCheckedChange = { viewModel.updateCardVisibility(recent = it) }
                )
                Spacer(modifier = Modifier.height(PresentSpacing.xl))
            }
        }
    }
}

@Composable
private fun QuickActionPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    val colors = PresentTheme.colors
    PresentCard(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(colors.primary.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp)
                )
            }
            Spacer(modifier = Modifier.width(PresentSpacing.sm))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = colors.primaryText
            )
        }
    }
}

@Composable
private fun DashboardToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = PresentTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = colors.primaryText)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
