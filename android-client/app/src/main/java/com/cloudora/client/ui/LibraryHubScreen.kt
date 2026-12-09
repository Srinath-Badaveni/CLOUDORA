package com.cloudora.client.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LibraryRoute {
    Hub,
    Intelligence,
    IntelligenceSettings,
    Files,
    Backup,
    CloudServices,
    Progress,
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

private fun fmtCompactMb(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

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

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank() && serverUrl.startsWith("http")) {
            withContext(Dispatchers.IO) {
                CloudApiClient.fetchCloudServicesState(serverUrl, cookie)
            }.onSuccess { cloudSnap = it }
        }
    }

    val itemsList = listOf(
        LibraryDest(LibraryRoute.Intelligence, "Personal Intelligence", "Daily briefing, Storage Guardian, detected trips & activity", Icons.Rounded.Insights),
        LibraryDest(LibraryRoute.Files, "My Files & Folders", "Browse Internal & SD trees, create folders", Icons.Rounded.FolderOpen),
        LibraryDest(LibraryRoute.CloudServices, "Cloud Services & Capacity", "Google Drive, Tigris, DBByte, Filebase LRU, B2", Icons.Rounded.Cloud),
        LibraryDest(LibraryRoute.Backup, "Auto Backup & Sync", if (backupEnabled) backupSummary else "Paused", Icons.Rounded.CloudUpload),
        LibraryDest(LibraryRoute.Highlights, "Yearly Highlights", "Annual recap across photos and videos", Icons.Rounded.AutoAwesome),
        LibraryDest(LibraryRoute.Progress, "Upload Progress", uploadStatus ?: "View active & recent uploads", Icons.Rounded.Sync),
        LibraryDest(LibraryRoute.Overview, "Storage Overview", "Agent volume status and recent activity", Icons.Rounded.Dashboard),
        LibraryDest(LibraryRoute.Profile, "Account, Theme & Updates", "Server URL, E2EE status, APK updates, sign out", Icons.Rounded.Settings),
        LibraryDest(LibraryRoute.IntelligenceSettings, "Intelligence & Privacy", "Briefing time, location opt-in, learned preferences & wipe", Icons.Rounded.Tune),
    )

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
                        onClick = onUploadClick,
                        height = 38.dp,
                    )
                }
            }
        }

        cloudSnap?.let { snap ->
            item {
                CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Storage & Backup Status", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                        Text("${snap.totalIndexedFiles} indexed · Primary: ${snap.primaryProvider}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Google Drive: ${snap.gdrive.activeAccountCount}/${snap.gdrive.accountCount} active · Free ${fmtCompactMb(snap.gdrive.totalFreeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.text,
                    )
                    snap.providers.forEach { p ->
                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${p.label} (${p.mode})", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                            Text(
                                "${fmtCompactMb(p.activeBytes)} / ${fmtCompactMb(p.budgetBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (p.enabled && p.configured) palette.text else palette.muted,
                            )
                        }
                    }
                    val failedJobs = snap.jobs.count { it.status.contains("FAILED", ignoreCase = true) }
                    if (snap.jobs.isNotEmpty() || failedJobs > 0) {
                        Spacer(Modifier.height(6.dp))
                        Text("Queue: ${snap.jobs.size} job(s) · Failed: $failedJobs", style = MaterialTheme.typography.labelSmall, color = if (failedJobs > 0) palette.danger else palette.muted)
                    }
                }
            }
        }

        items(itemsList, key = { it.route.name }) { dest ->
            CloudoraCard(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(CloudoraSpacing.md),
                onClick = { onNavigate(dest.route) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = palette.accentSoft,
                        modifier = Modifier.size(42.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(dest.icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(21.dp))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = dest.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = dest.subtitle,
                            style = MaterialTheme.typography.bodySmall,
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
