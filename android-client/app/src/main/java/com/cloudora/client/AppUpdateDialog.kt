package com.cloudora.client

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraBottomSheet
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraProgressBar
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.TabularStyle
import java.io.File

data class UpdateUiState(
    val isChecking: Boolean = false,
    val availableRelease: ReleaseUpdateInfo? = null,
    val showDialog: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val isVerifying: Boolean = false,
    val verifiedApk: File? = null,
    val needsInstallPermission: Boolean = false,
    val installerLaunched: Boolean = false,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
)

@Composable
fun AppUpdateDialog(
    state: UpdateUiState,
    currentVersionName: String,
    currentVersionCode: Int,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallVerified: () -> Unit,
    onOpenInstallPermission: () -> Unit,
    onDismissLater: () -> Unit,
) {
    val release = state.availableRelease ?: return
    if (!state.showDialog) return

    val palette = CloudoraTheme.palette
    val canDismiss = !release.mandatory && !state.isDownloading && !state.isVerifying
    var notesExpanded by remember { mutableStateOf(false) }

    CloudoraBottomSheet(
        onDismiss = { if (canDismiss) onDismissLater() },
        title = if (release.mandatory) "Mandatory Update Required" else "Update Available",
    ) {
        // Version Transition Banner
        CloudoraCard(elevated = true, contentPadding = PaddingValues(CloudoraSpacing.sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    StatusPill(text = "v$currentVersionName ($currentVersionCode)", tone = StatusTone.Muted)
                    Icon(Icons.Rounded.ArrowForward, contentDescription = "to", tint = palette.accent, modifier = Modifier.size(16.dp))
                    StatusPill(text = "v${release.versionName} (${release.versionCode})", tone = StatusTone.Accent)
                }
                if (release.mandatory) {
                    StatusPill(text = "Required", tone = StatusTone.Warn)
                }
            }
        }

        // Collapsible Release Notes
        Surface(
            onClick = { notesExpanded = !notesExpanded },
            color = palette.surface2,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(CloudoraSpacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Release Notes", style = MaterialTheme.typography.labelLarge, color = palette.text)
                    Icon(
                        if (notesExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (notesExpanded) "Collapse release notes" else "Expand release notes",
                        tint = palette.muted,
                    )
                }
                AnimatedVisibility(visible = notesExpanded) {
                    Box(
                        modifier = Modifier
                            .padding(top = CloudoraSpacing.xs)
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = release.releaseNotes,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            }
        }

        // Progress + SHA-256 verification step
        if (state.isDownloading || state.isVerifying || state.verifiedApk != null) {
            val total = state.totalBytes.coerceAtLeast(release.apkSizeBytes)
            val progress = when {
                state.verifiedApk != null -> 1f
                state.isVerifying -> 1f
                total > 0 -> (state.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                else -> 0f
            }

            Column(verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                CloudoraProgressBar(
                    progress = progress,
                    tone = if (state.verifiedApk != null) StatusTone.Ok else StatusTone.Accent,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val stepText = when {
                        state.verifiedApk != null -> "SHA-256 verified · Ready to install"
                        state.isVerifying -> "Verifying SHA-256 checksum..."
                        total > 0 -> "Downloading ${formatSizeMb(state.downloadedBytes)} / ${formatSizeMb(total)}"
                        else -> "Downloading ${formatSizeMb(state.downloadedBytes)}..."
                    }
                    Text(stepText, style = MaterialTheme.typography.bodySmall, color = palette.text)
                    Text(
                        "${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium.merge(TabularStyle),
                        color = palette.accent2,
                    )
                }
            }
        }

        if (state.needsInstallPermission) {
            StatusPill(
                text = "Allow 'Install unknown apps' to complete installation.",
                tone = StatusTone.Warn,
            )
        }

        if (state.installerLaunched) {
            StatusPill(
                text = "System installer opened — confirm in Android prompt.",
                tone = StatusTone.Ok,
            )
        }

        state.errorMessage?.let { err ->
            Text(text = err, style = MaterialTheme.typography.bodySmall, color = palette.danger)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            if (state.isDownloading) {
                CloudoraButton(
                    text = "Cancel",
                    onClick = onCancelDownload,
                    variant = ButtonVariant.Secondary,
                    modifier = Modifier.weight(1f),
                )
            } else if (!release.mandatory) {
                CloudoraButton(
                    text = "Later",
                    onClick = onDismissLater,
                    variant = ButtonVariant.Ghost,
                    modifier = Modifier.weight(1f),
                )
            }

            when {
                state.isDownloading || state.isVerifying -> {
                    CloudoraButton(
                        text = if (state.isVerifying) "Verifying..." else "Downloading...",
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.weight(1.4f),
                    )
                }
                state.needsInstallPermission -> {
                    CloudoraButton(
                        text = "Allow Install Permission",
                        onClick = onOpenInstallPermission,
                        modifier = Modifier.weight(1.6f),
                    )
                }
                state.verifiedApk != null -> {
                    CloudoraButton(
                        text = if (state.installerLaunched) "Re-open Installer" else "Install Now",
                        onClick = onInstallVerified,
                        leadingIcon = Icons.Rounded.InstallMobile,
                        modifier = Modifier.weight(1.6f),
                    )
                }
                else -> {
                    CloudoraButton(
                        text = if (state.errorMessage != null) "Retry" else "Update Now",
                        onClick = onStartDownload,
                        leadingIcon = Icons.Rounded.SystemUpdate,
                        modifier = Modifier.weight(1.6f),
                    )
                }
            }
        }
    }
}

private fun formatSizeMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format("%.1f MB", mb)
}
