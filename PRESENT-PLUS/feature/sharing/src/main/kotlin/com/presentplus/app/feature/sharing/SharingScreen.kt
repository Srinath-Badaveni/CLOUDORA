package com.presentplus.app.feature.sharing

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme

@Composable
fun SharingScreen(
    onNavigateBack: () -> Unit
) {
    val colors = PresentTheme.colors
    val context = LocalContext.current
    var textToShare by remember { mutableStateOf("") }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Local Sharing & Export", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                PresentCard {
                    Text("Share via Android Nearby / System Sheet", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    Text(
                        "Share notes, summaries, or checklists directly with nearby devices or local apps without any cloud upload.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryText
                    )
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    OutlinedTextField(
                        value = textToShare,
                        onValueChange = { textToShare = it },
                        label = { Text("Text or summary to share") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3
                    )
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    PresentPrimaryButton(
                        text = "Share via System Sheet",
                        icon = Icons.Rounded.Share,
                        enabled = textToShare.isNotBlank(),
                        onClick = {
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                putExtra(Intent.EXTRA_TEXT, textToShare)
                                type = "text/plain"
                            }
                            context.startActivity(Intent.createChooser(sendIntent, "Share from PRESENT+"))
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
