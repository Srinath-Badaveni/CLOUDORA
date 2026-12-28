package com.presentplus.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme

@Composable
fun OnboardingScreen(
    onComplete: (String) -> Unit
) {
    val colors = PresentTheme.colors
    var visible by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { visible = true }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(PresentSpacing.xl),
        verticalArrangement = Arrangement.Center
    ) {
        AnimatedVisibility(visible = visible, enter = fadeIn()) {
            Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)) {
                Text(
                    text = "PRESENT+",
                    style = MaterialTheme.typography.displaySmall,
                    color = colors.primary
                )
                Text(
                    text = "Make Every Day Count.",
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.primaryText
                )
                PresentCard {
                    Text(
                        text = "100% Offline • Zero Accounts • Private by Design",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.primaryText
                    )
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    Text(
                        text = "Your digital wellbeing, tasks, habits, finance, health, notes, and encrypted vault stay strictly on your device. Permissions are only requested when you open a feature that needs them.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.secondaryText
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("What should we call you?") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                PresentPrimaryButton(
                    text = "Get Started",
                    onClick = { onComplete(name.trim().ifBlank { "Friend" }) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
