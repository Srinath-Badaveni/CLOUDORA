package com.presentplus.app.feature.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme

@Composable
fun DeviceScreen(
    onNavigateBack: () -> Unit
) {
    val colors = PresentTheme.colors
    val context = LocalContext.current

    val memInfo = remember {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }

    val batteryIntent = remember {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }
    val batteryLevel = batteryIntent?.let {
        val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) (level * 100) / scale else -1
    } ?: -1
    val batteryTempC = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    val isCharging = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.let {
        it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
    } ?: false

    val storage = remember { StatFs(Environment.getDataDirectory().path) }
    val displayMetrics = context.resources.displayMetrics

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Device Information", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                PresentSectionHeader(title = "Hardware & OS")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                PresentCard {
                    InfoRow("Device", "${Build.MANUFACTURER} ${Build.MODEL}")
                    InfoRow("Android Version", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    InfoRow("Architecture", Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
                    InfoRow("Display", "${displayMetrics.widthPixels} × ${displayMetrics.heightPixels} px (${displayMetrics.densityDpi} dpi)")
                }
            }

            item {
                PresentSectionHeader(title = "Memory (RAM)")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                val usedRam = (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L)
                val ramProgress = if (memInfo.totalMem > 0) usedRam.toFloat() / memInfo.totalMem.toFloat() else 0f
                PresentCard {
                    InfoRow("Used RAM", Formatters.formatBytes(usedRam))
                    InfoRow("Available RAM", Formatters.formatBytes(memInfo.availMem))
                    InfoRow("Total RAM", Formatters.formatBytes(memInfo.totalMem))
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    PresentProgressBar(progress = ramProgress)
                }
            }

            item {
                PresentSectionHeader(title = "Battery")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                PresentCard {
                    InfoRow("Level", if (batteryLevel >= 0) "$batteryLevel%" else "Unknown")
                    InfoRow("Status", if (isCharging) "Charging" else "Discharging")
                    InfoRow("Temperature", "${"%.1f".format(batteryTempC)} °C")
                }
            }

            item {
                PresentSectionHeader(title = "Internal Storage")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                val total = storage.totalBytes
                val avail = storage.availableBytes
                PresentCard {
                    InfoRow("Used", Formatters.formatBytes(total - avail))
                    InfoRow("Available", Formatters.formatBytes(avail))
                    InfoRow("Total", Formatters.formatBytes(total))
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    val colors = PresentTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = PresentSpacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.secondaryText)
        Text(value, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
    }
}
