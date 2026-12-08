package com.cloudora.client.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.YearlyHighlightsDto
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraChip
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.Calendar

private val SHORT_MONTHS = listOf("J", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")

@Composable
fun YearlyHighlightsScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    val currentYear = remember { Calendar.getInstance().get(Calendar.YEAR) }
    var selectedYear by remember { mutableIntStateOf(currentYear) }
    var data by remember { mutableStateOf<YearlyHighlightsDto?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(serverUrl, cookie, selectedYear) {
        if (cookie.isNotBlank()) {
            loading = true
            val res = withContext(Dispatchers.IO) { PhotosApi.getYearlyHighlights(serverUrl, cookie, selectedYear) }
            res.onSuccess { data = it }
            loading = false
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(vertical = CloudoraSpacing.md),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = data?.title ?: "$selectedYear — Your Year in Cloudora",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                    )
                    if (data?.isIncompleteYear == true) {
                        Text("Year in progress · real database counts", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
                IconButton(onClick = {
                    val d = data ?: return@IconButton
                    val summary = "${d.title}\nPhotos: ${d.totalPhotos} · Videos: ${d.totalVideos} · Active Days: ${d.uniqueDays}"
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, summary)
                    }
                    context.startActivity(Intent.createChooser(sendIntent, "Share Yearly Recap"))
                }) {
                    Icon(Icons.Rounded.Share, contentDescription = "Share recap", tint = palette.text)
                }
            }
        }

        val years = data?.availableYears?.ifEmpty { listOf(currentYear) } ?: listOf(currentYear)
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(years) { y ->
                    CloudoraChip(label = "$y", selected = y == selectedYear, onClick = { selectedYear = y })
                }
            }
        }

        if (loading) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
        } else if (data == null || data!!.totalItems == 0) {
            item {
                EmptyState(
                    icon = Icons.Rounded.AutoAwesome,
                    title = "No media in $selectedYear",
                    description = "Upload or back up photos and videos from $selectedYear to view your recap.",
                )
            }
        } else {
            val d = data!!
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                    CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Photos", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Text("${d.totalPhotos}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = palette.text)
                    }
                    CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Videos", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Text("${d.totalVideos}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = palette.text)
                    }
                    CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Active Days", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Text("${d.uniqueDays}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = palette.text)
                    }
                }
            }

            if (!d.mostActiveMonthLabel.isNullOrBlank()) {
                item {
                    CloudoraCard(contentPadding = PaddingValues(12.dp)) {
                        Text("Most active month: ${d.mostActiveMonthLabel} (${d.mostActiveMonthCount})", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = palette.text)
                        if (!d.mostActiveDayDate.isNullOrBlank()) {
                            Text("Peak day: ${d.mostActiveDayDate} (${d.mostActiveDayCount} items)", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                    }
                }
            }

            item {
                val maxM = d.monthlyDistribution.maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
                CloudoraCard(contentPadding = PaddingValues(14.dp)) {
                    Text("Monthly Activity", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().height(96.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        d.monthlyDistribution.forEachIndexed { idx, b ->
                            val frac = (b.total.toFloat() / maxM.toFloat()).coerceIn(0.06f, 1f)
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                                Box(
                                    modifier = Modifier
                                        .width(12.dp)
                                        .fillMaxHeight(frac * 0.78f)
                                        .background(
                                            if (b.total > 0) palette.accent else palette.surface3,
                                            RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp),
                                        ),
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(SHORT_MONTHS.getOrElse(idx) { "" }, style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                        }
                    }
                }
            }

            if (d.highlightItems.isNotEmpty()) {
                item {
                    Text("Top Highlights", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
                }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(d.highlightItems, key = { "hl:${it.entryId}" }) { item ->
                            val dev = item.deviceId.ifBlank { deviceId }
                            val u = "${serverUrl.trim().trimEnd('/')}/api/files/thumbnail?deviceId=${URLEncoder.encode(dev, "UTF-8")}&volumeKey=${URLEncoder.encode(item.volumeKey, "UTF-8")}&entryId=${URLEncoder.encode(item.entryId, "UTF-8")}"
                            Box(
                                modifier = Modifier.size(116.dp).background(palette.surface2).clickable { onOpenViewer(item, d.highlightItems) },
                            ) {
                                AsyncImage(model = u, imageLoader = imageLoader, contentDescription = item.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }
}
