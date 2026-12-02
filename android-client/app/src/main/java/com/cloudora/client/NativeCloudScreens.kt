package com.cloudora.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun fmtBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val u = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < u.size - 1) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${v.toInt()} B" else String.format("%.2f %s", v, u[i])
}

@Composable
fun SingleSignInScreen(
    initialServerUrl: String,
    initialEmail: String,
    onSignedIn: (serverUrl: String, cookie: String, email: String) -> Unit,
) {
    var serverUrl by remember(initialServerUrl) { mutableStateOf(initialServerUrl.ifBlank { "https://" }) }
    var email by remember(initialEmail) { mutableStateOf(initialEmail) }
    var password by remember { mutableStateOf("") }
    var totp by remember { mutableStateOf("") }
    var needs2fa by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val totpFocusRequester = remember { FocusRequester() }

    LaunchedEffect(needs2fa) {
        if (needs2fa) {
            totpFocusRequester.requestFocus()
        }
    }

    fun submitSignIn() {
        if (loading || !serverUrl.startsWith("http") || email.isBlank() || password.isBlank()) return
        loading = true
        error = null
        scope.launchSafe(
            work = { CloudApiClient.login(serverUrl, email, password, if (needs2fa) totp else null) },
            onDone = { res ->
                loading = false
                res.onSuccess { cookie -> onSignedIn(serverUrl, cookie, email) }
                    .onFailure { err ->
                        val msg = err.message ?: "Login failed"
                        if (msg.startsWith("2FA_REQUIRED:")) {
                            needs2fa = true
                            error = msg.removePrefix("2FA_REQUIRED:")
                        } else {
                            error = msg
                        }
                    }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Cloudora", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Sign in once to browse your Redmi cloud, preview media, download files, and run Auto-Backup.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))

        OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("Render Server URL") },
            placeholder = { Text("https://your-app.onrender.com") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Email") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (needs2fa) ImeAction.Next else ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = { submitSignIn() },
                onNext = { if (needs2fa) totpFocusRequester.requestFocus() },
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        if (needs2fa) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = totp,
                onValueChange = { totp = it },
                label = { Text("2FA Code (6 digits)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitSignIn() }),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().focusRequester(totpFocusRequester),
            )
        }

        error?.let {
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(it, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(18.dp))
        Button(
            enabled = !loading && serverUrl.startsWith("http") && email.isNotBlank() && password.isNotBlank(),
            shape = RoundedCornerShape(12.dp),
            onClick = { submitSignIn() },
            modifier = Modifier.fillMaxWidth().height(50.dp),
        ) {
            Text(if (loading) "Signing in..." else "Sign In to Cloudora")
        }
    }
}

@Composable
fun NativeCloudBrowserScreen(
    serverUrl: String,
    cookie: String,
    devices: List<DeviceDto>,
    selectedDeviceId: String,
    onSelectDevice: (String) -> Unit,
    volumeKey: String,
    onSelectVolume: (String) -> Unit,
    currentPath: String,
    onNavigatePath: (String) -> Unit,
    category: String,
    onSelectCategory: (String) -> Unit,
    entries: List<RemoteEntryDto>,
    stale: Boolean,
    loading: Boolean,
    error: String?,
    uploadStatus: String?,
    onRefresh: () -> Unit,
    onUploadClick: () -> Unit,
    onCreateFolder: (String) -> Unit,
    onPreview: (RemoteEntryDto) -> Unit,
    onDownload: (RemoteEntryDto) -> Unit,
    onShare: (RemoteEntryDto) -> Unit,
    onRename: (RemoteEntryDto, String) -> Unit,
    onDelete: (RemoteEntryDto) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    var sortBy by remember { mutableStateOf("name") }
    var sortAsc by remember { mutableStateOf(true) }
    var isGrid by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<RemoteEntryDto?>(null) }
    var renameText by remember { mutableStateOf("") }
    val thumbCache = remember { mutableStateMapOf<String, Bitmap?>() }

    val activeDevice = devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()
    val isOnline = activeDevice?.status == "online"

    val filtered = remember(entries, search, category, sortBy, sortAsc) {
        val base = entries.filter { e ->
            val matchSearch = search.isBlank() || e.name.contains(search.trim(), ignoreCase = true)
            val matchCat = when (category) {
                "all" -> true
                "image" -> !e.isDir && e.mimeCategory == "image"
                "video" -> !e.isDir && e.mimeCategory == "video"
                "document" -> !e.isDir && e.mimeCategory in setOf("pdf", "text", "document")
                else -> true
            }
            matchSearch && matchCat
        }
        val mult = if (sortAsc) 1 else -1
        base.sortedWith { a, b ->
            val d = (if (a.isDir) 0 else 1) - (if (b.isDir) 0 else 1)
            if (d != 0) d
            else when (sortBy) {
                "size" -> a.size.compareTo(b.size) * mult
                "date" -> a.modifiedAt.compareTo(b.modifiedAt) * mult
                else -> a.name.compareTo(b.name, ignoreCase = true) * mult
            }
        }
    }

    Scaffold(
        floatingActionButton = {
            if (isOnline) {
                FloatingActionButton(
                    onClick = onUploadClick,
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = Color.White,
                ) {
                    Icon(Icons.Default.Upload, contentDescription = "Upload")
                }
            }
        },
    ) { innerPad ->
        Column(
            modifier = Modifier.padding(innerPad).fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Compact Device & Storage Header
            ElevatedCard(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(activeDevice?.deviceName ?: "No Redmi Paired", fontWeight = FontWeight.SemiBold)
                            Surface(
                                color = if (isOnline) Color(0x263FB950) else Color(0x26F85149),
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    if (isOnline) "Online" else "Offline",
                                    color = if (isOnline) Color(0xFF56D364) else Color(0xFFFF7B72),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        val vol = activeDevice?.volumes?.firstOrNull { it.volumeKey == volumeKey }
                        Text(
                            if (vol != null && vol.totalBytes > 0) "${fmtBytes(vol.availableBytes)} free of ${fmtBytes(vol.totalBytes)}"
                            else "Tap Refresh to sync storage",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                }
            }

            // Polished Search Bar + Actions
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search files & folders...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (search.isNotEmpty()) {
                            IconButton(onClick = { search = "" }) { Icon(Icons.Default.Close, contentDescription = "Clear") }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                )
                FilledTonalIconButton(onClick = { showNewFolder = true }, enabled = isOnline) {
                    Icon(Icons.Default.CreateNewFolder, contentDescription = "New Folder")
                }
                FilledTonalIconButton(onClick = { isGrid = !isGrid }) {
                    Icon(if (isGrid) Icons.Default.List else Icons.Default.GridView, contentDescription = "Layout")
                }
            }

            // Single-line Scrollable Volume, Category & Sort Chips
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(selected = volumeKey == "internal", onClick = { onSelectVolume("internal") }, label = { Text("Internal") })
                FilterChip(selected = volumeKey == "microsd", onClick = { onSelectVolume("microsd") }, label = { Text("SD Card") })
                FilterChip(selected = category == "all", onClick = { onSelectCategory("all") }, label = { Text("All") })
                FilterChip(selected = category == "image", onClick = { onSelectCategory("image"); isGrid = true }, label = { Text("Photos") })
                FilterChip(selected = category == "video", onClick = { onSelectCategory("video"); isGrid = true }, label = { Text("Videos") })
                FilterChip(selected = category == "document", onClick = { onSelectCategory("document"); isGrid = false }, label = { Text("Docs") })
                AssistChip(
                    onClick = {
                        if (sortBy == "name") sortBy = "size"
                        else if (sortBy == "size") sortBy = "date"
                        else sortBy = "name"
                    },
                    label = { Text("Sort: ${sortBy.replaceFirstChar { it.uppercase() }}") },
                )
                AssistChip(
                    onClick = { sortAsc = !sortAsc },
                    label = { Text(if (sortAsc) "↑ Asc" else "↓ Desc") },
                )
            }

            if (currentPath.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onNavigatePath(currentPath.substringBeforeLast('/', "")) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                        Icon(Icons.Default.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Back")
                    }
                    Text("/$currentPath", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            uploadStatus?.let {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Text(it, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (stale) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Text("Redmi is offline — showing cached file list.", modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            error?.let {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Text(it, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }

            if (loading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else if (filtered.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No files found", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (isGrid) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 156.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 80.dp),
                ) {
                    items(filtered, key = { it.relativePath }) { item ->
                        if (item.mimeCategory == "image" && isOnline && !thumbCache.containsKey(item.relativePath)) {
                            LaunchedEffect(item.relativePath) {
                                thumbCache[item.relativePath] = null
                                withContext(Dispatchers.IO) {
                                    val bytes = CloudApiClient.fetchPreviewBytes(serverUrl, cookie, activeDevice?.id ?: "", volumeKey, item.relativePath).getOrNull()
                                    if (bytes != null && bytes.isNotEmpty() && bytes.size < 6 * 1024 * 1024) {
                                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                        withContext(Dispatchers.Main) { thumbCache[item.relativePath] = bmp }
                                    }
                                }
                            }
                        }

                        var menuOpen by remember { mutableStateOf(false) }
                        ElevatedCard(
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().clickable { if (item.isDir) onNavigatePath(item.relativePath) else onPreview(item) },
                        ) {
                            Column {
                                Box(
                                    modifier = Modifier.fillMaxWidth().height(118.dp).background(Color(0xFF0D1117)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val bmp = thumbCache[item.relativePath]
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = item.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        CategoryIconBadge(item.isDir, item.mimeCategory, large = true)
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
                                        Text(if (item.isDir) "Folder" else fmtBytes(item.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (!item.isDir && isOnline) {
                                        Box {
                                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                                                Icon(Icons.Default.MoreVert, contentDescription = "Options")
                                            }
                                            EntryActionMenu(
                                                expanded = menuOpen,
                                                onDismiss = { menuOpen = false },
                                                onPreview = { menuOpen = false; onPreview(item) },
                                                onDownload = { menuOpen = false; onDownload(item) },
                                                onShare = { menuOpen = false; onShare(item) },
                                                onRename = { menuOpen = false; renameTarget = item; renameText = item.name },
                                                onDelete = { menuOpen = false; onDelete(item) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 80.dp)) {
                    items(filtered, key = { it.relativePath }) { item ->
                        var menuOpen by remember { mutableStateOf(false) }
                        ElevatedCard(
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().clickable { if (item.isDir) onNavigatePath(item.relativePath) else onPreview(item) },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CategoryIconBadge(item.isDir, item.mimeCategory, large = false)
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                    Text(
                                        if (item.isDir) "Folder" else "${fmtBytes(item.size)} • ${item.mimeCategory}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isOnline) {
                                    Box {
                                        IconButton(onClick = { menuOpen = true }) {
                                            Icon(Icons.Default.MoreVert, contentDescription = "Actions")
                                        }
                                        EntryActionMenu(
                                            expanded = menuOpen,
                                            isDir = item.isDir,
                                            onDismiss = { menuOpen = false },
                                            onPreview = { menuOpen = false; onPreview(item) },
                                            onDownload = { menuOpen = false; onDownload(item) },
                                            onShare = { menuOpen = false; onShare(item) },
                                            onRename = { menuOpen = false; renameTarget = item; renameText = item.name },
                                            onDelete = { menuOpen = false; onDelete(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewFolder) {
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text("Create Folder") },
            text = { OutlinedTextField(value = newFolderName, onValueChange = { newFolderName = it }, label = { Text("Folder Name") }, singleLine = true) },
            confirmButton = {
                Button(onClick = {
                    val name = newFolderName.trim()
                    showNewFolder = false
                    newFolderName = ""
                    if (name.isNotEmpty()) onCreateFolder(name)
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showNewFolder = false }) { Text("Cancel") } },
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename") },
            text = { OutlinedTextField(value = renameText, onValueChange = { renameText = it }, label = { Text("New Name") }, singleLine = true) },
            confirmButton = {
                Button(onClick = {
                    val n = renameText.trim()
                    renameTarget = null
                    if (n.isNotEmpty()) onRename(target, n)
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CategoryIconBadge(isDir: Boolean, category: String, large: Boolean) {
    val (icon, tint, bg) = when {
        isDir -> Triple(Icons.Default.Folder, Color(0xFF58A6FF), Color(0x262F81F7))
        category == "image" -> Triple(Icons.Default.Image, Color(0xFF56D364), Color(0x263FB950))
        category == "video" -> Triple(Icons.Default.Videocam, Color(0xFFD2A8FF), Color(0x26A371F7))
        category == "pdf" -> Triple(Icons.Default.PictureAsPdf, Color(0xFFFF7B72), Color(0x26F85149))
        else -> Triple(Icons.Default.InsertDriveFile, Color(0xFF8B949E), Color(0x268B949E))
    }
    Box(
        modifier = Modifier
            .size(if (large) 56.dp else 40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(if (large) 30.dp else 22.dp))
    }
}

@Composable
private fun EntryActionMenu(
    expanded: Boolean,
    isDir: Boolean = false,
    onDismiss: () -> Unit,
    onPreview: () -> Unit,
    onDownload: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (!isDir) {
            DropdownMenuItem(text = { Text("Preview") }, leadingIcon = { Icon(Icons.Default.Visibility, null) }, onClick = onPreview)
            DropdownMenuItem(text = { Text("Save to Phone") }, leadingIcon = { Icon(Icons.Default.Download, null) }, onClick = onDownload)
            DropdownMenuItem(text = { Text("Encrypted Share") }, leadingIcon = { Icon(Icons.Default.Share, null) }, onClick = onShare)
        }
        DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Default.Edit, null) }, onClick = onRename)
        DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Default.Delete, null) }, onClick = onDelete)
    }
}

@Composable
fun NativePreviewDialog(
    entry: RemoteEntryDto,
    bytes: ByteArray?,
    loading: Boolean,
    error: String?,
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (loading) {
                    CircularProgressIndicator()
                } else if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                } else if (bytes != null && entry.mimeCategory == "image") {
                    val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = entry.name,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Text("Could not decode image preview.")
                    }
                } else if (bytes != null && entry.mimeCategory == "text") {
                    Text(String(bytes.take(4000).toByteArray(), Charsets.UTF_8), style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Tap Save to download ${entry.name} (${fmtBytes(entry.size)}).")
                }
            }
        },
        confirmButton = { Button(onClick = onDownload) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private fun <T> CoroutineScope.launchSafe(
    work: suspend () -> T,
    onDone: (T) -> Unit,
) {
    this.launch(Dispatchers.IO) {
        val res = work()
        withContext(Dispatchers.Main) { onDone(res) }
    }
}
