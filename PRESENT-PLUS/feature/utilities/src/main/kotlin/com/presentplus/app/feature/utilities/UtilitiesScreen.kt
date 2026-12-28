package com.presentplus.app.feature.utilities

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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import kotlinx.coroutines.delay
import java.security.SecureRandom

@Composable
fun UtilitiesScreen(
    onNavigateBack: () -> Unit
) {
    val colors = PresentTheme.colors
    var selectedTab by remember { mutableIntStateOf(0) }

    // Calculator state
    var calcInput by remember { mutableStateOf("") }
    var calcResult by remember { mutableStateOf("0") }

    // Unit converter state
    var unitValue by remember { mutableStateOf("10") }
    var unitCategory by remember { mutableStateOf("Length") }

    // Stopwatch state
    var stopwatchRunning by remember { mutableStateOf(false) }
    var stopwatchMs by remember { mutableLongStateOf(0L) }
    var laps by remember { mutableStateOf(listOf<String>()) }

    // Password generator
    var generatedPassword by remember { mutableStateOf("") }

    LaunchedEffect(stopwatchRunning) {
        while (stopwatchRunning) {
            delay(100L)
            stopwatchMs += 100L
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Utility Toolbox", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    listOf("Calc", "Converter", "Stopwatch", "Password").forEachIndexed { idx, label ->
                        FilterChip(
                            selected = selectedTab == idx,
                            onClick = { selectedTab = idx },
                            label = { Text(label) }
                        )
                    }
                }
            }

            when (selectedTab) {
                0 -> item {
                    PresentCard {
                        Text("Quick Expression Calculator", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        OutlinedTextField(
                            value = calcInput,
                            onValueChange = {
                                calcInput = it
                                calcResult = evaluateExpression(it)?.let { res ->
                                    if (res % 1.0 == 0.0) res.toLong().toString() else "%.4f".format(res)
                                } ?: "—"
                            },
                            label = { Text("Expression (e.g. (12 + 8) * 3.5)") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(PresentSpacing.md))
                        Text("Result: $calcResult", style = MaterialTheme.typography.headlineMedium, color = colors.primary)
                    }
                }
                1 -> item {
                    PresentCard {
                        Text("Unit Converter", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                            listOf("Length", "Weight", "Temp").forEach { cat ->
                                FilterChip(selected = unitCategory == cat, onClick = { unitCategory = cat }, label = { Text(cat) })
                            }
                        }
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        OutlinedTextField(
                            value = unitValue,
                            onValueChange = { unitValue = it },
                            label = { Text("Input value") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(PresentSpacing.md))
                        val v = unitValue.toDoubleOrNull() ?: 0.0
                        val conversionText = when (unitCategory) {
                            "Length" -> "${"%.2f".format(v)} km = ${"%.2f".format(v * 0.621371)} mi\n${"%.2f".format(v)} m = ${"%.2f".format(v * 3.28084)} ft"
                            "Weight" -> "${"%.2f".format(v)} kg = ${"%.2f".format(v * 2.20462)} lb\n${"%.2f".format(v)} lb = ${"%.2f".format(v * 0.453592)} kg"
                            else -> "${"%.1f".format(v)} °C = ${"%.1f".format(v * 9.0 / 5.0 + 32.0)} °F\n${"%.1f".format(v)} °F = ${"%.1f".format((v - 32.0) * 5.0 / 9.0)} °C"
                        }
                        Text(conversionText, style = MaterialTheme.typography.bodyLarge, color = colors.primaryText)
                    }
                }
                2 -> item {
                    PresentCard {
                        Text("Stopwatch", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                        Spacer(modifier = Modifier.height(PresentSpacing.md))
                        val tenths = (stopwatchMs / 100L) % 10L
                        Text(
                            "${Formatters.formatTimerSeconds(stopwatchMs / 1000L)}.$tenths",
                            style = MaterialTheme.typography.displaySmall,
                            color = colors.primary
                        )
                        Spacer(modifier = Modifier.height(PresentSpacing.md))
                        Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                            PresentPrimaryButton(
                                text = if (stopwatchRunning) "Pause" else "Start",
                                onClick = { stopwatchRunning = !stopwatchRunning },
                                modifier = Modifier.weight(1f)
                            )
                            PresentSecondaryButton(
                                text = "Lap",
                                onClick = {
                                    laps = listOf("${Formatters.formatTimerSeconds(stopwatchMs / 1000L)}.$tenths") + laps
                                },
                                modifier = Modifier.weight(1f)
                            )
                            PresentSecondaryButton(
                                text = "Reset",
                                onClick = {
                                    stopwatchRunning = false
                                    stopwatchMs = 0L
                                    laps = emptyList()
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (laps.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.md))
                            laps.take(5).forEachIndexed { i, lap ->
                                Text("Lap ${laps.size - i}: $lap", style = MaterialTheme.typography.bodyMedium, color = colors.secondaryText)
                            }
                        }
                    }
                }
                3 -> item {
                    PresentCard {
                        Text("Offline Password Generator", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        Text(
                            text = generatedPassword.ifBlank { "Tap Generate to create a 16-char cryptographic password." },
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.primary
                        )
                        Spacer(modifier = Modifier.height(PresentSpacing.md))
                        PresentPrimaryButton(
                            text = "Generate 16-Char Password",
                            onClick = { generatedPassword = generateSecurePassword(16) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

private fun generateSecurePassword(length: Int): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%^&*"
    val rnd = SecureRandom()
    return (1..length).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
}

private fun evaluateExpression(expr: String): Double? {
    val cleaned = expr.replace(" ", "")
    if (cleaned.isEmpty()) return null
    return runCatching {
        object {
            var pos = -1
            var ch = 0
            fun nextChar() { ch = if (++pos < cleaned.length) cleaned[pos].code else -1 }
            fun eat(charToEat: Int): Boolean {
                while (ch == ' '.code) nextChar()
                if (ch == charToEat) { nextChar(); return true }
                return false
            }
            fun parse(): Double {
                nextChar()
                val x = parseExpression()
                if (pos < cleaned.length) error("Unexpected")
                return x
            }
            fun parseExpression(): Double {
                var x = parseTerm()
                while (true) {
                    x = when {
                        eat('+'.code) -> x + parseTerm()
                        eat('-'.code) -> x - parseTerm()
                        else -> return x
                    }
                }
            }
            fun parseTerm(): Double {
                var x = parseFactor()
                while (true) {
                    x = when {
                        eat('*'.code) -> x * parseFactor()
                        eat('/'.code) -> x / parseFactor()
                        else -> return x
                    }
                }
            }
            fun parseFactor(): Double {
                if (eat('+'.code)) return parseFactor()
                if (eat('-'.code)) return -parseFactor()
                val startPos = pos
                val x: Double
                if (eat('('.code)) {
                    x = parseExpression()
                    eat(')'.code)
                } else if ((ch in '0'.code..'9'.code) || ch == '.'.code) {
                    while ((ch in '0'.code..'9'.code) || ch == '.'.code) nextChar()
                    x = cleaned.substring(startPos, pos).toDouble()
                } else {
                    error("Unexpected")
                }
                return x
            }
        }.parse()
    }.getOrNull()
}
