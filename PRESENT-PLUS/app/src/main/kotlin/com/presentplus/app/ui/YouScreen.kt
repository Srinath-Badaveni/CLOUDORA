package com.presentplus.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.BuildConfig
import com.presentplus.app.core.datastore.AppPreferences
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.repository.BackupRepository
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class YouViewModel @Inject constructor(
    private val prefsDataSource: PresentPreferencesDataSource,
    private val backupRepository: BackupRepository,
    private val wellbeingRepository: WellbeingRepository
) : ViewModel() {

    val preferences: StateFlow<AppPreferences> = prefsDataSource.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppPreferences())

    fun hasUsageAccess(): Boolean = wellbeingRepository.hasUsageStatsPermission()

    fun setThemeMode(mode: String) {
        viewModelScope.launch { prefsDataSource.setThemeMode(mode) }
    }

    fun setDisplayName(name: String) {
        viewModelScope.launch { prefsDataSource.setDisplayName(name) }
    }

    fun setBatteryOptimization(enabled: Boolean) {
        viewModelScope.launch { prefsDataSource.setBatteryOptimization(enabled) }
    }

    fun setBiometricLock(enabled: Boolean) {
        viewModelScope.launch { prefsDataSource.setBiometricLock(enabled) }
    }

    suspend fun exportJson(): String = backupRepository.exportJsonBackup()
    suspend fun exportEncrypted(passphrase: String): String = backupRepository.exportEncryptedBackup(passphrase)
    suspend fun importJson(content: String): Result<Int> = backupRepository.importJsonBackup(content)
    suspend fun importEncrypted(content: String, passphrase: String): Result<Int> =
        backupRepository.importEncryptedBackup(content, passphrase)

    fun wipeAllData() {
        viewModelScope.launch { backupRepository.wipeAllLocalData() }
    }
}

@Composable
fun YouScreen(
    onNavigateToRoute: (String) -> Unit,
    viewModel: YouViewModel = hiltViewModel()
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showNameDialog by remember { mutableStateOf(false) }
    var nameInput by remember(prefs.displayName) { mutableStateOf(prefs.displayName) }
    var showWipeDialog by remember { mutableStateOf(false) }
    var showPassphraseDialog by remember { mutableStateOf<String?>(null) } // "EXPORT" or "IMPORT"
    var passphrase by remember { mutableStateOf("") }
    var pendingImportContent by remember { mutableStateOf("") }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val json = viewModel.exportJson()
                context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                Toast.makeText(context, "JSON backup saved", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val exportEncLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri != null && passphrase.isNotBlank()) {
            scope.launch {
                val enc = viewModel.exportEncrypted(passphrase)
                context.contentResolver.openOutputStream(uri)?.use { it.write(enc.toByteArray()) }
                passphrase = ""
                Toast.makeText(context, "Encrypted backup saved", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText().orEmpty()
                if (text.trimStart().startsWith("{")) {
                    val result = viewModel.importJson(text)
                    Toast.makeText(
                        context,
                        result.fold(
                            onSuccess = { "Restored $it items" },
                            onFailure = { "Restore failed: ${it.message}" }
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    pendingImportContent = text
                    showPassphraseDialog = "IMPORT"
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
        contentPadding = PaddingValues(PresentSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
    ) {
        item {
            Text("You", style = MaterialTheme.typography.headlineMedium, color = colors.primaryText)
            Text("100% offline • Zero cloud • Your data stays on this device", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
        }

        item {
            PresentSectionHeader(title = "Appearance & Profile")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard(onClick = { showNameDialog = true }) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Display Name", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                    Text(prefs.displayName, style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                }
            }
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                Text("Theme Mode", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.xs)) {
                    listOf("SYSTEM" to "System", "LIGHT" to "Light", "DARK" to "Dark", "AMOLED" to "AMOLED").forEach { (mode, label) ->
                        FilterChip(
                            selected = prefs.themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }

        item {
            PresentSectionHeader(title = "Battery & Permissions")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Battery Optimization Mode", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                        Text("Event-driven sync, zero polling", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                    }
                    Switch(
                        checked = prefs.batteryOptimizationEnabled,
                        onCheckedChange = { viewModel.setBatteryOptimization(it) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard(onClick = {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Usage Access Permission", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                    PresentStatusBadge(
                        text = if (viewModel.hasUsageAccess()) "Granted" else "Not Granted",
                        color = if (viewModel.hasUsageAccess()) colors.success else colors.warning
                    )
                }
            }
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard(onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                context.startActivity(intent)
            }) {
                Text("App Permissions & Battery Settings", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                Text("Manage Samsung One UI battery & notification permissions", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
            }
        }

        item {
            PresentSectionHeader(title = "Privacy & Security")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard(onClick = { onNavigateToRoute("vault") }) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.primary)
                        Text("  Open Encrypted Vault", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                    }
                    androidx.compose.material3.Icon(Icons.Rounded.Security, contentDescription = null, tint = colors.secondaryText)
                }
            }
        }

        item {
            PresentSectionHeader(title = "Backup & Restore (SAF)")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                PresentPrimaryButton(
                    text = "Export JSON Backup",
                    icon = Icons.Rounded.Backup,
                    onClick = { exportJsonLauncher.launch("present_plus_backup.json") },
                    modifier = Modifier.fillMaxWidth()
                )
                PresentSecondaryButton(
                    text = "Export Encrypted Backup (AES-256)",
                    icon = Icons.Rounded.Lock,
                    onClick = { showPassphraseDialog = "EXPORT" },
                    modifier = Modifier.fillMaxWidth()
                )
                PresentSecondaryButton(
                    text = "Restore from Backup File",
                    icon = Icons.Rounded.Restore,
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth()
                )
                PresentSecondaryButton(
                    text = "Delete All Local Data",
                    icon = Icons.Rounded.DeleteForever,
                    onClick = { showWipeDialog = true },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        item {
            PresentSectionHeader(title = "About PRESENT+")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                Text("PRESENT+ — Make Every Day Count.", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                Text("Version ${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) • Offline-First Architecture", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                Text("No accounts, no ads, no analytics SDKs, no cloud.", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                PresentSecondaryButton(
                    text = "Update Center & Version History",
                    onClick = { onNavigateToRoute("updates") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(PresentSpacing.xxl))
        }
    }

    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text("Display Name") },
            text = {
                OutlinedTextField(value = nameInput, onValueChange = { nameInput = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    if (nameInput.isNotBlank()) viewModel.setDisplayName(nameInput.trim())
                    showNameDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showNameDialog = false }) { Text("Cancel") } }
        )
    }

    if (showWipeDialog) {
        AlertDialog(
            onDismissRequest = { showWipeDialog = false },
            title = { Text("Delete All Local Data?") },
            text = { Text("This permanently deletes all local tasks, habits, notes, finance records, and vault items. Export a backup first if needed.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.wipeAllData()
                    showWipeDialog = false
                    Toast.makeText(context, "All local data wiped", Toast.LENGTH_SHORT).show()
                }) { Text("Delete Everything", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { showWipeDialog = false }) { Text("Cancel") } }
        )
    }

    showPassphraseDialog?.let { mode ->
        AlertDialog(
            onDismissRequest = { showPassphraseDialog = null },
            title = { Text(if (mode == "EXPORT") "Encrypt Backup" else "Decrypt Backup") },
            text = {
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Backup passphrase") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    enabled = passphrase.length >= 4,
                    onClick = {
                        if (mode == "EXPORT") {
                            showPassphraseDialog = null
                            exportEncLauncher.launch("present_plus_backup.enc")
                        } else {
                            val pass = passphrase
                            passphrase = ""
                            showPassphraseDialog = null
                            scope.launch {
                                val res = viewModel.importEncrypted(pendingImportContent, pass)
                                Toast.makeText(
                                    context,
                                    res.fold(
                                        onSuccess = { "Restored $it items" },
                                        onFailure = { "Wrong passphrase or invalid file" }
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { showPassphraseDialog = null }) { Text("Cancel") } }
        )
    }
}
