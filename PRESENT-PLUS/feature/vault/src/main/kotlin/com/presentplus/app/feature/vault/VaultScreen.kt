package com.presentplus.app.feature.vault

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.core.security.BiometricHelper
import com.presentplus.app.core.security.CryptoManager
import com.presentplus.app.domain.model.VaultItem
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class VaultUiState(
    val hasPinConfigured: Boolean = false,
    val biometricEnabled: Boolean = false,
    val isUnlocked: Boolean = false,
    val items: List<VaultItem> = emptyList(),
    val error: String? = null
)

@HiltViewModel
class VaultViewModel @Inject constructor(
    private val lifeRepository: LifeAndSystemRepository,
    private val prefsDataSource: PresentPreferencesDataSource,
    private val cryptoManager: CryptoManager,
    val biometricHelper: BiometricHelper
) : ViewModel() {

    private val isUnlocked = MutableStateFlow(false)
    private val errorMessage = MutableStateFlow<String?>(null)

    val uiState: StateFlow<VaultUiState> = combine(
        prefsDataSource.preferences,
        lifeRepository.observeVaultItems(),
        isUnlocked,
        errorMessage
    ) { prefs, items, unlocked, err ->
        VaultUiState(
            hasPinConfigured = prefs.vaultPinHash.isNotBlank(),
            biometricEnabled = prefs.biometricLockEnabled,
            isUnlocked = unlocked,
            items = if (unlocked) items else emptyList(),
            error = err
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VaultUiState())

    fun setupPin(pin: String) {
        viewModelScope.launch {
            prefsDataSource.setVaultPinHash(cryptoManager.hashPin(pin))
            isUnlocked.value = true
            errorMessage.value = null
        }
    }

    fun unlockWithPin(pin: String) {
        viewModelScope.launch {
            prefsDataSource.preferences.collect { prefs ->
                if (cryptoManager.verifyPin(pin, prefs.vaultPinHash)) {
                    isUnlocked.value = true
                    errorMessage.value = null
                } else {
                    errorMessage.value = "Incorrect PIN"
                }
                return@collect
            }
        }
    }

    fun unlockWithBiometric() {
        isUnlocked.value = true
        errorMessage.value = null
    }

    fun addVaultItem(title: String, type: String, content: String) {
        viewModelScope.launch {
            lifeRepository.saveVaultItem(title, type, content)
            lifeRepository.incrementAchievement("VAULT_GUARDIAN")
        }
    }

    fun deleteVaultItem(id: Long) {
        viewModelScope.launch { lifeRepository.deleteVaultItem(id) }
    }
}

@Composable
fun VaultScreen(
    onNavigateBack: () -> Unit,
    viewModel: VaultViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    val context = LocalContext.current
    var pinInput by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var itemTitle by remember { mutableStateOf("") }
    var itemType by remember { mutableStateOf("SECRET_NOTE") }
    var itemContent by remember { mutableStateOf("") }
    var revealedIds by remember { mutableStateOf(setOf<Long>()) }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Encrypted Vault", onNavigateBack = onNavigateBack) },
        floatingActionButton = {
            if (state.isUnlocked) {
                FloatingActionButton(
                    onClick = { showAddDialog = true },
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "Add secret")
                }
            }
        }
    ) { padding ->
        if (!state.isUnlocked) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(PresentSpacing.xl),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.primary)
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                Text(
                    text = if (state.hasPinConfigured) "Enter Vault PIN" else "Create a Vault PIN",
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.primaryText
                )
                Text(
                    text = "Secrets are encrypted using Android Keystore AES-256-GCM.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryText
                )
                Spacer(modifier = Modifier.height(PresentSpacing.lg))
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("4-8 digit PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                state.error?.let {
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                PresentPrimaryButton(
                    text = if (state.hasPinConfigured) "Unlock Vault" else "Set PIN & Unlock",
                    enabled = pinInput.length >= 4,
                    onClick = {
                        if (state.hasPinConfigured) viewModel.unlockWithPin(pinInput)
                        else viewModel.setupPin(pinInput)
                        pinInput = ""
                    }
                )
                if (state.hasPinConfigured && viewModel.biometricHelper.isBiometricAvailable(context)) {
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    PresentSecondaryButton(
                        text = "Use Biometrics",
                        icon = Icons.Rounded.Fingerprint,
                        onClick = {
                            val activity = context as? FragmentActivity ?: return@PresentSecondaryButton
                            viewModel.biometricHelper.authenticate(
                                activity = activity,
                                onSuccess = { viewModel.unlockWithBiometric() },
                                onError = {}
                            )
                        }
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(PresentSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
            ) {
                if (state.items.isEmpty()) {
                    item {
                        PresentEmptyState(
                            icon = Icons.Rounded.Lock,
                            title = "Vault is Empty",
                            description = "Store sensitive notes, recovery codes, or passwords encrypted offline.",
                            actionLabel = "Add Secret",
                            onAction = { showAddDialog = true }
                        )
                    }
                } else {
                    items(state.items, key = { it.id }) { item ->
                        val isRevealed = item.id in revealedIds
                        PresentCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.title, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                    Text(
                                        text = if (isRevealed) item.plainContent else "••••••••••••",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.secondaryText
                                    )
                                }
                                Row {
                                    IconButton(onClick = {
                                        revealedIds = if (isRevealed) revealedIds - item.id else revealedIds + item.id
                                    }) {
                                        Icon(
                                            imageVector = if (isRevealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = "Toggle visibility",
                                            tint = colors.primary
                                        )
                                    }
                                    IconButton(onClick = { viewModel.deleteVaultItem(item.id) }) {
                                        Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add Encrypted Secret") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        FilterChip(selected = itemType == "SECRET_NOTE", onClick = { itemType = "SECRET_NOTE" }, label = { Text("Note") })
                        FilterChip(selected = itemType == "PASSWORD", onClick = { itemType = "PASSWORD" }, label = { Text("Password") })
                    }
                    OutlinedTextField(value = itemTitle, onValueChange = { itemTitle = it }, label = { Text("Title") }, singleLine = true)
                    OutlinedTextField(value = itemContent, onValueChange = { itemContent = it }, label = { Text("Secret content") })
                }
            },
            confirmButton = {
                TextButton(
                    enabled = itemTitle.isNotBlank() && itemContent.isNotBlank(),
                    onClick = {
                        viewModel.addVaultItem(itemTitle.trim(), itemType, itemContent)
                        itemTitle = ""
                        itemContent = ""
                        showAddDialog = false
                    }
                ) { Text("Encrypt & Save") }
            },
            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text("Cancel") } }
        )
    }
}
