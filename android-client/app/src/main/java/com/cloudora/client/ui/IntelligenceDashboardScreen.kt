package com.cloudora.client.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.intelligence.*
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun IntelligenceDashboardScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    onNavigateRoute: (String) -> Unit,
    onSearchQuery: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }
    val bottomInset = rememberCloudoraBottomBarInset()

    var dash by remember { mutableStateOf<IntelligenceDashboardDto?>(null) }
    var loading by remember { mutableStateOf(true) }
    var scanningTrips by remember { mutableStateOf(false) }
    var searchInput by remember { mutableStateOf("") }
    var actFilter by remember { mutableStateOf("all") }
    var activeTripGallery by remember { mutableStateOf<Pair<DetectedTripDto, List<RemoteEntryDto>>?>(null) }

    fun reload() {
        scope.launch {
            loading = true
            IntelligenceApi.getDashboard(serverUrl, cookie).onSuccess { dash = it }
            loading = false
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank()) reload()
    }

    val d = dash
    if (activeTripGallery != null) {
        val (trip, items) = activeTripGallery!!
        Column(modifier = modifier.fillMaxSize().padding(CloudoraSpacing.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { activeTripGallery = null }) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Back to Intelligence")
                }
                StatusPill(text = "${items.size} items", tone = StatusTone.Ok)
            }
            Text(trip.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
            Text("${trip.startDate.take(10)} -> ${trip.endDate.take(10)}", style = MaterialTheme.typography.bodySmall, color = palette.muted)
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                contentPadding = PaddingValues(bottom = bottomInset),
                verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                items(items.chunked(3)) { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                        rowItems.forEach { item ->
                            Box(
                                modifier = Modifier.weight(1f).aspectRatio(1f).clickable { onOpenViewer(item, items) }
                            ) {
                                CloudoraMediaThumbnail(
                                    item = item,
                                    serverUrl = serverUrl,
                                    defaultDeviceId = deviceId,
                                    imageLoader = imageLoader,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.sm, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Personal Intelligence", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = palette.text)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IconButton(onClick = { reload() }) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = palette.text) }
                    IconButton(onClick = onOpenSettings) { Icon(Icons.Rounded.Tune, contentDescription = "Settings", tint = palette.text) }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SearchField(
                    value = searchInput,
                    onValueChange = { searchInput = it },
                    placeholder = "Ask: \"photos from last trip\", \"largest videos\"…",
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        if (searchInput.isNotBlank()) onSearchQuery(searchInput.trim())
                    }),
                )
                if (searchInput.isNotBlank()) {
                    TextButton(onClick = { onSearchQuery(searchInput.trim()) }) { Text("Go") }
                }
            }
        }

        if (loading && d == null) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
            return@LazyColumn
        }

        if (d?.disabled == true) {
            item {
                EmptyState(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "Intelligence is paused",
                    description = "Core storage and backups remain active. Re-enable anytime in Intelligence Settings.",
                    action = { CloudoraButton("Open Settings", onClick = onOpenSettings) },
                )
            }
            return@LazyColumn
        }

        d?.briefing?.let { briefing ->
            item {
                CloudoraCard(elevated = true) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.WbSunny, contentDescription = null, tint = palette.accent)
                        Column {
                            Text(briefing.headline, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                            Text("${briefing.dateKey} (${briefing.timezone})", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    briefing.bullets.forEach { bullet ->
                        Text("• $bullet", style = MaterialTheme.typography.bodySmall, color = palette.text)
                        Spacer(Modifier.height(3.dp))
                    }
                    if (briefing.suggestionText.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Tip: ${briefing.suggestionText}", style = MaterialTheme.typography.labelSmall, color = palette.muted, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onNavigateRoute(briefing.suggestionRoute) }) { Text("Open") }
                        }
                    }
                }
            }
        }

        if (!d?.notifications.isNullOrEmpty()) {
            item {
                Text("Important Alerts", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
            }
            items(d!!.notifications, key = { it.id }) { notif ->
                CloudoraCard {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(
                            text = notif.priority,
                            tone = when (notif.priority) {
                                "CRITICAL" -> StatusTone.Danger
                                "IMPORTANT" -> StatusTone.Warn
                                else -> StatusTone.Muted
                            },
                        )
                        TextButton(onClick = {
                            scope.launch(Dispatchers.IO) {
                                IntelligenceApi.interactNotification(serverUrl, cookie, notif.id, "dismiss")
                                withContext(Dispatchers.Main) { reload() }
                            }
                        }) { Text("Dismiss") }
                    }
                    Text(notif.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                    Text(notif.body, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = { onNavigateRoute(notif.actionRoute) }) { Text(notif.actionLabel) }
                }
            }
        }

        d?.guardian?.let { g ->
            item {
                CloudoraCard {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Storage Guardian", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                        StatusPill(
                            text = g.overallHealth,
                            tone = when (g.overallHealth) {
                                "critical" -> StatusTone.Danger
                                "warning" -> StatusTone.Warn
                                else -> StatusTone.Ok
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Online devices: ${g.onlineDevices}/${g.totalDevices} · Pending: ${g.pendingCount} · Failed: ${g.failedCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(6.dp))
                    g.providers.filter { it.configured }.forEach { p ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(p.label, style = MaterialTheme.typography.bodySmall, color = palette.text)
                            Text(
                                "${p.health} (${p.utilizationPct}%)",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (p.health == "critical" || p.health == "reauth_required") palette.danger else palette.muted,
                            )
                        }
                    }
                    g.recommendations.forEach { rec ->
                        Spacer(Modifier.height(6.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${rec.title}: ${rec.detail}", style = MaterialTheme.typography.labelSmall, color = palette.text, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onNavigateRoute(rec.actionRoute) }) { Text("Fix") }
                        }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Detected Trips", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                TextButton(
                    enabled = !scanningTrips,
                    onClick = {
                        scope.launch {
                            scanningTrips = true
                            val tl = withContext(Dispatchers.IO) { PhotosApi.getTimeline(serverUrl, cookie, limit = 500) }
                            val items = tl.getOrNull()?.items.orEmpty()
                            val payload = withContext(Dispatchers.Default) {
                                LocalTripDetector.detectAndBuildSyncPayload(items, useLocation = d?.prefs?.locationGroupingEnabled == true)
                            }
                            if (payload.length() > 0) {
                                withContext(Dispatchers.IO) { IntelligenceApi.syncTrips(serverUrl, cookie, payload) }
                            }
                            scanningTrips = false
                            reload()
                        }
                    },
                ) { Text(if (scanningTrips) "Scanning…" else "Scan Trips") }
            }
        }

        if (d?.trips.isNullOrEmpty()) {
            item {
                CloudoraCard {
                    Text("No multi-day trips clustered yet. Tap Scan Trips while vault is unlocked.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
            }
        } else {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                    items(d!!.trips.filter { it.status != "dismissed" }, key = { it.id }) { trip ->
                        CloudoraCard(
                            modifier = Modifier.width(210.dp).clickable {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) { IntelligenceApi.getTripItems(serverUrl, cookie, trip.id) }
                                    res.onSuccess { activeTripGallery = it }
                                }
                            },
                        ) {
                            Text(trip.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                            Spacer(Modifier.height(4.dp))
                            Text("${trip.startDate.take(10)} -> ${trip.endDate.take(10)}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            Text("${trip.photoCount} photos · ${trip.videoCount} videos", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                        }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Recent Activity (${d?.total7dActivity ?: 0} in 7d)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(listOf("all", "upload", "backup", "search", "memory")) { f ->
                        CloudoraChip(f, selected = actFilter == f, onClick = { actFilter = f })
                    }
                }
            }
        }

        val visibleAct = (d?.recentActivity ?: emptyList()).filter { actFilter == "all" || it.category == actFilter }
        if (visibleAct.isEmpty()) {
            item {
                CloudoraCard {
                    Text("No recent activity matching filter.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
            }
        } else {
            items(visibleAct.take(15), key = { it.id }) { ev ->
                CloudoraCard(contentPadding = PaddingValues(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${ev.category} · ${ev.action}", style = MaterialTheme.typography.bodySmall, color = palette.text)
                        Text(ev.status, style = MaterialTheme.typography.labelSmall, color = if (ev.status == "failed") palette.danger else palette.muted)
                    }
                    Text(ev.occurredAt.take(19).replace("T", " "), style = MaterialTheme.typography.labelSmall, color = palette.muted)
                }
            }
        }
    }
}
