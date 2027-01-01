package com.cloudora.client.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudora.client.CloudApiClient
import com.cloudora.client.DeviceDto
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraAccentIconBadge
import com.cloudora.client.ui.components.CloudoraAnimatedProgressBar
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraCardEmphasis
import com.cloudora.client.ui.components.CloudoraChip
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LibraryRoute {
    Hub,
    PersonalAgent,
    Intelligence,
    IntelligenceSettings,
    Files,
    Backup,
    CloudServices,
    Progress,
    Diagnostics,
    Drop,
    TimeCapsule,
    Overview,
    Profile,
    Highlights,
}

private data class LibraryDest(
    val route: LibraryRoute,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
)

private data class LibraryGroup(
    val title: String,
    val destinations: List<LibraryDest>,
)

@Composable
fun LibraryHubScreen(
    serverUrl: String,
    cookie: String,
    devices: List<DeviceDto>,
    backupEnabled: Boolean,
    backupSummary: String,
    uploadStatus: String?,
    onNavigate: (LibraryRoute) -> Unit,
    onUploadClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val onlineCount = devices.count { it.status == "online" }
    var cloudSnap by remember { mutableStateOf<CloudApiClient.CloudServicesSnapshot?>(null) }
    var activeSubTab by remember { mutableStateOf("all") }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank() && serverUrl.startsWith("http")) {
            withContext(Dispatchers.IO) {
                CloudApiClient.fetchCloudServicesState(serverUrl, cookie)
            }.onSuccess { cloudSnap = it }
        }
    }

    val subTabs = remember {
        listOf(
            "all" to "All",
            "files" to "Files & Storage",
            "backup" to "Backup & LAN",
            "intelligence" to "Intelligence",
            "account" to "Account & Security",
        )
    }

    val allGroups = remember(backupEnabled, backupSummary, uploadStatus) {
        listOf(
            "files" to LibraryGroup(
                "Files & Storage",
                listOf(
                    LibraryDest(LibraryRoute.Files, "My Files & Folders", "Browse device folders", Icons.Rounded.FolderOpen),
                    LibraryDest(LibraryRoute.Overview, "Storage Overview", "Device volumes and activity", Icons.Rounded.Dashboard),
                    LibraryDest(LibraryRoute.CloudServices, "Cloud Services", "Providers and capacity", Icons.Rounded.Cloud),
                ),
            ),
            "backup" to LibraryGroup(
                "Backup, Transfers & LAN",
                listOf(
                    LibraryDest(LibraryRoute.Backup, "Auto Backup & Sync", if (backupEnabled) backupSummary else "Paused", Icons.Rounded.CloudUpload),
                    LibraryDest(LibraryRoute.Progress, "Upload Progress", uploadStatus ?: "Active and recent uploads", Icons.Rounded.Sync),
                    LibraryDest(LibraryRoute.Diagnostics, "LAN & Speed Diagnostics", "Live Wi-Fi speed, NSD peers & errors", Icons.Rounded.Speed),
                    LibraryDest(LibraryRoute.Drop, "Cloudora Drop", "Encrypted Google Drive photo & video sharing", Icons.Rounded.Send),
                ),
            ),
            "intelligence" to LibraryGroup(
                "Personal Intelligence",
                listOf(
                    LibraryDest(LibraryRoute.PersonalAgent, "Personal Agent", "Ask anything, voice assistant & automations", Icons.Rounded.AutoAwesome),
                    LibraryDest(LibraryRoute.Intelligence, "Personal Intelligence", "Briefings and activity", Icons.Rounded.Insights),
                    LibraryDest(LibraryRoute.TimeCapsule, "Time Capsule", "Automatic memory preservation & future unlocks", Icons.Rounded.HourglassBottom),
                    LibraryDest(LibraryRoute.Highlights, "Yearly Highlights", "Your annual photo and video recap", Icons.Rounded.AutoAwesome),
                    LibraryDest(LibraryRoute.IntelligenceSettings, "Intelligence & Privacy", "Briefing and privacy controls", Icons.Rounded.Tune),
                ),
            ),
            "account" to LibraryGroup(
                "Account & Security",
                listOf(
                    LibraryDest(LibraryRoute.Profile, "Account, Theme & Updates", "Server, security and app settings", Icons.Rounded.Settings),
                ),
            ),
        )
    }

    val groups = remember(activeSubTab, allGroups) {
        if (activeSubTab == "all") allGroups.map { it.second }
        else allGroups.filter { it.first == activeSubTab }.map { it.second }
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.sm, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = CloudoraSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Library",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.text,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = if (onlineCount > 0) "$onlineCount online" else "Cloud offline-ready",
                        tone = if (onlineCount > 0) StatusTone.Ok else StatusTone.Muted,
                        showDot = onlineCount > 0,
                    )
                    CloudoraButton(
                        text = "Upload",
                        leadingIcon = Icons.Rounded.Upload,
                        role = com.cloudora.client.ui.theme.CloudoraSemanticRole.BACKUP,
                        onClick = onUploadClick,
                        height = 38.dp,
                    )
                }
            }
        }

        item {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                items(subTabs, key = { it.first }) { (key, label) ->
                    CloudoraChip(
                        label = label,
                        selected = activeSubTab == key,
                        onClick = { activeSubTab = key },
                    )
                }
            }
        }

        cloudSnap?.let { snap ->
            item {
                val activeProviders = snap.providers.count { it.enabled && it.configured }
                val totalProviders = snap.providers.size.coerceAtLeast(1)
                CloudoraCard(
                    role = com.cloudora.client.ui.theme.CloudoraSemanticRole.STORAGE,
                    emphasis = CloudoraCardEmphasis.HERO,
                    contentPadding = PaddingValues(CloudoraSpacing.md),
                ) {
                    Text("Storage & Backup Status", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                    val failedJobs = snap.jobs.count { it.status.contains("FAILED", ignoreCase = true) }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${snap.totalIndexedFiles} files · $activeProviders active cloud(s) · ${snap.jobs.size} queued · $failedJobs failed",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failedJobs > 0) palette.danger else palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    CloudoraAnimatedProgressBar(
                        progress = (activeProviders.toFloat() / totalProviders.toFloat()).coerceIn(0.15f, 1f),
                        role = if (failedJobs > 0) com.cloudora.client.ui.theme.CloudoraSemanticRole.WARNING else com.cloudora.client.ui.theme.CloudoraSemanticRole.BACKUP,
                        height = 6.dp,
                    )
                }
            }
        }

        items(groups, key = { it.title }) { group ->
            val groupRole = when {
                group.title.contains("Files", ignoreCase = true) -> com.cloudora.client.ui.theme.CloudoraSemanticRole.STORAGE
                group.title.contains("Backup", ignoreCase = true) -> com.cloudora.client.ui.theme.CloudoraSemanticRole.BACKUP
                group.title.contains("Intelligence", ignoreCase = true) -> com.cloudora.client.ui.theme.CloudoraSemanticRole.AI
                else -> com.cloudora.client.ui.theme.CloudoraSemanticRole.NEUTRAL
            }
            CloudoraCard(
                role = groupRole,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
            ) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.text,
                    modifier = Modifier.padding(bottom = CloudoraSpacing.xs),
                )
                group.destinations.forEach { dest ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onNavigate(dest.route) }
                            .padding(vertical = CloudoraSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                    ) {
                        CloudoraAccentIconBadge(
                            icon = dest.icon,
                            role = groupRole,
                            size = 34.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = dest.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = dest.subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = palette.muted)
                    }
                }
            }
        }
    }
}

@Composable
fun LibrarySubPageHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CloudoraSpacing.xs, vertical = CloudoraSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to Library", tint = palette.text)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun GalleryPlaceholderSection(
    icon: ImageVector,
    title: String,
    description: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(CloudoraSpacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        EmptyState(
            icon = icon,
            title = title,
            description = description,
            action = {
                CloudoraButton(
                    text = actionLabel,
                    variant = ButtonVariant.Secondary,
                    onClick = onAction,
                )
            },
        )
    }
}
