package com.cloudora.client

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.viewinterop.AndroidView
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cloudora.client.ui.buildCloudoraImageLoader
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.PillShape
import com.cloudora.client.ui.theme.TabularStyle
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
    pendingGoogleCode: String? = null,
    onConsumeGoogleCode: () -> Unit = {},
    onSignedIn: (serverUrl: String, cookie: String, email: String) -> Unit,
) {
    val context = LocalContext.current
    val palette = CloudoraTheme.palette
    var serverUrl by remember(initialServerUrl) { mutableStateOf(initialServerUrl.ifBlank { "https://" }) }
    var email by remember(initialEmail) { mutableStateOf(initialEmail) }
    var password by remember { mutableStateOf("") }
    val otpDigits = remember { mutableStateListOf("", "", "", "", "", "") }
    var needs2fa by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var googleLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val otpRequesters = remember { List(6) { FocusRequester() } }
    val totp = otpDigits.joinToString("")

    LaunchedEffect(pendingGoogleCode) {
        val code = pendingGoogleCode?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        onConsumeGoogleCode()
        if (!serverUrl.startsWith("http")) {
            error = "Enter your Render Server URL before completing Google Sign-In."
            return@LaunchedEffect
        }
        googleLoading = true
        error = null
        val res = withContext(Dispatchers.IO) { CloudApiClient.exchangeGoogleLoginCode(serverUrl, code) }
        googleLoading = false
        res.onSuccess { (cookie, gEmail) ->
            onSignedIn(serverUrl, cookie, gEmail.ifBlank { email })
        }.onFailure { err ->
            error = err.message ?: "Google Sign-In failed"
        }
    }

    LaunchedEffect(needs2fa) {
        if (needs2fa) {
            otpRequesters[0].requestFocus()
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(CloudoraSpacing.xl),
        contentAlignment = Alignment.Center,
    ) {
        CloudoraCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_cloudora_logo),
                    contentDescription = "Cloudora logo",
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                )
                Text(
                    text = "Cloudora",
                    style = MaterialTheme.typography.headlineLarge.copy(brush = palette.accentGradient),
                )
            }
            Spacer(Modifier.height(CloudoraSpacing.xs))
            Text(
                text = "Sign in once to browse your Redmi cloud, preview media, download files, and run Auto-Backup.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )

            Spacer(Modifier.height(CloudoraSpacing.lg))

            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Render Server URL") },
                placeholder = { Text("https://your-app.onrender.com") },
                singleLine = true,
                shape = ControlShape,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(CloudoraSpacing.sm))
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                shape = ControlShape,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(CloudoraSpacing.sm))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = if (needs2fa) ImeAction.Next else ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { submitSignIn() },
                    onNext = { if (needs2fa) otpRequesters[0].requestFocus() },
                ),
                shape = ControlShape,
                modifier = Modifier.fillMaxWidth(),
            )

            if (needs2fa) {
                Spacer(Modifier.height(CloudoraSpacing.md))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = palette.accent2, modifier = Modifier.size(16.dp))
                    Text("2FA Authenticator Code", style = MaterialTheme.typography.labelMedium, color = palette.accent2)
                }
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (idx in 0 until 6) {
                        val digit = otpDigits[idx]
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                                .clip(ControlShape)
                                .background(palette.surface2)
                                .border(
                                    width = if (digit.isNotEmpty()) 1.5.dp else 1.dp,
                                    color = if (digit.isNotEmpty()) palette.accent else palette.border,
                                    shape = ControlShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicTextField(
                                value = digit,
                                onValueChange = { raw ->
                                    val digits = raw.filter { it.isDigit() }
                                    if (digits.length > 1) {
                                        for (i in 0 until 6) {
                                            otpDigits[i] = digits.getOrNull(i)?.toString() ?: ""
                                        }
                                        otpRequesters[digits.length.coerceAtMost(5)].requestFocus()
                                    } else {
                                        otpDigits[idx] = digits
                                        if (digits.isNotEmpty() && idx < 5) {
                                            otpRequesters[idx + 1].requestFocus()
                                        }
                                    }
                                },
                                singleLine = true,
                                cursorBrush = SolidColor(palette.accent2),
                                textStyle = TextStyle(
                                    color = palette.text,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                    fontFeatureSettings = "tnum",
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = if (idx == 5) ImeAction.Done else ImeAction.Next,
                                ),
                                keyboardActions = KeyboardActions(onDone = { submitSignIn() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(otpRequesters[idx])
                                    .onKeyEvent { ev ->
                                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.Backspace && otpDigits[idx].isEmpty() && idx > 0) {
                                            otpRequesters[idx - 1].requestFocus()
                                            true
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }
                    }
                }
            }

            error?.let { err ->
                Spacer(Modifier.height(CloudoraSpacing.sm))
                Surface(
                    shape = ControlShape,
                    color = palette.dangerSoft,
                    border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(err, color = palette.danger, modifier = Modifier.padding(CloudoraSpacing.sm), style = MaterialTheme.typography.bodySmall)
                }
            }

            Spacer(Modifier.height(CloudoraSpacing.lg))
            CloudoraButton(
                text = if (loading) "Signing in..." else "Sign In to Cloudora",
                onClick = { submitSignIn() },
                enabled = !loading && !googleLoading && serverUrl.startsWith("http") && email.isNotBlank() && password.isNotBlank() && (!needs2fa || totp.length == 6),
                leadingIcon = Icons.Rounded.Lock,
                height = 52.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(CloudoraSpacing.sm))
            CloudoraButton(
                text = if (googleLoading) "Opening Google..." else "Sign in with Google",
                variant = ButtonVariant.Secondary,
                onClick = {
                    if (loading || googleLoading || !serverUrl.startsWith("http")) return@CloudoraButton
                    googleLoading = true
                    error = null
                    scope.launchSafe(
                        work = { CloudApiClient.fetchGoogleLoginUrl(serverUrl, email) },
                        onDone = { res ->
                            googleLoading = false
                            res.onSuccess { authUrl ->
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
                                }.onFailure { err ->
                                    error = err.message ?: "Cannot open browser for Google Sign-In"
                                }
                            }.onFailure { err ->
                                error = err.message ?: "Google Sign-In failed"
                            }
                        },
                    )
                },
                enabled = !loading && !googleLoading && serverUrl.startsWith("http"),
                leadingIcon = Icons.Rounded.AccountCircle,
                height = 48.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
fun HomeDashboardScreen(
    userEmail: String,
    devices: List<DeviceDto>,
    selectedDeviceId: String,
    entries: List<RemoteEntryDto>,
    backupEnabled: Boolean,
    backupSummary: String,
    uploadStatus: String?,
    onOpenFiles: (category: String, volumeKey: String) -> Unit,
    onUploadClick: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenProgress: (() -> Unit)? = null,
    onRefresh: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    val activeDevice = devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()
    val isOnline = activeDevice?.status == "online"
    val internalVol = activeDevice?.volumes?.firstOrNull { it.volumeKey == "internal" }
    val sdVol = activeDevice?.volumes?.firstOrNull { it.volumeKey == "microsd" }
    val totalBytes = activeDevice?.volumes?.filter { it.status == "writable" || it.status == "readable" || it.status == "mounted" }?.sumOf { it.totalBytes } ?: 0L
    val usedBytes = activeDevice?.volumes?.filter { it.status == "writable" || it.status == "readable" || it.status == "mounted" }?.sumOf { it.usedBytes } ?: 0L
    val availBytes = activeDevice?.volumes?.filter { it.status == "writable" || it.status == "readable" || it.status == "mounted" }?.sumOf { it.availableBytes } ?: 0L
    val usedPct = if (totalBytes > 0) ((usedBytes * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
    val displayName = userEmail.substringBefore('@').ifBlank { "Cloudora" }.replaceFirstChar { it.uppercase() }
    val recentFiles = remember(entries) { entries.filter { !it.isDir }.take(6) }
    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
    ) {
        // Top compact account/action strip (page title lives in LibrarySubPageHeader)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Signed in as $displayName",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.muted,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    GlassIconButton(
                        icon = Icons.Rounded.Refresh,
                        contentDescription = "Refresh",
                        onClick = onRefresh,
                    )
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(palette.accentGradient)
                            .clickable(onClick = onOpenProfile),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = displayName.firstOrNull()?.toString() ?: "C",
                            style = MaterialTheme.typography.titleSmall,
                            color = palette.onAccent,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        if (!uploadStatus.isNullOrBlank()) {
            item {
                GlassUploadPanel(statusText = uploadStatus, onOpenProgress = onOpenProgress)
            }
        }

        // Storage Overview Glass Card
        item {
            GlassCard(elevated = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
                ) {
                    StorageRing(
                        percent = usedPct,
                        size = 80.dp,
                        strokeWidth = 7.dp,
                        label = "Storage $usedPct% used",
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                        ) {
                            Text(
                                text = activeDevice?.deviceName ?: "No Redmi Paired",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.text,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            StatusPill(
                                text = if (isOnline) "Online" else "Offline",
                                tone = if (isOnline) StatusTone.Ok else StatusTone.Danger,
                                showDot = true,
                            )
                        }
                        Text(
                            text = "${fmtBytes(usedBytes)} used · ${fmtBytes(availBytes)} free",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            color = palette.text,
                        )
                        Text(
                            text = "Total capacity: ${fmtBytes(totalBytes)}",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            color = palette.muted,
                        )
                    }
                }
            }
        }

        // Quick Actions Row
        item {
            Text("QUICK ACTIONS", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            Spacer(Modifier.height(CloudoraSpacing.xs))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                GlassButton(
                    text = "Upload",
                    leadingIcon = Icons.Rounded.CloudUpload,
                    enabled = isOnline,
                    onClick = onUploadClick,
                    height = 42.dp,
                )
                GlassButton(
                    text = "Photos",
                    variant = ButtonVariant.Secondary,
                    leadingIcon = Icons.Rounded.Image,
                    onClick = { onOpenFiles("image", "internal") },
                    height = 42.dp,
                )
                GlassButton(
                    text = "Videos",
                    variant = ButtonVariant.Secondary,
                    leadingIcon = Icons.Rounded.Videocam,
                    onClick = { onOpenFiles("video", "internal") },
                    height = 42.dp,
                )
                GlassButton(
                    text = "Docs",
                    variant = ButtonVariant.Secondary,
                    leadingIcon = Icons.Rounded.Description,
                    onClick = { onOpenFiles("document", "internal") },
                    height = 42.dp,
                )
            }
        }

        // Storage Volumes
        item {
            Text("STORAGE VOLUMES", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            Spacer(Modifier.height(CloudoraSpacing.xs))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                GlassCard(
                    modifier = Modifier.weight(1f),
                    onClick = { onOpenFiles("all", "internal") },
                ) {
                    DualToneFolderIcon(size = 32.dp)
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text("Internal", style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = internalVol?.let { "${fmtBytes(it.availableBytes)} free" } ?: "Tap to browse",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = palette.muted,
                    )
                }
                GlassCard(
                    modifier = Modifier.weight(1f),
                    onClick = { onOpenFiles("all", "microsd") },
                ) {
                    DualToneFolderIcon(size = 32.dp)
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text("SD Card", style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = sdVol?.let { if (it.status == "writable" || it.status == "readable" || it.status == "mounted") "${fmtBytes(it.availableBytes)} free" else it.status } ?: "Not selected",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = palette.muted,
                    )
                }
            }
        }

        // Backup Status Card
        item {
            GlassCard(onClick = onOpenBackup) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Auto-Backup Status", style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
                        Text(backupSummary, style = MaterialTheme.typography.bodySmall, color = palette.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    StatusPill(
                        text = if (backupEnabled) "Active" else "Paused",
                        tone = if (backupEnabled) StatusTone.Ok else StatusTone.Muted,
                    )
                }
            }
        }

        // Recent Files
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("RECENT FILES", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                TextButton(onClick = { onOpenFiles("all", "internal") }) {
                    Text("View All", color = palette.accent)
                }
            }
            if (recentFiles.isEmpty()) {
                GlassCard {
                    Text("No files loaded yet. Tap Refresh or browse My Files.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                    recentFiles.forEach { f ->
                        GlassCard(
                            contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                            onClick = { onOpenFiles("all", f.volumeKey) },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                            ) {
                                CategoryIconBadge(isDir = false, category = f.mimeCategory, large = false)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(f.name, style = MaterialTheme.typography.bodyMedium, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${if (f.volumeKey == "microsd") "SD Card" else "Internal"} · ${fmtBytes(f.size)}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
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
    onUploadFolderClick: (() -> Unit)? = null,
    onOpenProgress: (() -> Unit)? = null,
    onCreateFolder: (String) -> Unit,
    onPreview: (RemoteEntryDto) -> Unit,
    onDownload: (RemoteEntryDto) -> Unit,
    onShare: (RemoteEntryDto) -> Unit,
    onRename: (RemoteEntryDto, String) -> Unit,
    onDelete: (RemoteEntryDto) -> Unit,
    onDeleteBatch: ((List<RemoteEntryDto>) -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    var search by remember { mutableStateOf("") }
    var sortBy by remember { mutableStateOf("date") }
    var sortAsc by remember { mutableStateOf(false) }
    var gotoDate by remember { mutableStateOf<String?>(null) }
    var dateExactMode by remember { mutableStateOf(true) }
    var showDatePicker by remember { mutableStateOf(false) }
    var isGrid by remember { mutableStateOf(true) }
    var showNewFolder by remember { mutableStateOf(false) }
    var showUploadChoice by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<RemoteEntryDto?>(null) }
    var renameText by remember { mutableStateOf("") }
    var sheetTarget by remember { mutableStateOf<RemoteEntryDto?>(null) }
    var deleteConfirmTarget by remember { mutableStateOf<RemoteEntryDto?>(null) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var filebasePinMsg by remember { mutableStateOf<String?>(null) }
    val pinScope = rememberCoroutineScope()

    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val isScrolled by remember(isGrid) {
        derivedStateOf {
            if (isGrid) gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 32
            else listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 32
        }
    }

    val activeDevice = remember(devices, selectedDeviceId) {
        devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()
    }
    val isOnline = activeDevice?.status == "online"
    val activeVol = remember(activeDevice, volumeKey) {
        activeDevice?.volumes?.firstOrNull { it.volumeKey == volumeKey }
    }
    val usedPct = remember(activeVol) {
        if (activeVol != null && activeVol.totalBytes > 0) {
            ((activeVol.usedBytes * 100) / activeVol.totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
    }

    val filtered by remember(entries, search, category, sortBy, sortAsc, gotoDate, dateExactMode) {
        derivedStateOf {
            fun localYmd(modifiedAt: String): String = runCatching {
                LocalDate.ofInstant(Instant.parse(modifiedAt), ZoneId.systemDefault()).toString()
            }.getOrElse { modifiedAt.take(10) }

            val q = search.trim()
            val base = entries.filter { e ->
                val ymd = localYmd(e.modifiedAt)
                val matchSearch = q.isBlank() ||
                    e.name.contains(q, ignoreCase = true) ||
                    (ymd.isNotEmpty() && ymd.startsWith(q))
                val matchCat = when (category) {
                    "all" -> true
                    "image" -> !e.isDir && e.mimeCategory == "image"
                    "video" -> !e.isDir && e.mimeCategory == "video"
                    "document" -> !e.isDir && e.mimeCategory in setOf("pdf", "text", "document")
                    else -> true
                }
                val matchDate = if (gotoDate == null) {
                    true
                } else {
                    !e.isDir && ymd.isNotEmpty() && if (dateExactMode) ymd == gotoDate else ymd <= gotoDate!!
                }
                matchSearch && matchCat && matchDate
            }
            val mult = if (sortAsc) 1 else -1
            base.sortedWith { a, b ->
                val d = (if (a.isDir) 0 else 1) - (if (b.isDir) 0 else 1)
                if (d != 0) d
                else when (sortBy) {
                    "size" -> a.size.compareTo(b.size) * mult
                    "date" -> {
                        val ta = runCatching { Instant.parse(a.modifiedAt).toEpochMilli() }.getOrDefault(0L)
                        val tb = runCatching { Instant.parse(b.modifiedAt).toEpochMilli() }.getOrDefault(0L)
                        ta.compareTo(tb) * mult
                    }
                    else -> a.name.compareTo(b.name, ignoreCase = true) * mult
                }
            }
        }
    }

    val selectionMode = selectedPaths.isNotEmpty()
    val dateSections by remember(filtered, sortBy) {
        derivedStateOf {
            if (sortBy != "date") return@derivedStateOf null
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val yesterday = today.minusDays(1)
            val fmt = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.getDefault())
            val map = LinkedHashMap<String, MutableList<RemoteEntryDto>>()
            val labels = mutableMapOf<String, String>()
            for (e in filtered) {
                if (e.isDir) {
                    labels["__folders__"] = "Folders"
                    map.getOrPut("__folders__") { mutableListOf() }.add(e)
                    continue
                }
                val date = runCatching { Instant.parse(e.modifiedAt).atZone(zone).toLocalDate() }.getOrNull()
                val key = date?.toString() ?: "unknown"
                if (!labels.containsKey(key)) {
                    labels[key] = when (date) {
                        null -> "Unknown Date"
                        today -> "Today"
                        yesterday -> "Yesterday"
                        else -> date.format(fmt)
                    }
                }
                map.getOrPut(key) { mutableListOf() }.add(e)
            }
            map.entries.map { (k, v) -> Triple(k, labels[k] ?: k, v.toList()) }
        }
    }

    val callbacks = remember(selectionMode, currentPath, isOnline) {
        FileActionCallbacks(
            onOpen = { item ->
                if (selectionMode) {
                    selectedPaths = if (item.relativePath in selectedPaths) {
                        selectedPaths - item.relativePath
                    } else {
                        selectedPaths + item.relativePath
                    }
                } else if (item.isDir) {
                    onNavigatePath(item.relativePath)
                } else {
                    onPreview(item)
                }
            },
            onLongPress = { item ->
                selectedPaths = if (item.relativePath in selectedPaths) {
                    selectedPaths - item.relativePath
                } else {
                    selectedPaths + item.relativePath
                }
            },
            onOpenSheet = { item -> sheetTarget = item },
        )
    }

    val baseUrl = remember(serverUrl) { serverUrl.trim().trimEnd('/') }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        floatingActionButton = {
            if (isOnline && !selectionMode) {
                ExtendedFloatingActionButton(
                    onClick = {
                        if (onUploadFolderClick != null) showUploadChoice = true else onUploadClick()
                    },
                    expanded = !isScrolled,
                    icon = { Icon(Icons.Rounded.CloudUpload, contentDescription = "Upload") },
                    text = { Text("Upload") },
                    containerColor = palette.accent,
                    contentColor = palette.onAccent,
                    shape = PillShape,
                    modifier = Modifier.padding(bottom = rememberCloudoraBottomBarInset(extraPadding = 4.dp)),
                )
            }
        },
    ) { innerPad ->
        val bottomInset = rememberCloudoraBottomBarInset()
        val listBottomInset = if (isOnline && !selectionMode) rememberCloudoraBottomBarInset(extraPadding = 76.dp) else bottomInset
        val chromeVisible = rememberChromeVisibleOnScroll(
            forceVisible = selectionMode || loading || filtered.isEmpty(),
            key = isGrid to currentPath,
            readPosition = {
                if (isGrid) gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                else listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            },
        )
        var topChromePx by remember { mutableIntStateOf(0) }
        val topChromeDp = with(LocalDensity.current) { topChromePx.toDp() }

        Box(
            modifier = Modifier
                .padding(innerPad)
                .fillMaxSize(),
        ) {
            // Content Area: Skeleton / Empty / Grid / List (full-bleed beneath Samsung-style top fade overlay)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = CloudoraSpacing.md),
            ) {
                if (loading) {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                        contentPadding = PaddingValues(top = topChromeDp, bottom = listBottomInset),
                    ) {
                        items(7) {
                            ShimmerBox(modifier = Modifier.fillMaxWidth().height(60.dp))
                        }
                    }
                } else if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(top = topChromeDp, bottom = bottomInset),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            icon = Icons.Rounded.FolderOpen,
                            title = "No files found",
                            description = if (search.isNotBlank()) "Try clearing your search filter." else "Upload photos, videos, or documents to store them on your Redmi.",
                            action = if (isOnline) {
                                {
                                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                                        CloudoraButton(
                                            text = "Upload Files",
                                            onClick = onUploadClick,
                                            leadingIcon = Icons.Rounded.CloudUpload,
                                        )
                                        if (onUploadFolderClick != null) {
                                            CloudoraButton(
                                                text = "Upload Folder",
                                                variant = ButtonVariant.Secondary,
                                                onClick = onUploadFolderClick,
                                                leadingIcon = Icons.Rounded.FolderOpen,
                                            )
                                        }
                                    }
                                }
                            } else null,
                        )
                    }
                } else if (isGrid) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Adaptive(minSize = 156.dp),
                        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                        contentPadding = PaddingValues(top = topChromeDp, bottom = listBottomInset),
                    ) {
                    val sections = dateSections
                    if (sections != null) {
                        for ((secKey, secLabel, secItems) in sections) {
                            item(key = "hdr_$secKey", span = { GridItemSpan(maxLineSpan) }) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(secLabel, style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${secItems.size} ${if (secItems.size == 1) "item" else "items"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                    )
                                }
                            }
                            itemsIndexed(
                                items = secItems,
                                key = { idx, item -> "${item.entryId.ifBlank { item.relativePath }}#${item.isDir}#$idx" },
                                contentType = { _, item -> if (item.isDir) "dir" else item.mimeCategory },
                            ) { _, item ->
                                val encPath = remember(item.relativePath) { Uri.encode(item.relativePath) }
                                val encDev = remember(activeDevice?.id) { Uri.encode(activeDevice?.id ?: "") }
                                val encVol = remember(volumeKey) { Uri.encode(volumeKey) }
                                val thumbUrl = if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && item.entryId.isNotBlank()) {
                                    if (item.thumbPackDriveId.isNotBlank() && item.thumbLength > 0L) {
                                        "$baseUrl/api/files/thumb-pack/${Uri.encode(item.thumbPackDriveId)}?entryId=${Uri.encode(item.entryId)}&off=${item.thumbOffset}&len=${item.thumbLength}&vId=${Uri.encode(item.vaultId)}&kv=${item.keyVersion}&vkv=${item.vaultKeyVersion}"
                                    } else {
                                        "$baseUrl/api/files/thumbnail?deviceId=$encDev&volumeKey=$encVol&entryId=${Uri.encode(item.entryId)}"
                                    }
                                } else {
                                    "$baseUrl/api/files/thumbnail?deviceId=$encDev&volumeKey=$encVol&path=$encPath"
                                }
                                val previewUrl = if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && item.entryId.isNotBlank()) {
                                    "$baseUrl/api/transfers/download?deviceId=$encDev&volumeKey=$encVol&fileId=${Uri.encode(item.entryId)}"
                                } else {
                                    "$baseUrl/api/transfers/download?deviceId=$encDev&volumeKey=$encVol&path=$encPath&preview=1"
                                }

                                FileGridCard(
                                    item = item,
                                    thumbnailUrl = thumbUrl,
                                    previewUrl = previewUrl,
                                    imageLoader = imageLoader,
                                    isSelected = item.relativePath in selectedPaths,
                                    selectionMode = selectionMode,
                                    isOnline = isOnline,
                                    callbacks = callbacks,
                                )
                            }
                        }
                    } else {
                        itemsIndexed(
                            items = filtered,
                            key = { idx, item -> "${item.entryId.ifBlank { item.relativePath }}#${item.isDir}#$idx" },
                            contentType = { _, item -> if (item.isDir) "dir" else item.mimeCategory },
                        ) { _, item ->
                            val encPath = remember(item.relativePath) { Uri.encode(item.relativePath) }
                            val encDev = remember(activeDevice?.id) { Uri.encode(activeDevice?.id ?: "") }
                            val encVol = remember(volumeKey) { Uri.encode(volumeKey) }
                            val thumbUrl = if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && item.entryId.isNotBlank()) {
                                if (item.thumbPackDriveId.isNotBlank() && item.thumbLength > 0L) {
                                    "$baseUrl/api/files/thumb-pack/${Uri.encode(item.thumbPackDriveId)}?entryId=${Uri.encode(item.entryId)}&off=${item.thumbOffset}&len=${item.thumbLength}&vId=${Uri.encode(item.vaultId)}&kv=${item.keyVersion}&vkv=${item.vaultKeyVersion}"
                                } else {
                                    "$baseUrl/api/files/thumbnail?deviceId=$encDev&volumeKey=$encVol&entryId=${Uri.encode(item.entryId)}"
                                }
                            } else {
                                "$baseUrl/api/files/thumbnail?deviceId=$encDev&volumeKey=$encVol&path=$encPath"
                            }
                            val previewUrl = if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3") && item.entryId.isNotBlank()) {
                                "$baseUrl/api/transfers/download?deviceId=$encDev&volumeKey=$encVol&fileId=${Uri.encode(item.entryId)}"
                            } else {
                                "$baseUrl/api/transfers/download?deviceId=$encDev&volumeKey=$encVol&path=$encPath&preview=1"
                            }

                            FileGridCard(
                                item = item,
                                thumbnailUrl = thumbUrl,
                                previewUrl = previewUrl,
                                imageLoader = imageLoader,
                                isSelected = item.relativePath in selectedPaths,
                                selectionMode = selectionMode,
                                isOnline = isOnline,
                                callbacks = callbacks,
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                    contentPadding = PaddingValues(top = topChromeDp, bottom = listBottomInset),
                ) {
                    val sections = dateSections
                    if (sections != null) {
                        for ((secKey, secLabel, secItems) in sections) {
                            item(key = "hdr_$secKey") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(secLabel, style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${secItems.size} ${if (secItems.size == 1) "item" else "items"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                    )
                                }
                            }
                            itemsIndexed(
                                items = secItems,
                                key = { idx, item -> "${item.entryId.ifBlank { item.relativePath }}#${item.isDir}#$idx" },
                                contentType = { _, item -> if (item.isDir) "dir" else item.mimeCategory },
                            ) { _, item ->
                                FileListRow(
                                    item = item,
                                    isSelected = item.relativePath in selectedPaths,
                                    selectionMode = selectionMode,
                                    isOnline = isOnline,
                                    callbacks = callbacks,
                                )
                            }
                        }
                    } else {
                        itemsIndexed(
                            items = filtered,
                            key = { idx, item -> "${item.entryId.ifBlank { item.relativePath }}#${item.isDir}#$idx" },
                            contentType = { _, item -> if (item.isDir) "dir" else item.mimeCategory },
                        ) { _, item ->
                            FileListRow(
                                item = item,
                                isSelected = item.relativePath in selectedPaths,
                                selectionMode = selectionMode,
                                isOnline = isOnline,
                                callbacks = callbacks,
                            )
                        }
                    }
                }
            }
        }

            SamsungGalleryTopOverlay(
                visible = chromeVisible,
                onMeasuredHeightPx = { topChromePx = it },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CloudoraSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                ) {
                    if (selectionMode) {
                        val allSelected = filtered.isNotEmpty() && selectedPaths.size == filtered.size
                        val selectedFiles = filtered.filter { it.relativePath in selectedPaths && !it.isDir }
                        val pinnableFiles = selectedFiles.filter { it.entryId.isNotBlank() }
                        val firstSelected = filtered.firstOrNull { it.relativePath in selectedPaths }
                        val wantPin = pinnableFiles.any { !it.pinnedImportant }
                        CloudoraCard(elevated = true, contentPadding = PaddingValues(horizontal = CloudoraSpacing.sm, vertical = CloudoraSpacing.xs)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    IconButton(
                                        onClick = { selectedPaths = emptySet() },
                                        modifier = Modifier.size(38.dp),
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Clear selection", tint = palette.text)
                                    }
                                    Text(
                                        "${selectedPaths.size} selected",
                                        style = MaterialTheme.typography.titleMedium.merge(TabularStyle),
                                        fontWeight = FontWeight.Bold,
                                        color = palette.text,
                                    )
                                }
                                CloudoraChip(
                                    label = if (allSelected) "None" else "All",
                                    selected = allSelected,
                                    leadingIcon = Icons.Rounded.SelectAll,
                                    onClick = {
                                        selectedPaths = if (allSelected) emptySet() else filtered.map { it.relativePath }.toSet()
                                    },
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (pinnableFiles.isNotEmpty() && cookie.isNotBlank() && activeDevice != null) {
                                    CloudoraChip(
                                        label = if (wantPin) "Pin Important" else "Unpin",
                                        selected = !wantPin,
                                        leadingIcon = if (wantPin) Icons.Rounded.StarBorder else Icons.Rounded.Star,
                                        onClick = {
                                            selectedPaths = emptySet()
                                            filebasePinMsg = if (wantPin) {
                                                "Pinning ${pinnableFiles.size} file(s) as Important in Cloud..."
                                            } else {
                                                "Unpinning ${pinnableFiles.size} file(s)..."
                                            }
                                            pinScope.launch(Dispatchers.IO) {
                                                var done = 0
                                                var lastErr: String? = null
                                                for (f in pinnableFiles) {
                                                    val r = CloudApiClient.toggleImportantPinAndSync(
                                                        serverUrl = serverUrl,
                                                        cookie = cookie,
                                                        deviceId = activeDevice.id,
                                                        volumeKey = f.volumeKey.ifBlank { volumeKey },
                                                        entryId = f.entryId,
                                                        pinnedImportant = wantPin,
                                                    )
                                                    if (r.isSuccess) done++ else lastErr = r.exceptionOrNull()?.message
                                                }
                                                withContext(Dispatchers.Main) {
                                                    filebasePinMsg = if (done > 0) {
                                                        if (wantPin) "Pinned $done file(s) Important (Protected in Drive)" else "Unpinned $done file(s)"
                                                    } else {
                                                        lastErr ?: "Pin Important failed"
                                                    }
                                                    onRefresh()
                                                }
                                            }
                                        },
                                    )
                                }
                                if (selectedFiles.isNotEmpty() && cookie.isNotBlank() && activeDevice != null) {
                                    CloudoraChip(
                                        label = "Save to Cloud",
                                        selected = false,
                                        leadingIcon = Icons.Rounded.CloudUpload,
                                        onClick = {
                                            selectedPaths = emptySet()
                                            filebasePinMsg = "Saving ${selectedFiles.size} file(s) to Cloud cache..."
                                            pinScope.launch(Dispatchers.IO) {
                                                val res = CloudApiClient.saveFilesToCloudLru(
                                                    serverUrl = serverUrl,
                                                    cookie = cookie,
                                                    deviceId = activeDevice.id,
                                                    volumeKey = volumeKey,
                                                    items = selectedFiles,
                                                )
                                                withContext(Dispatchers.Main) {
                                                    filebasePinMsg = res.getOrElse { it.message ?: "Save to Cloud failed" }
                                                    onRefresh()
                                                }
                                            }
                                        },
                                    )
                                }
                                if (selectedPaths.size == 1 && firstSelected != null && !firstSelected.isDir) {
                                    CloudoraChip(
                                        label = "Share",
                                        selected = false,
                                        leadingIcon = Icons.Rounded.Share,
                                        onClick = {
                                            onShare(firstSelected)
                                            selectedPaths = emptySet()
                                        },
                                    )
                                }
                                if (isOnline || selectedPaths.isNotEmpty()) {
                                    CloudoraChip(
                                        label = "Delete",
                                        selected = false,
                                        leadingIcon = Icons.Rounded.DeleteOutline,
                                        onClick = {
                                            val targets = filtered.filter { it.relativePath in selectedPaths }
                                            if (onDeleteBatch != null) {
                                                onDeleteBatch(targets)
                                            } else {
                                                targets.forEach(onDelete)
                                            }
                                            selectedPaths = emptySet()
                                        },
                                    )
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SearchField(
                                value = search,
                                onValueChange = { search = it },
                                placeholder = "Search files & folders...",
                                modifier = Modifier.weight(1f),
                            )
                            CloudoraIconButton(
                                icon = Icons.Rounded.CreateNewFolder,
                                contentDescription = "New Folder",
                                enabled = isOnline,
                                onClick = { showNewFolder = true },
                            )
                            CloudoraIconButton(
                                icon = if (isGrid) Icons.Rounded.ViewList else Icons.Rounded.GridView,
                                contentDescription = if (isGrid) "List view" else "Grid view",
                                tinted = isGrid,
                                onClick = { isGrid = !isGrid },
                            )
                            CloudoraIconButton(
                                icon = Icons.Rounded.Refresh,
                                contentDescription = "Refresh files",
                                onClick = onRefresh,
                            )
                        }

                        filebasePinMsg?.let { msg ->
                            CloudoraCard(contentPadding = PaddingValues(horizontal = CloudoraSpacing.sm, vertical = 6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { filebasePinMsg = null }) { Text("OK") }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CloudoraChip("Internal", selected = volumeKey == "internal", onClick = { onSelectVolume("internal") })
                            CloudoraChip("SD Card", selected = volumeKey == "microsd", onClick = { onSelectVolume("microsd") })
                            CloudoraChip("All", selected = category == "all", onClick = { onSelectCategory("all") })
                            CloudoraChip("Photos", selected = category == "image", onClick = { onSelectCategory("image"); isGrid = true })
                            CloudoraChip("Videos", selected = category == "video", onClick = { onSelectCategory("video"); isGrid = true })
                            CloudoraChip("Docs", selected = category == "document", onClick = { onSelectCategory("document") })
                            CloudoraChip(
                                label = "Sort: ${sortBy.replaceFirstChar { it.uppercase() }}",
                                selected = false,
                                onClick = {
                                    sortBy = when (sortBy) {
                                        "name" -> "size"
                                        "size" -> "date"
                                        else -> "name"
                                    }
                                },
                            )
                            CloudoraChip(
                                label = if (sortAsc) "↑ Asc" else "↓ Desc",
                                selected = false,
                                onClick = { sortAsc = !sortAsc },
                            )
                            CloudoraChip(
                                label = if (gotoDate != null) "Date: $gotoDate" else "Go to Date",
                                selected = gotoDate != null,
                                onClick = { showDatePicker = true },
                            )
                            if (gotoDate != null) {
                                CloudoraChip(
                                    label = if (dateExactMode) "On date" else "≤ Date",
                                    selected = true,
                                    onClick = { dateExactMode = !dateExactMode },
                                )
                                CloudoraChip(
                                    label = "Clear Date",
                                    selected = false,
                                    onClick = { gotoDate = null },
                                )
                            }
                        }
                    }

                    if (currentPath.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                        ) {
                            CloudoraButton(
                                text = "Back",
                                onClick = { onNavigatePath(currentPath.substringBeforeLast('/', "")) },
                                variant = ButtonVariant.Secondary,
                                leadingIcon = Icons.Rounded.ArrowBack,
                                height = 40.dp,
                            )
                            Text(
                                text = "/$currentPath",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    GlassUploadPanel(statusText = uploadStatus, onOpenProgress = onOpenProgress)

                    if (stale) {
                        CloudoraToastBanner(
                            message = "Redmi is offline — showing cached file list.",
                            tone = StatusTone.Warn,
                        )
                    }

                    error?.let { err ->
                        CloudoraCard(elevated = true, contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(err, color = palette.danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(CloudoraSpacing.xs))
                                CloudoraButton(text = "Retry", onClick = onRefresh, variant = ButtonVariant.Secondary, height = 38.dp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showUploadChoice) {
        CloudoraBottomSheet(
            onDismiss = { showUploadChoice = false },
            title = "Upload to Cloudora",
        ) {
            SheetActionRow(icon = Icons.Rounded.CloudUpload, label = "Upload Files (Multiple)") {
                showUploadChoice = false
                onUploadClick()
            }
            if (onUploadFolderClick != null) {
                SheetActionRow(icon = Icons.Rounded.FolderOpen, label = "Upload Entire Folder (with Subfolders)") {
                    showUploadChoice = false
                    onUploadFolderClick()
                }
            }
        }
    }

    // Bottom sheet for file actions (replaces cramped dropdowns)
    sheetTarget?.let { target ->
        CloudoraBottomSheet(
            onDismiss = { sheetTarget = null },
            title = target.name,
        ) {
            if (!target.isDir) {
                SheetActionRow(icon = Icons.Rounded.Visibility, label = "Preview") {
                    sheetTarget = null
                    onPreview(target)
                }
                SheetActionRow(icon = Icons.Rounded.Download, label = "Save to Phone") {
                    sheetTarget = null
                    onDownload(target)
                }
                SheetActionRow(icon = Icons.Rounded.Share, label = "Encrypted Share") {
                    sheetTarget = null
                    onShare(target)
                }
                if (target.entryId.isNotBlank() && cookie.isNotBlank() && activeDevice != null) {
                    SheetActionRow(
                        icon = Icons.Rounded.Star,
                        label = if (target.pinnedImportant) "Unpin Important" else "Pin Important in Cloud",
                        subtitle = "Saves to dedicated Important role (never auto-removed)",
                    ) {
                        sheetTarget = null
                        val wantPin = !target.pinnedImportant
                        filebasePinMsg = if (wantPin) "Pinning ${target.name} to Cloud..." else "Updating pin..."
                        pinScope.launch(Dispatchers.IO) {
                            val r = CloudApiClient.toggleImportantPinAndSync(
                                serverUrl = serverUrl,
                                cookie = cookie,
                                deviceId = activeDevice.id,
                                volumeKey = target.volumeKey.ifBlank { volumeKey },
                                entryId = target.entryId,
                                pinnedImportant = wantPin,
                            )
                            withContext(Dispatchers.Main) {
                                filebasePinMsg = r.getOrElse { it.message ?: "Pin update failed" }
                                onRefresh()
                            }
                        }
                    }
                    SheetActionRow(
                        icon = Icons.Rounded.CloudUpload,
                        label = "Save to Cloud Cache",
                        subtitle = "Saves encrypted copy to Cloud LRU pool for offline access",
                    ) {
                        sheetTarget = null
                        filebasePinMsg = "Saving ${target.name} to Cloud cache..."
                        pinScope.launch(Dispatchers.IO) {
                            val res = CloudApiClient.saveFilesToCloudLru(
                                serverUrl = serverUrl,
                                cookie = cookie,
                                deviceId = activeDevice.id,
                                volumeKey = volumeKey,
                                items = listOf(target),
                            )
                            withContext(Dispatchers.Main) {
                                filebasePinMsg = res.getOrElse { it.message ?: "Save to Cloud failed" }
                                onRefresh()
                            }
                        }
                    }
                }
            }
            SheetActionRow(icon = Icons.Rounded.Edit, label = "Rename") {
                sheetTarget = null
                renameText = target.name
                renameTarget = target
            }
            SheetActionRow(icon = Icons.Rounded.Delete, label = "Delete", danger = true) {
                sheetTarget = null
                deleteConfirmTarget = target
            }
        }
    }

    deleteConfirmTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteConfirmTarget = null },
            containerColor = palette.surface,
            title = { Text("Delete Permanently?") },
            text = { Text("Delete \"${target.name}\" permanently from Redmi?") },
            confirmButton = {
                CloudoraButton(
                    text = "Delete",
                    variant = ButtonVariant.Danger,
                    onClick = {
                        deleteConfirmTarget = null
                        onDelete(target)
                    },
                )
            },
            dismissButton = {
                CloudoraButton(text = "Cancel", variant = ButtonVariant.Ghost, onClick = { deleteConfirmTarget = null })
            },
        )
    }

    if (showDatePicker) {
        val pickerState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            gotoDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("Go")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        gotoDate = null
                        showDatePicker = false
                    },
                ) {
                    Text("Clear")
                }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }

    if (showNewFolder) {
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            containerColor = palette.surface,
            title = { Text("Create Folder") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Folder Name") },
                    singleLine = true,
                    shape = ControlShape,
                )
            },
            confirmButton = {
                CloudoraButton(
                    text = "Create",
                    onClick = {
                        val name = newFolderName.trim()
                        showNewFolder = false
                        newFolderName = ""
                        if (name.isNotEmpty()) onCreateFolder(name)
                    },
                )
            },
            dismissButton = {
                CloudoraButton(text = "Cancel", variant = ButtonVariant.Ghost, onClick = { showNewFolder = false })
            },
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = palette.surface,
            title = { Text("Rename") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("New Name") },
                    singleLine = true,
                    shape = ControlShape,
                )
            },
            confirmButton = {
                CloudoraButton(
                    text = "Rename",
                    onClick = {
                        val n = renameText.trim()
                        renameTarget = null
                        if (n.isNotEmpty()) onRename(target, n)
                    },
                )
            },
            dismissButton = {
                CloudoraButton(text = "Cancel", variant = ButtonVariant.Ghost, onClick = { renameTarget = null })
            },
        )
    }
}

@Composable
private fun SheetActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    subtitle: String? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    Surface(
        onClick = onClick,
        shape = ControlShape,
        color = if (danger) palette.dangerSoft else palette.surface2,
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 50.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            Icon(icon, contentDescription = null, tint = if (danger) palette.danger else palette.accent)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (danger) palette.danger else palette.text,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
fun NativePreviewDialog(
    entry: RemoteEntryDto,
    bytes: ByteArray?,
    localFile: File? = null,
    loading: Boolean,
    error: String?,
    currentIndex: Int = 0,
    totalCount: Int = 1,
    hasPrev: Boolean = false,
    hasNext: Boolean = false,
    serverUrl: String = "",
    cookie: String = "",
    deviceId: String = "",
    onPrev: () -> Unit = {},
    onNext: () -> Unit = {},
    onOpenExternal: (File) -> Unit = {},
    onDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    val ext = remember(entry.name) { entry.name.substringAfterLast('.', "").lowercase() }
    val isImage = entry.mimeCategory == "image" || ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif")
    val isVideo = entry.mimeCategory == "video" || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")
    val isPdf = entry.mimeCategory == "pdf" || ext == "pdf"
    val isText = entry.mimeCategory == "text" || ext in setOf(
        "txt", "md", "csv", "json", "log", "xml", "yaml", "yml",
        "html", "htm", "css", "js", "ts", "tsx", "jsx", "py", "kt", "java", "sql", "sh", "ini", "conf"
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = palette.bg,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Full-screen Top Bar
                Surface(color = palette.surface) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = CloudoraSpacing.sm, vertical = CloudoraSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Close", tint = palette.text)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = palette.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (totalCount > 0) {
                                Text(
                                    text = "${currentIndex + 1} / $totalCount • ${fmtBytes(entry.size)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.muted,
                                )
                            }
                        }
                        if (localFile != null) {
                            IconButton(onClick = { onOpenExternal(localFile) }) {
                                Icon(Icons.Rounded.OpenInNew, contentDescription = "Open with App", tint = palette.accent2)
                            }
                        }
                        IconButton(onClick = onDownload) {
                            Icon(Icons.Rounded.Download, contentDescription = "Save to Phone", tint = palette.accent)
                        }
                    }
                }

                // Full-screen Content Stage (swipe left/right to navigate)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .pointerInput(entry.relativePath, hasPrev, hasNext) {
                            var dragTotal = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { dragTotal = 0f },
                                onDragEnd = {
                                    if (dragTotal < -90f && hasNext) onNext()
                                    else if (dragTotal > 90f && hasPrev) onPrev()
                                    dragTotal = 0f
                                },
                                onHorizontalDrag = { _, dragAmount ->
                                    dragTotal += dragAmount
                                },
                            )
                        }
                        .padding(if (isVideo || isImage) 0.dp else CloudoraSpacing.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                        ) {
                            CircularProgressIndicator(color = palette.accent)
                            Text("Loading ${entry.name}...", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                    } else if (error != null) {
                        Text(error, color = palette.danger, style = MaterialTheme.typography.bodyMedium)
                    } else if (bytes != null && isImage) {
                        val bmp = remember(bytes) {
                            try {
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                var sample = 1
                                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) {
                                    sample *= 2
                                }
                                BitmapFactory.decodeByteArray(
                                    bytes,
                                    0,
                                    bytes.size,
                                    BitmapFactory.Options().apply { inSampleSize = sample },
                                )
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = entry.name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                            )
                        } else {
                            Text("Could not decode image preview.", color = palette.muted)
                        }
                    } else if (bytes != null && isText) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(ControlShape)
                                .background(palette.surface)
                                .verticalScroll(rememberScrollState())
                                .padding(CloudoraSpacing.md),
                        ) {
                            Text(
                                String(bytes.take(64000).toByteArray(), Charsets.UTF_8),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.text,
                            )
                        }
                    } else if (isVideo && serverUrl.startsWith("http") && cookie.isNotBlank() && deviceId.isNotBlank()) {
                        key("${entry.entryId}:${entry.relativePath}") {
                            ClientStreamingVideoPlayer(
                                entry = entry,
                                serverUrl = serverUrl,
                                cookie = cookie,
                                deviceId = deviceId,
                            )
                        }
                    } else if (localFile != null && isVideo) {
                        key(localFile.absolutePath) {
                            ClientVideoPlayer(filePath = localFile.absolutePath)
                        }
                    } else if (localFile != null && isPdf) {
                        val pdfPages = remember(localFile.absolutePath) {
                            runCatching {
                                val pfd = ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_READ_ONLY)
                                val renderer = PdfRenderer(pfd)
                                val out = mutableListOf<Bitmap>()
                                val maxPages = renderer.pageCount.coerceAtMost(30)
                                for (i in 0 until maxPages) {
                                    renderer.openPage(i).use { page ->
                                        val w = (page.width * 2).coerceIn(600, 1440)
                                        val h = (page.height * (w.toFloat() / page.width.coerceAtLeast(1))).toInt().coerceAtLeast(1)
                                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                        bmp.eraseColor(android.graphics.Color.WHITE)
                                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        out.add(bmp)
                                    }
                                }
                                renderer.close()
                                pfd.close()
                                out
                            }.getOrNull()
                        }
                        if (!pdfPages.isNullOrEmpty()) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                            ) {
                                items(pdfPages.size) { idx ->
                                    Image(
                                        bitmap = pdfPages[idx].asImageBitmap(),
                                        contentDescription = "Page ${idx + 1}",
                                        modifier = Modifier.fillMaxWidth().clip(ControlShape),
                                        contentScale = ContentScale.FillWidth,
                                    )
                                }
                            }
                        } else {
                            GlassCard(elevated = true) {
                                Text("Could not render PDF inline.", color = palette.muted)
                                Spacer(Modifier.height(CloudoraSpacing.sm))
                                GlassButton(
                                    text = "Open with PDF App",
                                    leadingIcon = Icons.Rounded.OpenInNew,
                                    onClick = { onOpenExternal(localFile) },
                                )
                            }
                        }
                    } else if (localFile != null) {
                        GlassCard(elevated = true, modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                            ) {
                                CategoryIconBadge(isDir = false, category = entry.mimeCategory, large = true)
                                Text(entry.name, style = MaterialTheme.typography.titleMedium, color = palette.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${fmtBytes(entry.size)} · Ready to open", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                                    GlassButton(
                                        text = "Open with App",
                                        leadingIcon = Icons.Rounded.OpenInNew,
                                        onClick = { onOpenExternal(localFile) },
                                    )
                                    GlassButton(
                                        text = "Save",
                                        variant = ButtonVariant.Secondary,
                                        leadingIcon = Icons.Rounded.Download,
                                        onClick = onDownload,
                                    )
                                }
                            }
                        }
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                        ) {
                            Text(
                                "Tap Save to download ${entry.name} (${fmtBytes(entry.size)}).",
                                color = palette.muted,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            CloudoraButton(
                                text = "Save to Phone",
                                onClick = onDownload,
                                leadingIcon = Icons.Rounded.Download,
                            )
                        }
                    }
                }

            }
        }
    }
}

private fun formatClientMediaMs(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return String.format("%d:%02d", totalSec / 60, totalSec % 60)
}

@Composable
internal fun ClientStreamingVideoPlayer(
    entry: RemoteEntryDto,
    serverUrl: String,
    cookie: String,
    deviceId: String,
    bottomControlsPadding: Dp = 0.dp,
    onControlsToggle: ((Boolean) -> Unit)? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var retryNonce by remember(entry.entryId, entry.relativePath) { mutableIntStateOf(0) }
    var loadFullVideo by remember(entry.entryId, entry.relativePath) { mutableStateOf(false) }
    var initialSeekMs by remember(entry.entryId, entry.relativePath) { mutableIntStateOf(0) }
    var isPartialPreview by remember(entry.entryId, entry.relativePath, retryNonce) { mutableStateOf(false) }
    var cachedFilePath by remember(entry.entryId, entry.relativePath, retryNonce) { mutableStateOf<String?>(null) }
    var streamUrl by remember(entry.entryId, entry.relativePath, retryNonce) { mutableStateOf<String?>(null) }
    var bufferedBytes by remember(entry.entryId, entry.relativePath, retryNonce) { mutableLongStateOf(0L) }
    var streamError by remember(entry.entryId, entry.relativePath, retryNonce) { mutableStateOf<String?>(null) }
    var waitingForComplete by remember(entry.entryId, entry.relativePath, retryNonce) { mutableStateOf(false) }

    val proxy = remember(entry.entryId, entry.relativePath, serverUrl, cookie, deviceId, retryNonce, loadFullVideo) {
        com.cloudora.client.crypto.E2eeVideoStreamProxy(
            serverUrl = serverUrl,
            cookie = cookie,
            deviceId = deviceId,
            volumeKey = entry.volumeKey,
            path = entry.relativePath,
            entryId = entry.entryId,
            encryptionVersion = entry.encryptionVersion,
            plainSize = entry.size,
            quality = if (loadFullVideo) "original" else "standard",
        )
    }

    LaunchedEffect(proxy) {
        val existingCache = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.cloudora.client.crypto.MediaCacheManager.pruneExpired(context.cacheDir)
            com.cloudora.client.crypto.MediaCacheManager.getCachedFile(context.cacheDir, deviceId, entry)
        }
        if (existingCache != null) {
            cachedFilePath = existingCache.absolutePath
            return@LaunchedEffect
        }

        val url = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            proxy.start(context.cacheDir) { completedTemp ->
                com.cloudora.client.crypto.MediaCacheManager.promoteFile(
                    context.cacheDir,
                    deviceId,
                    entry,
                    completedTemp,
                )
            }
        }
        streamUrl = url

        while (cachedFilePath == null) {
            val err = proxy.getError()
            if (err != null) {
                streamError = err
                break
            }
            bufferedBytes = proxy.getWrittenBytes()
            if (proxy.isPartialPreview()) isPartialPreview = true
            if (proxy.isUpstreamDone() && bufferedBytes == 0L) {
                streamError = "Video stream returned no data"
                break
            }
            if (proxy.isUpstreamDone() && waitingForComplete) {
                val promoted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.cloudora.client.crypto.MediaCacheManager.getCachedFile(context.cacheDir, deviceId, entry)
                }
                if (promoted != null) {
                    cachedFilePath = promoted.absolutePath
                    waitingForComplete = false
                    break
                }
            }
            kotlinx.coroutines.delay(200L)
        }
    }

    DisposableEffect(proxy) {
        onDispose {
            // Immediately aborts active OkHttp Call + closes socket + triggers TRANSFER_CANCEL on agent
            proxy.stop()
            streamUrl = null
        }
    }

    val readyLocal = cachedFilePath
    val activeUrl = streamUrl
    when {
        streamError != null -> {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                    modifier = Modifier.padding(CloudoraSpacing.md),
                ) {
                    Text(
                        text = "Video failed: $streamError",
                        color = Color(0xFFFF6B6B),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = { retryNonce++ }) {
                        Text("Retry")
                    }
                }
            }
        }
        readyLocal != null -> {
            key(readyLocal) {
                ClientVideoPlayer(
                    filePath = readyLocal,
                    bottomControlsPadding = bottomControlsPadding,
                    onControlsToggle = onControlsToggle,
                    onPlaybackError = {
                        runCatching { File(readyLocal).delete() }
                        cachedFilePath = null
                        retryNonce++
                    },
                )
            }
        }
        activeUrl != null && bufferedBytes > 0L && !waitingForComplete -> {
            Box(modifier = Modifier.fillMaxSize()) {
                key(activeUrl) {
                    ClientVideoPlayer(
                        filePath = activeUrl,
                        initialSeekMs = initialSeekMs,
                        bottomControlsPadding = bottomControlsPadding,
                        onControlsToggle = onControlsToggle,
                        onCompleted = {
                            if (isPartialPreview && !loadFullVideo) {
                                initialSeekMs = 60_000
                                loadFullVideo = true
                                retryNonce++
                            }
                        },
                        onPlaybackError = {
                            if (!proxy.isUpstreamDone()) {
                                waitingForComplete = true
                                proxy.prefetchRemaining()
                            } else {
                                streamError = it
                            }
                        },
                    )
                }
                if (isPartialPreview && !loadFullVideo) {
                    Surface(
                        onClick = {
                            initialSeekMs = 0
                            loadFullVideo = true
                            retryNonce++
                        },
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Black.copy(alpha = 0.72f),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = if (bottomControlsPadding > 0.dp) 74.dp else 56.dp),
                    ) {
                        Text(
                            text = "1-min 360p preview • Watch Full Video",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }
        else -> {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                ) {
                    CircularProgressIndicator(color = Color.White)
                    val totalText = if (entry.size > 0L) " / ${fmtBytes(entry.size)}" else ""
                    val msg = if (waitingForComplete) {
                        "Finalizing video (${fmtBytes(bufferedBytes)}$totalText)..."
                    } else if (bufferedBytes > 0L) {
                        "Buffering (${fmtBytes(bufferedBytes)}$totalText)..."
                    } else {
                        "Connecting to device..."
                    }
                    Text(msg, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ClientVideoPlayer(
    filePath: String,
    initialSeekMs: Int = 0,
    bottomControlsPadding: Dp = 0.dp,
    onControlsToggle: ((Boolean) -> Unit)? = null,
    onCompleted: (() -> Unit)? = null,
    onPlaybackError: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val player = remember(filePath) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 60_000, 1_500, 3_000)
            .setTargetBufferBytes(24 * 1024 * 1024)
            .build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
    }
    var isPrepared by remember(filePath) { mutableStateOf(false) }
    var isBuffering by remember(filePath) { mutableStateOf(true) }
    var isPlaying by remember(filePath) { mutableStateOf(false) }
    var isMuted by remember(filePath) { mutableStateOf(false) }
    var durationMs by remember(filePath) { mutableIntStateOf(0) }
    var currentMs by remember(filePath) { mutableIntStateOf(0) }
    var isSeeking by remember(filePath) { mutableStateOf(false) }
    var showControls by remember(filePath) { mutableStateOf(true) }

    val latestOnCompleted by rememberUpdatedState(onCompleted)
    val latestOnPlaybackError by rememberUpdatedState(onPlaybackError)
    val latestOnControlsToggle by rememberUpdatedState(onControlsToggle)

    DisposableEffect(player) {
        var completionNotified = false
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    isPrepared = true
                    durationMs = player.duration.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                } else if (playbackState == Player.STATE_ENDED && !completionNotified) {
                    completionNotified = true
                    isPlaying = false
                    currentMs = durationMs
                    showControls = true
                    latestOnControlsToggle?.invoke(true)
                    latestOnCompleted?.invoke()
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                latestOnPlaybackError?.invoke(error.message ?: "Video playback failed")
            }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(filePath), initialSeekMs.toLong())
        player.playWhenReady = true
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(isPlaying, isSeeking, player) {
        while (isPlaying && !isSeeking) {
            currentMs = player.currentPosition.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            kotlinx.coroutines.delay(300L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                val next = !showControls
                showControls = next
                onControlsToggle?.invoke(next)
            },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    keepScreenOn = true
                    this.player = player
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxSize(),
        )

        if (!isPrepared || isBuffering) {
            CircularProgressIndicator(color = Color.White)
        }

        if (showControls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.72f),
                                Color.Black.copy(alpha = 0.88f),
                            )
                        )
                    )
                    .navigationBarsPadding()
                    .padding(bottom = bottomControlsPadding)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(formatClientMediaMs(currentMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = currentMs.toFloat().coerceIn(0f, durationMs.coerceAtLeast(1).toFloat()),
                        onValueChange = {
                            isSeeking = true
                            currentMs = it.toInt()
                        },
                        onValueChangeFinished = {
                            player.seekTo(currentMs.toLong())
                            isSeeking = false
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
                        modifier = Modifier.weight(1f),
                    )
                    Text(formatClientMediaMs(durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = {
                        val target = (player.currentPosition - 10_000).coerceAtLeast(0L)
                        player.seekTo(target)
                        currentMs = target.toInt()
                    }) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s", tint = Color.White)
                    }
                    IconButton(onClick = {
                        if (player.playWhenReady) {
                            player.pause()
                            isPlaying = false
                        } else {
                            player.play()
                        }
                    }) {
                        Icon(
                            imageVector = if (player.playWhenReady) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (player.playWhenReady) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(onClick = {
                        val target = (player.currentPosition + 10_000).coerceAtMost(durationMs.coerceAtLeast(0).toLong())
                        player.seekTo(target)
                        currentMs = target.toInt()
                    }) {
                        Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s", tint = Color.White)
                    }
                    IconButton(onClick = {
                        isMuted = !isMuted
                        player.volume = if (isMuted) 0f else 1f
                    }) {
                        Icon(
                            imageVector = if (isMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                            contentDescription = if (isMuted) "Unmute" else "Mute",
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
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

private fun formatCloudBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.lastIndex) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${v.toLong()} B" else String.format(java.util.Locale.US, "%.2f %s", v, units[i])
}

@Composable
fun NativeCloudServicesScreen(
    serverUrl: String,
    cookie: String?,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<CloudApiClient.CloudServicesSnapshot?>(null) }
    var loading by remember { mutableStateOf(false) }
    var actionMsg by remember { mutableStateOf<String?>(null) }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Clouds, 1 = Drive Pool, 2 = Activity
    var livePolling by remember { mutableStateOf(true) }
    var syncingId by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var managingProvider by remember { mutableStateOf<CloudApiClient.CloudProviderUsage?>(null) }
    var managingDrive by remember { mutableStateOf<CloudApiClient.GoogleDriveAccountItem?>(null) }
    var confirmPurgeProvider by remember { mutableStateOf<CloudApiClient.CloudProviderUsage?>(null) }
    var confirmPurgeDrive by remember { mutableStateOf<CloudApiClient.GoogleDriveAccountItem?>(null) }
    var flowLogs by remember { mutableStateOf<List<CloudApiClient.FlowLogItem>>(emptyList()) }

    fun modeLabel(mode: String): String = when (mode) {
        "drop" -> "Cloudora Drop Only (Direct Sharing)"
        "staging" -> "Staging Only (Delete After Sync)"
        "lru_cache" -> "Cache & Thumbnails (Auto LRU)"
        "important_only" -> "Save Important / Pinned Only"
        "video_cache" -> "Video Cache (Fast-Start & Streaming)"
        "agent_retrieve" -> "Retrieve from Mobile Agent (Auto LRU)"
        "emergency" -> "Emergency Fallback Only"
        "disabled" -> "Blocked / Disabled (Never Use)"
        else -> mode
    }

    fun modeShort(mode: String): String = when (mode) {
        "drop" -> "Cloudora Drop"
        "staging" -> "Staging"
        "lru_cache" -> "Cache & Thumbs"
        "important_only" -> "Pinned Safe"
        "video_cache" -> "Video Cache"
        "agent_retrieve" -> "Agent Retrieve"
        "emergency" -> "Emergency"
        "disabled" -> "Blocked"
        else -> mode
    }

    fun refresh(silent: Boolean = false) {
        val ck = cookie
        if (ck.isNullOrBlank()) return
        scope.launch {
            if (!silent) loading = true
            val res = withContext(Dispatchers.IO) { CloudApiClient.fetchCloudServicesState(serverUrl, ck) }
            val logsRes = withContext(Dispatchers.IO) { CloudApiClient.fetchFlowLogs(serverUrl, ck, 80) }
            if (res.isSuccess) {
                snapshot = res.getOrNull()
            } else if (!silent) {
                actionMsg = res.exceptionOrNull()?.message ?: "Failed to load cloud telemetry"
            }
            if (logsRes.isSuccess) {
                flowLogs = logsRes.getOrDefault(emptyList())
            }
            loading = false
        }
    }

    LaunchedEffect(cookie) {
        if (!cookie.isNullOrBlank()) refresh(silent = false)
    }

    LaunchedEffect(cookie, livePolling) {
        while (!cookie.isNullOrBlank() && livePolling) {
            kotlinx.coroutines.delay(5000)
            refresh(silent = true)
        }
    }

    if (!cookie.isNullOrBlank()) {
        managingProvider?.let { p ->
            AlertDialog(
                onDismissRequest = { managingProvider = null },
                title = { Text("Manage ${p.label}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Priority #${p.priority} · ${formatCloudBytes(p.remainingBytes)} free / ${formatCloudBytes(p.budgetBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("Behavior Role", style = MaterialTheme.typography.labelMedium, color = palette.text)
                        listOf("staging", "lru_cache", "agent_retrieve", "important_only", "disabled").forEach { m ->
                            val selected = p.mode == m
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        managingProvider = null
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.updateProviderControl(serverUrl, cookie, p.controlKey, mode = m)
                                            }
                                            actionMsg = if (r.isSuccess) "${p.label}: ${modeShort(m)}" else (r.exceptionOrNull()?.message ?: "Update failed")
                                            refresh(silent = true)
                                        }
                                    }
                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Spacer(Modifier.width(8.dp))
                                Text(modeLabel(m), style = MaterialTheme.typography.bodySmall, color = palette.text)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingProvider = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            CloudApiClient.updateProviderControl(serverUrl, cookie, p.controlKey, enabled = !p.enabled)
                                        }
                                        actionMsg = if (r.isSuccess) {
                                            if (p.enabled) "Paused ${p.label}" else "Resumed ${p.label}"
                                        } else (r.exceptionOrNull()?.message ?: "Toggle failed")
                                        refresh(silent = true)
                                    }
                                },
                            ) {
                                Text(if (p.enabled) "Pause" else "Resume")
                            }
                            if (p.configured) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        managingProvider = null
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.testProviderConnection(serverUrl, cookie, p.controlKey)
                                            }
                                            actionMsg = r.getOrElse { it.message ?: "Test failed" }
                                        }
                                    },
                                ) {
                                    Text("Test")
                                }
                            }
                        }
                        if (p.configured) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    managingProvider = null
                                    confirmPurgeProvider = p
                                },
                            ) {
                                Text("Delete All Data", color = palette.danger)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { managingProvider = null }) { Text("Done") }
                },
            )
        }

        managingDrive?.let { acc ->
            AlertDialog(
                onDismissRequest = { managingDrive = null },
                title = { Text(acc.label.ifBlank { acc.email }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${acc.email}\n${formatCloudBytes(acc.freeUsableBytes)} free / ${formatCloudBytes(acc.limitBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                        Text("Account Role", style = MaterialTheme.typography.labelMedium, color = palette.text)
                        listOf("drop", "lru_cache", "staging", "agent_retrieve", "important_only", "disabled").forEach { m ->
                            val selected = acc.mode == m
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        managingDrive = null
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.updateDriveAccount(serverUrl, cookie, acc.id, mode = m)
                                            }
                                            actionMsg = if (r.isSuccess) "Drive role: ${modeShort(m)}" else (r.exceptionOrNull()?.message ?: "Update failed")
                                            refresh(silent = true)
                                        }
                                    }
                                    .padding(vertical = 5.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Spacer(Modifier.width(8.dp))
                                Text(modeLabel(m), style = MaterialTheme.typography.bodySmall, color = palette.text)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingDrive = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { CloudApiClient.refreshDriveQuota(serverUrl, cookie, acc.id) }
                                        actionMsg = if (r.isSuccess) "Refreshed Drive quota" else (r.exceptionOrNull()?.message ?: "Quota failed")
                                        refresh(silent = true)
                                    }
                                },
                            ) {
                                Text("Quota")
                            }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingDrive = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { CloudApiClient.evictDriveLru(serverUrl, cookie, acc.id) }
                                        actionMsg = r.getOrElse { it.message ?: "Evict failed" }
                                        refresh(silent = true)
                                    }
                                },
                            ) {
                                Text("Evict LRU")
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingDrive = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            CloudApiClient.updateDriveAccount(serverUrl, cookie, acc.id, enabled = !acc.enabled)
                                        }
                                        actionMsg = if (r.isSuccess) (if (acc.enabled) "Paused Drive" else "Resumed Drive") else (r.exceptionOrNull()?.message ?: "Failed")
                                        refresh(silent = true)
                                    }
                                },
                            ) {
                                Text(if (acc.enabled) "Pause" else "Resume")
                            }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingDrive = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { CloudApiClient.disconnectDriveAccount(serverUrl, cookie, acc.id) }
                                        actionMsg = if (r.isSuccess) "Disconnected Drive account" else (r.exceptionOrNull()?.message ?: "Disconnect failed")
                                        refresh(silent = true)
                                    }
                                },
                            ) {
                                Text("Disconnect", color = palette.danger)
                            }
                        }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                managingDrive = null
                                confirmPurgeDrive = acc
                            },
                        ) {
                            Text("Delete All Data", color = palette.danger)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { managingDrive = null }) { Text("Close") }
                },
            )
        }
        confirmPurgeProvider?.let { p ->
            AlertDialog(
                onDismissRequest = { confirmPurgeProvider = null },
                title = { Text("Delete all data in ${p.label}?") },
                text = { Text("Removes all encrypted files, caches, and staging jobs stored inside ${p.label}. Phone originals remain safe.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmPurgeProvider = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { CloudApiClient.purgeProviderData(serverUrl, cookie, p.controlKey) }
                            actionMsg = r.getOrElse { it.message ?: "Delete failed" }
                            refresh(silent = true)
                        }
                    }) { Text("Delete All", color = palette.danger) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmPurgeProvider = null }) { Text("Cancel") }
                },
            )
        }
        confirmPurgeDrive?.let { acc ->
            AlertDialog(
                onDismissRequest = { confirmPurgeDrive = null },
                title = { Text("Delete all data in Drive?") },
                text = { Text("Deletes all Cloudora files saved inside ${acc.email}. Your phone originals remain safe.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmPurgeDrive = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { CloudApiClient.purgeDriveAccountData(serverUrl, cookie, acc.id) }
                            actionMsg = r.getOrElse { it.message ?: "Delete failed" }
                            refresh(silent = true)
                        }
                    }) { Text("Delete All", color = palette.danger) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmPurgeDrive = null }) { Text("Cancel") }
                },
            )
        }
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        // Compact status & controls strip (page title lives in LibrarySubPageHeader)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (snapshot != null) "Next: ${snapshot!!.nextOfflineProvider.ifBlank { "None" }} · ${snapshot!!.totalIndexedFiles} indexed"
                    else "Multi-cloud routing & Drive pool",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = CloudoraSpacing.xs),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = if (livePolling) "Live" else "Paused",
                        tone = if (livePolling) StatusTone.Ok else StatusTone.Warn,
                        showDot = livePolling,
                    )
                    IconButton(onClick = { livePolling = !livePolling }) {
                        Icon(
                            if (livePolling) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "Toggle Live",
                            tint = palette.text,
                        )
                    }
                    IconButton(onClick = { refresh(silent = false) }, enabled = !loading) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = palette.text)
                    }
                    if (!cookie.isNullOrBlank()) {
                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "More Actions", tint = palette.text)
                            }
                            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                DropdownMenuItem(
                                    text = { Text("Run Staging Cleanup") },
                                    onClick = {
                                        menuExpanded = false
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.runCloudCleanup(serverUrl, cookie, purgeFailed = false)
                                            }
                                            actionMsg = r.getOrElse { it.message ?: "Cleanup failed" }
                                            refresh(silent = true)
                                        }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Clear Failed Jobs") },
                                    onClick = {
                                        menuExpanded = false
                                        val prev = snapshot
                                        if (prev != null) {
                                            val failedSet = setOf("FAILED_PERMANENT", "FAILED_RETRYABLE", "WAITING_FOR_STORAGE", "UPLOADING_TO_STAGING", "EXPIRED")
                                            snapshot = prev.copy(jobs = prev.jobs.filterNot { it.status in failedSet })
                                        }
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.runCloudCleanup(serverUrl, cookie, purgeFailed = true)
                                            }
                                            if (r.isSuccess) {
                                                actionMsg = r.getOrNull()
                                                refresh(silent = true)
                                            } else {
                                                snapshot = prev
                                                actionMsg = r.exceptionOrNull()?.message ?: "Clear failed"
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (cookie.isNullOrBlank()) {
            item {
                CloudoraCard {
                    Text(
                        "Sign in on the Profile tab to manage Cloud Services.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                }
            }
            return@LazyColumn
        }

        actionMsg?.let { msg ->
            item {
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent, modifier = Modifier.weight(1f))
                        TextButton(onClick = { actionMsg = null }) { Text("OK") }
                    }
                }
            }
        }

        // Compact Primary Target Selector + Zero-Render Online Upload Toggle
        item {
            val activePrimary = snapshot?.primaryProvider ?: "tigris"
            val zeroRender = snapshot?.zeroRenderOnlineUploads ?: true
            CloudoraCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Primary Staging Target", style = MaterialTheme.typography.labelLarge, color = palette.text)
                    FilterChip(
                        selected = zeroRender,
                        onClick = {
                            val prev = snapshot
                            val next = !zeroRender
                            if (prev != null) snapshot = prev.copy(zeroRenderOnlineUploads = next)
                            scope.launch {
                                val r = withContext(Dispatchers.IO) {
                                    CloudApiClient.setZeroRenderOnlineUploads(serverUrl, cookie, next)
                                }
                                if (r.isSuccess) {
                                    actionMsg = if (next) "Online uploads: 0-Render Cloud Direct" else "Online uploads: Render WS Relay"
                                    refresh(silent = true)
                                } else {
                                    snapshot = prev
                                    actionMsg = r.exceptionOrNull()?.message ?: "Update failed"
                                }
                            }
                        },
                        label = { Text(if (zeroRender) "0-Render: ON" else "0-Render: OFF", maxLines = 1) },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val hasGDrive = (snapshot?.gdrive?.activeAccountCount ?: 0) > 0
                    val targets = listOf(
                        Triple("gdrive", "GDrive", hasGDrive),
                        Triple("tigris", "Tigris", snapshot?.providers?.firstOrNull { it.key == "tigris" }?.configured == true),
                        Triple("dbbyte", "DBByte", snapshot?.providers?.firstOrNull { it.key == "dbbyte" }?.configured == true),
                        Triple("filebase", "Filebase", snapshot?.providers?.firstOrNull { it.key == "filebase" }?.configured == true),
                    )
                    targets.forEach { (key, label, isEnabled) ->
                        FilterChip(
                            selected = activePrimary == key,
                            enabled = isEnabled || activePrimary == key,
                            onClick = {
                                val prev = snapshot
                                if (prev != null) {
                                    snapshot = prev.copy(primaryProvider = key, nextOfflineProvider = key)
                                }
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        CloudApiClient.switchPrimaryCloudProvider(serverUrl, cookie, key)
                                    }
                                    if (r.isSuccess) {
                                        actionMsg = "Primary set to $label"
                                        refresh(silent = true)
                                    } else {
                                        snapshot = prev
                                        actionMsg = r.exceptionOrNull()?.message ?: "Switch failed"
                                    }
                                }
                            },
                            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Clean 3-Tab Strip
        item {
            val gdCount = snapshot?.gdrive?.accountCount ?: 0
            val actCount = (snapshot?.jobs?.size ?: 0) + (snapshot?.fbItems?.size ?: 0)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    label = { Text("Clouds") },
                )
                FilterChip(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    label = { Text("Drive ($gdCount)") },
                )
                FilterChip(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    label = { Text("Activity ($actCount)") },
                )
            }
        }

        if (activeTab == 0) {
            // Google Drive Pool Summary Card
            item {
                val gd = snapshot?.gdrive
                val gdUsed = (gd?.totalPinnedBytes ?: 0L) + (gd?.totalLruBytes ?: 0L)
                val gdRatio = if ((gd?.totalLimitBytes ?: 0L) > 0L) {
                    (gdUsed.toFloat() / gd!!.totalLimitBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Google Drive Pool", style = MaterialTheme.typography.titleSmall, color = palette.text)
                            Text(
                                "${gd?.activeAccountCount ?: 0}/${gd?.accountCount ?: 0} active · ${formatCloudBytes(gd?.totalFreeBytes ?: 0L)} free",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StatusPill(
                                text = if ((gd?.activeAccountCount ?: 0) > 0) {
                                    if (snapshot?.primaryProvider == "gdrive") "Primary" else "Active"
                                } else "Unlinked",
                                tone = if ((gd?.activeAccountCount ?: 0) > 0) StatusTone.Ok else StatusTone.Warn,
                            )
                            TextButton(onClick = { activeTab = 1 }) { Text("Accounts") }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { gdRatio },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = if (gdRatio > 0.85f) palette.danger else palette.accent,
                        trackColor = palette.border,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Pinned Important: ${formatCloudBytes(gd?.totalPinnedBytes ?: 0L)} · Auto-LRU: ${formatCloudBytes(gd?.totalLruBytes ?: 0L)}",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = palette.muted,
                    )
                }
            }

            // Full-width Clean Cards for S3 Clouds
            val providers = snapshot?.providers.orEmpty()
            items(providers, key = { it.key }) { p ->
                val ratio = if (p.budgetBytes > 0L) (p.activeBytes.toFloat() / p.budgetBytes.toFloat()).coerceIn(0f, 1f) else 0f
                val isTarget = snapshot?.nextOfflineProvider == p.key
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(p.label, style = MaterialTheme.typography.titleSmall, color = palette.text)
                                StatusPill(
                                    text = if (!p.enabled) "Paused" else if (!p.configured) "Off" else if (isTarget) "Active" else "Ready",
                                    tone = if (!p.configured || !p.enabled) StatusTone.Danger else if (isTarget) StatusTone.Accent else StatusTone.Ok,
                                )
                            }
                            Text(
                                "${formatCloudBytes(p.remainingBytes)} left of ${formatCloudBytes(p.budgetBytes)} · ${modeShort(p.mode)}",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        TextButton(onClick = { managingProvider = p }) { Text("Manage") }
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = if (ratio > 0.85f) palette.danger else palette.accent,
                        trackColor = palette.border,
                    )
                    Spacer(Modifier.height(4.dp))
                    val reqText = if (p.classALimit > 0L) {
                        "Used ${formatCloudBytes(p.activeBytes)} · A: ${p.classARequests}/${p.classALimit} · B: ${p.classBRequests}"
                    } else if (p.key == "filebase") {
                        "Used ${formatCloudBytes(p.activeBytes)} · ${p.cachedObjects} cached · ${p.activeJobs} active job(s)"
                    } else {
                        "Used ${formatCloudBytes(p.activeBytes)} · Priority #${p.priority}"
                    }
                    Text(reqText, style = MaterialTheme.typography.labelSmall.merge(TabularStyle), color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else if (activeTab == 1) {
            item {
                CloudoraButton(
                    text = "Add Google Drive Account",
                    variant = ButtonVariant.Primary,
                    height = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { CloudApiClient.fetchGoogleDriveAuthUrl(serverUrl, cookie) }
                            if (r.isSuccess && !r.getOrNull().isNullOrBlank()) {
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.getOrThrow())))
                                }.onFailure { actionMsg = it.message ?: "Cannot open browser" }
                            } else {
                                actionMsg = r.exceptionOrNull()?.message ?: "Set Google OAuth Client ID/Secret in Web Dashboard first"
                            }
                        }
                    },
                )
            }
            val accounts = snapshot?.gdrive?.accounts.orEmpty()
            if (accounts.isEmpty()) {
                item {
                    CloudoraCard {
                        Text(
                            "No Google Drive accounts connected yet. Tap Add Google Drive Account above to sign in with any Google account (15 GB free, no card).",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            } else {
                items(accounts, key = { it.id }) { acc ->
                    val accUsed = acc.pinnedBytes + acc.lruBytes
                    val accRatio = if (acc.limitBytes > 0L) (accUsed.toFloat() / acc.limitBytes.toFloat()).coerceIn(0f, 1f) else 0f
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        acc.label.ifBlank { acc.email },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = palette.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    StatusPill(
                                        text = if (!acc.enabled) "Paused" else acc.status,
                                        tone = if (acc.enabled && acc.status == "connected") StatusTone.Ok else StatusTone.Warn,
                                    )
                                }
                                Text(
                                    "${acc.email} · ${modeShort(acc.mode)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { managingDrive = acc }) { Text("Manage") }
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { accRatio },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                            color = if (accRatio > 0.85f) palette.danger else palette.accent,
                            trackColor = palette.border,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${formatCloudBytes(acc.freeUsableBytes)} free / ${formatCloudBytes(acc.limitBytes)} · Pinned ${acc.pinnedCount} · LRU ${acc.lruCount}",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            color = palette.muted,
                        )
                    }
                }
            }
        } else {
            val jobs = snapshot?.jobs.orEmpty()
            item {
                Text("Recent Staging Jobs (${jobs.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
            }
            if (jobs.isEmpty()) {
                item {
                    CloudoraCard {
                        Text("No cloud staging jobs yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
            } else {
                items(jobs.take(20), key = { it.id }) { job ->
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    job.provider.ifBlank { "direct" }.uppercase(),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.text,
                                )
                                Text(
                                    formatCloudBytes(job.encryptedSize),
                                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                    color = palette.muted,
                                )
                            }
                            StatusPill(
                                text = job.status,
                                tone = when (job.status) {
                                    "DELIVERED", "COMPLETED" -> StatusTone.Ok
                                    "FAILED_PERMANENT" -> StatusTone.Danger
                                    "FAILED_RETRYABLE", "WAITING_FOR_STORAGE" -> StatusTone.Warn
                                    else -> StatusTone.Accent
                                },
                            )
                        }
                        if (job.lastError.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(job.lastError, style = MaterialTheme.typography.bodySmall, color = palette.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            val fbItems = snapshot?.fbItems.orEmpty()
            item {
                Spacer(Modifier.height(4.dp))
                Text("Filebase LRU & Pinned (${fbItems.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
            }
            val pendingItems = fbItems.filter { it.objectKey.isBlank() }
            if (pendingItems.isNotEmpty()) {
                item {
                    CloudoraButton(
                        text = if (syncingId == "ALL") "Syncing..." else "Sync All Pending (${pendingItems.size})",
                        variant = ButtonVariant.Secondary,
                        height = 38.dp,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (syncingId != null) return@CloudoraButton
                            syncingId = "ALL"
                            scope.launch {
                                var synced = 0
                                for (it in pendingItems) {
                                    val ok = withContext(Dispatchers.IO) {
                                        CloudApiClient.syncFilebasePinItem(serverUrl, cookie, it).getOrDefault(false)
                                    }
                                    if (ok) synced++
                                }
                                syncingId = null
                                actionMsg = if (synced > 0) "Synced $synced of ${pendingItems.size} to Filebase" else "Agent offline & not staged yet"
                                refresh(silent = true)
                            }
                        },
                    )
                }
            }
            if (fbItems.isEmpty()) {
                item {
                    CloudoraCard {
                        Text("No files cached in Filebase yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
            } else {
                items(fbItems, key = { it.id }) { item ->
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.name, style = MaterialTheme.typography.labelLarge, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${formatCloudBytes(item.size)} · ${if (item.objectKey.isNotBlank()) "Verified" else "Pending"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.objectKey.isNotBlank()) palette.ok else palette.warn,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (item.objectKey.isBlank()) {
                                    TextButton(
                                        enabled = syncingId == null,
                                        onClick = {
                                            syncingId = item.id
                                            scope.launch {
                                                val r = withContext(Dispatchers.IO) {
                                                    CloudApiClient.syncFilebasePinItem(serverUrl, cookie, item)
                                                }
                                                syncingId = null
                                                actionMsg = if (r.getOrDefault(false)) "Synced ${item.name} to Filebase" else (r.exceptionOrNull()?.message ?: "Not reachable yet")
                                                refresh(silent = true)
                                            }
                                        },
                                    ) {
                                        Text(if (syncingId == item.id) "..." else "Sync")
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        val prev = snapshot
                                        if (prev != null) {
                                            snapshot = prev.copy(fbItems = prev.fbItems.filterNot { it.id == item.id })
                                        }
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.evictFilebaseItem(serverUrl, cookie, item.deviceId, item.volumeKey, item.fileId)
                                            }
                                            if (r.isSuccess) {
                                                actionMsg = "Removed ${item.name} from Filebase"
                                                refresh(silent = true)
                                            } else {
                                                snapshot = prev
                                                actionMsg = r.exceptionOrNull()?.message ?: "Evict failed"
                                            }
                                        }
                                    },
                                ) {
                                    Text(if (item.objectKey.isNotBlank()) "Evict" else "Unpin", color = palette.danger)
                                }
                            }
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Two-Way Data Flow Logs (${flowLogs.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
                    TextButton(
                        enabled = flowLogs.isNotEmpty(),
                        onClick = {
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { CloudApiClient.clearFlowLogs(serverUrl, cookie) }
                                if (r.isSuccess) {
                                    flowLogs = emptyList()
                                    actionMsg = "Cleared flow logs"
                                } else {
                                    actionMsg = r.exceptionOrNull()?.message ?: "Clear failed"
                                }
                            }
                        },
                    ) {
                        Text("Clear Logs", color = palette.danger)
                    }
                }
            }
            if (flowLogs.isEmpty()) {
                item {
                    CloudoraCard {
                        Text(
                            "No flow events yet. Uploads and photo/video retrievals show here with exact cloud account & direction.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            } else {
                items(flowLogs, key = { "flow_${it.id}" }) { log ->
                    val dirLabel = when (log.direction) {
                        "agent_to_cloud" -> "Agent → Cloud"
                        "cloud_to_client" -> "Cloud → Client"
                        "cloud_to_agent" -> "Cloud → Agent"
                        "client_to_cloud" -> "Client → Cloud"
                        "agent_to_client_ws" -> "Agent → WS Relay"
                        else -> log.direction
                    }
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "$dirLabel · ${log.accountLabel.ifBlank { log.provider }}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${modeShort(log.role)} · ${if (log.sizeBytes > 0L) formatCloudBytes(log.sizeBytes) else "—"} · ${log.detail}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            StatusPill(
                                text = log.status.uppercase(),
                                tone = if (log.status == "ok") StatusTone.Ok else StatusTone.Danger,
                            )
                        }
                    }
                }
            }
        }
    }
}
