package com.presentplus.app.feature.gallery

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalMediaItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long
)

@Composable
fun GalleryScreen(
    onNavigateBack: () -> Unit
) {
    val colors = PresentTheme.colors
    val context = LocalContext.current

    val requiredPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, requiredPermission) == PackageManager.PERMISSION_GRANTED
        )
    }
    var mediaItems by remember { mutableStateOf<List<LocalMediaItem>>(emptyList()) }
    var selectedItem by remember { mutableStateOf<LocalMediaItem?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
    }

    LaunchedEffect(hasPermission) {
        if (hasPermission) {
            mediaItems = loadLocalImages(context)
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Photo & Media Gallery", onNavigateBack = onNavigateBack) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!hasPermission) {
                Column(modifier = Modifier.padding(PresentSpacing.lg)) {
                    PresentEmptyState(
                        icon = Icons.Rounded.PhotoLibrary,
                        title = "Media Permission Needed",
                        description = "Allow read access to display your local photos and albums offline.",
                        actionLabel = "Grant Media Access",
                        onAction = { permissionLauncher.launch(requiredPermission) }
                    )
                }
            } else if (mediaItems.isEmpty()) {
                Column(modifier = Modifier.padding(PresentSpacing.lg)) {
                    PresentEmptyState(
                        icon = Icons.Rounded.PhotoLibrary,
                        title = "No Photos Found",
                        description = "No local images were found in MediaStore."
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 110.dp),
                    contentPadding = PaddingValues(PresentSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(PresentSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(PresentSpacing.xs)
                ) {
                    items(mediaItems, key = { it.id }) { item ->
                        AsyncImage(
                            model = item.uri,
                            contentDescription = item.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedItem = item }
                        )
                    }
                }
            }
        }
    }

    selectedItem?.let { item ->
        AlertDialog(
            onDismissRequest = { selectedItem = null },
            title = { Text(item.displayName, maxLines = 1) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    AsyncImage(
                        model = item.uri,
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(12.dp))
                    )
                    Text(
                        "Size: ${Formatters.formatBytes(item.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryText
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedItem = null }) { Text("Close") }
            }
        )
    }
}

private suspend fun loadLocalImages(context: Context): List<LocalMediaItem> = withContext(Dispatchers.IO) {
    val result = mutableListOf<LocalMediaItem>()
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.SIZE
    )
    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        projection,
        null,
        null,
        "${MediaStore.Images.Media.DATE_ADDED} DESC"
    )?.use { cursor ->
        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
        var count = 0
        while (cursor.moveToNext() && count < 120) {
            val id = cursor.getLong(idCol)
            val name = cursor.getString(nameCol) ?: "Photo"
            val size = cursor.getLong(sizeCol)
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            result.add(LocalMediaItem(id, uri, name, size))
            count++
        }
    }
    result
}
