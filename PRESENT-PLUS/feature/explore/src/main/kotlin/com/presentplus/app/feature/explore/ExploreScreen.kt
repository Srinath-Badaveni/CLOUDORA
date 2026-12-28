package com.presentplus.app.feature.explore

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Calculate
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FlightTakeoff
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.TrackChanges
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme

data class ExploreFeatureItem(
    val title: String,
    val subtitle: String,
    val route: String,
    val icon: ImageVector,
    val keywords: String
)

data class ExploreGroup(
    val title: String,
    val items: List<ExploreFeatureItem>
)

@Composable
fun ExploreScreen(
    onNavigateToRoute: (String) -> Unit
) {
    val colors = PresentTheme.colors
    var query by remember { mutableStateOf("") }

    val groups = remember {
        listOf(
            ExploreGroup(
                title = "MY DAY",
                items = listOf(
                    ExploreFeatureItem("Planner & Tasks", "Tasks, schedule & priorities", "planner", Icons.Rounded.CheckCircle, "planner tasks todo schedule events"),
                    ExploreFeatureItem("Habits", "Daily streaks & routines", "habits", Icons.Rounded.TrackChanges, "habits streaks routines"),
                    ExploreFeatureItem("Reminders & Alarms", "Exact offline alerts", "reminders", Icons.Rounded.Alarm, "reminders alarms alerts")
                )
            ),
            ExploreGroup(
                title = "WELLBEING",
                items = listOf(
                    ExploreFeatureItem("Digital Wellbeing", "App usage & daily limits", "wellbeing", Icons.Rounded.PhoneAndroid, "wellbeing screen time usage limits"),
                    ExploreFeatureItem("Focus & Blocker", "Pomodoro timer & app rules", "focus", Icons.Rounded.CenterFocusStrong, "focus pomodoro blocker deep work"),
                    ExploreFeatureItem("Health & Routines", "Water, sleep, steps & exercise", "health", Icons.Rounded.Favorite, "health water sleep exercise mood")
                )
            ),
            ExploreGroup(
                title = "MY MONEY",
                items = listOf(
                    ExploreFeatureItem("Finance & Budgets", "Expenses, income & savings goals", "finance", Icons.Rounded.AccountBalanceWallet, "finance money expenses budgets savings csv")
                )
            ),
            ExploreGroup(
                title = "MY SPACE",
                items = listOf(
                    ExploreFeatureItem("Files & Storage", "Browse storage & cleanup", "files", Icons.Rounded.Folder, "files storage manager"),
                    ExploreFeatureItem("Photo & Video Gallery", "Offline media albums & viewer", "gallery", Icons.Rounded.PhotoLibrary, "gallery photos videos media"),
                    ExploreFeatureItem("Security & Vault", "AES-256 encrypted secrets", "vault", Icons.Rounded.Lock, "vault security privacy pin biometric")
                )
            ),
            ExploreGroup(
                title = "MY KNOWLEDGE",
                items = listOf(
                    ExploreFeatureItem("Notes & Knowledge", "Notes, journal & checklists", "knowledge", Icons.Rounded.MenuBook, "notes journal knowledge markdown"),
                    ExploreFeatureItem("Study & Career", "Flashcards, study & job tracker", "study", Icons.Rounded.School, "study flashcards career applications")
                )
            ),
            ExploreGroup(
                title = "EVERYDAY TOOLS",
                items = listOf(
                    ExploreFeatureItem("Utility Toolbox", "Calculator, unit converter, QR, timer", "utilities", Icons.Rounded.Calculate, "utilities calculator unit converter qr stopwatch"),
                    ExploreFeatureItem("Device Info", "Hardware, battery, RAM & storage", "device", Icons.Rounded.Smartphone, "device info battery ram storage galaxy"),
                    ExploreFeatureItem("Travel Utilities", "Trips, packing lists & currency", "travel", Icons.Rounded.FlightTakeoff, "travel trips packing itinerary"),
                    ExploreFeatureItem("Sharing & Quick Export", "Local file & text sharing", "sharing", Icons.Rounded.Share, "sharing export qr"),
                    ExploreFeatureItem("Smart Automation", "Offline trigger-action rules", "automation", Icons.Rounded.AutoAwesome, "automation routines rules"),
                    ExploreFeatureItem("Achievements", "Personal milestones & badges", "achievements", Icons.Rounded.EmojiEvents, "achievements gamification badges")
                )
            )
        )
    }

    val filteredGroups = remember(query, groups) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) groups
        else groups.mapNotNull { group ->
            val matching = group.items.filter {
                it.title.lowercase().contains(q) ||
                    it.subtitle.lowercase().contains(q) ||
                    it.keywords.lowercase().contains(q)
            }
            if (matching.isEmpty()) null else group.copy(items = matching)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
        contentPadding = PaddingValues(PresentSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
    ) {
        item {
            Text(
                text = "Explore",
                style = MaterialTheme.typography.headlineMedium,
                color = colors.primaryText
            )
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search all 18+ offline modules...") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp)
            )
        }

        filteredGroups.forEach { group ->
            item(key = group.title) {
                PresentSectionHeader(title = group.title)
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    group.items.forEach { item ->
                        PresentCard(onClick = { onNavigateToRoute(item.route) }) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.primary.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = item.icon,
                                        contentDescription = null,
                                        tint = colors.primary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(PresentSpacing.md))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.primaryText
                                    )
                                    Text(
                                        text = item.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.secondaryText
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
}
