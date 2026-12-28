package com.presentplus.app.feature.files

import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import java.io.File

data class StorageStats(
    val totalBytes: Long,
    val availableBytes: Long,
    val usedBytes: Long
)

data class LocalDocEntry(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
)

@Composable
fun FilesScreen(
    onNavigateBack: () -> Unit
) {
    val colors = PresentTheme.colors
    val context = LocalContext.current

    val storageStats = remember {
        val stat = StatFs(Environment.getDataDirectory().path)
        val total = stat.totalBytes
        val avail = stat.availableBytes
        StorageStats(totalBytes = total, availableBytes = avail, usedBytes = total - avail)
    }

    var cacheSizeBytes by remember {
        mutableStateOf(calculateDirSize(context.cacheDir))
    }

    var pickedEntries by remember { mutableStateOf<List<LocalDocEntry>>(emptyList()) }
    var pickedFolderName by remember { mutableStateOf<String?>(null) }

    val treeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val doc = DocumentFile.fromTreeUri(context, uri)
            pickedFolderName = doc?.name ?: "Selected Folder"
            pickedEntries = doc?.listFiles()?.map {
                LocalDocEntry(
                    name = it.name ?: "Unnamed",
                    isDirectory = it.isDirectory,
                    sizeBytes = it.length()
                )
            }?.sortedWith(compareByDescending<LocalDocEntry> { it.isDirectory }.thenBy { it.name })
                ?: emptyList()
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Files & Storage", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                val progress = if (storageStats.totalBytes > 0) {
                    (storageStats.usedBytes.toFloat() / storageStats.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f

                PresentCard {
                    Text("Internal Storage", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    Text(
                        "${Formatters.formatBytes(storageStats.usedBytes)} used of ${Formatters.formatBytes(storageStats.totalBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.secondaryText
                    )
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    PresentProgressBar(progress = progress)
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    Text(
                        "${Formatters.formatBytes(storageStats.availableBytes)} free",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary
                    )
                }
            }

            item {
                PresentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("App Cache", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                            Text(Formatters.formatBytes(cacheSizeBytes), style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                        }
                        PresentSecondaryButton(
                            text = "Clear Cache",
                            icon = Icons.Rounded.CleaningServices,
                            onClick = {
                                context.cacheDir.deleteRecursively()
                                cacheSizeBytes = calculateDirSize(context.cacheDir)
                                Toast.makeText(context, "App cache cleared", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }

            item {
                PresentPrimaryButton(
                    text = "Browse Folder (Storage Access Framework)",
                    icon = Icons.Rounded.FolderOpen,
                    onClick = { treeLauncher.launch(null) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (pickedFolderName != null) {
                item { PresentSectionHeader(title = pickedFolderName ?: "Folder") }
                items(pickedEntries) { entry ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (entry.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Description,
                                contentDescription = null,
                                tint = if (entry.isDirectory) colors.accent else colors.primary
                            )
                            Spacer(modifier = Modifier.width(PresentSpacing.md))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(
                                    if (entry.isDirectory) "Folder" else Formatters.formatBytes(entry.sizeBytes),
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
}

private fun calculateDirSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var size = 0L
    dir.listFiles()?.forEach { file ->
        size += if (file.isDirectory) calculateDirSize(file) else file.length()
    }
    return size
}
