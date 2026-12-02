package com.pocketcloud.agent.update

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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

    val canDismiss = !release.mandatory && !state.isDownloading && !state.isVerifying

    AlertDialog(
        onDismissRequest = { if (canDismiss) onDismissLater() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (release.mandatory) "Mandatory Update Required" else "Agent Update Available",
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Current: v$currentVersionName ($currentVersionCode) -> Latest: v${release.versionName} (${release.versionCode})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("What's new:", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = release.releaseNotes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (state.isDownloading || state.isVerifying) {
                    val total = state.totalBytes.coerceAtLeast(release.apkSizeBytes)
                    val progress = if (total > 0) (state.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val dlText = if (state.isVerifying) {
                        "Verifying SHA-256 checksum..."
                    } else if (total > 0) {
                        "Downloading: ${formatSizeMb(state.downloadedBytes)} / ${formatSizeMb(total)} (${(progress * 100).toInt()}%)"
                    } else {
                        "Downloading: ${formatSizeMb(state.downloadedBytes)}..."
                    }
                    Text(dlText, style = MaterialTheme.typography.bodySmall)
                }

                if (state.needsInstallPermission) {
                    Text(
                        "Permission needed: allow 'Install unknown apps' for this app, then return to finish installing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }

                if (state.installerLaunched) {
                    Text(
                        "System package installer opened. Confirm installation in Android's prompt to complete the update.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            when {
                state.isDownloading || state.isVerifying -> {
                    Button(onClick = {}, enabled = false) {
                        Text(if (state.isVerifying) "Verifying..." else "Downloading...")
                    }
                }
                state.needsInstallPermission -> {
                    Button(onClick = onOpenInstallPermission) {
                        Text("Allow Install Permission")
                    }
                }
                state.verifiedApk != null -> {
                    Button(onClick = onInstallVerified) {
                        Text(if (state.installerLaunched) "Re-open Installer" else "Install Now")
                    }
                }
                else -> {
                    Button(onClick = onStartDownload) {
                        Text(if (state.errorMessage != null) "Retry" else "Update Now")
                    }
                }
            }
        },
        dismissButton = {
            if (state.isDownloading) {
                TextButton(onClick = onCancelDownload) {
                    Text("Cancel")
                }
            } else if (!release.mandatory) {
                TextButton(onClick = onDismissLater) {
                    Text("Later")
                }
            }
        },
    )
}

private fun formatSizeMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format("%.1f MB", mb)
}
