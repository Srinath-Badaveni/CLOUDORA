package com.cloudora.client.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cloudora.client.ui.theme.CardShape
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.PillShape

/**
 * Lightweight Aurora ambient background using static radial gradients (no continuous blur).
 */
@Composable
fun AuroraBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val indigoAlpha = if (palette.isDark) 0.22f else 0.14f
            val violetAlpha = if (palette.isDark) 0.16f else 0.12f
            val cyanAlpha = if (palette.isDark) 0.14f else 0.12f

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.accent.copy(alpha = indigoAlpha), Color.Transparent),
                    center = Offset(size.width * 0.12f, size.height * 0.08f),
                    radius = size.maxDimension * 0.55f,
                ),
                radius = size.maxDimension * 0.55f,
                center = Offset(size.width * 0.12f, size.height * 0.08f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.secondary.copy(alpha = violetAlpha), Color.Transparent),
                    center = Offset(size.width * 0.90f, size.height * 0.16f),
                    radius = size.maxDimension * 0.48f,
                ),
                radius = size.maxDimension * 0.48f,
                center = Offset(size.width * 0.90f, size.height * 0.16f),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.accent2.copy(alpha = cyanAlpha), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.88f),
                    radius = size.maxDimension * 0.50f,
                ),
                radius = size.maxDimension * 0.50f,
                center = Offset(size.width * 0.85f, size.height * 0.88f),
            )
        }
        content()
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(CloudoraSpacing.md),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    val borderBrush = Brush.verticalGradient(
        listOf(palette.highlightBorder, palette.border),
    )
    val bg = if (elevated) palette.surface2 else palette.surface
    Surface(
        shape = CardShape,
        color = bg,
        border = BorderStroke(1.dp, borderBrush),
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clip(CardShape).clickable(onClick = onClick) else Modifier
            ),
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: ButtonVariant = ButtonVariant.Primary,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    height: Dp = 48.dp,
) {
    val haptics = LocalHapticFeedback.current
    CloudoraButton(
        text = text,
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        modifier = modifier,
        variant = variant,
        enabled = enabled,
        leadingIcon = leadingIcon,
        height = height,
    )
}

@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tinted: Boolean = false,
) {
    val haptics = LocalHapticFeedback.current
    CloudoraIconButton(
        icon = icon,
        contentDescription = contentDescription,
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        modifier = modifier,
        enabled = enabled,
        tinted = tinted,
    )
}

@Composable
fun GlassSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "Search files & folders...",
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    SearchField(
        value = value,
        onValueChange = onValueChange,
        placeholder = placeholder,
        modifier = modifier,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
    )
}

@Composable
fun GlassToolbar(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = palette.text,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                content = trailing,
            )
        }
    }
}

@Composable
fun GlassProgressIndicator(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 8.dp,
) {
    val palette = CloudoraTheme.palette
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(PillShape)
            .background(palette.surface2)
            .border(1.dp, palette.border, PillShape),
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(clamped)
                .clip(PillShape)
                .background(palette.accentGradient),
        )
    }
}

@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = CardShape,
            color = palette.surface2,
            border = BorderStroke(1.dp, palette.highlightBorder),
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = CloudoraSpacing.lg),
        ) {
            Column(
                modifier = Modifier.padding(CloudoraSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.text,
                )
                content()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = CloudoraSpacing.xs),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    dismissButton?.invoke()
                    Spacer(Modifier.width(CloudoraSpacing.xs))
                    confirmButton()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassBottomSheet(
    onDismiss: () -> Unit,
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    CloudoraBottomSheet(onDismiss = onDismiss, title = title, content = content)
}

@Composable
fun CloudoraCurvedDock(
    leftIcon: ImageVector,
    leftLabel: String,
    leftActive: Boolean,
    onLeftClick: () -> Unit,
    centerIcon: ImageVector,
    centerLabel: String,
    centerActive: Boolean,
    onCenterClick: () -> Unit,
    rightIcon: ImageVector,
    rightLabel: String,
    rightActive: Boolean,
    onRightClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val haptics = LocalHapticFeedback.current

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val entranceProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "dockEntrance",
    )
    var lastTapMs by remember { mutableLongStateOf(0L) }
    fun runDebounced(action: () -> Unit) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTapMs >= 200L) {
            lastTapMs = now
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            action()
        }
    }

    val navInsetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val baseBarHeight = 64.dp
    val humpHeight = 26.dp
    val totalHeight = baseBarHeight + humpHeight + navInsetBottom

    val centerInteraction = remember { MutableInteractionSource() }
    val centerPressed by centerInteraction.collectIsPressedAsState()
    val centerScale by animateFloatAsState(
        targetValue = if (centerPressed) 0.91f else 1f,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "dockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.55f else if (centerActive) 0.42f else 0.30f,
        animationSpec = tween(durationMillis = 220),
        label = "dockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFA5B0D6) else palette.muted

    val leftTint by animateColorAsState(
        targetValue = if (leftActive) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 220),
        label = "leftIconTint",
    )
    val rightTint by animateColorAsState(
        targetValue = if (rightActive) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 220),
        label = "rightIconTint",
    )

    val dockFillTop = if (palette.isDark) Color(0xEC121833) else Color(0xF0FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFA090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2BFFFFFF) else Color(0xCCD8E2FF)
    val dockAmbientGlow = palette.accent.copy(alpha = if (palette.isDark) 0.16f else 0.10f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight)
            .graphicsLayer {
                alpha = entranceProgress
                translationY = (1f - entranceProgress) * 24f
            },
    ) {
        // Sculpted full-width curved dock silhouette with raised central semicircular hump
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val baseTopY = humpHeight.toPx()
            val humpRadius = 46.dp.toPx()
            val shoulderSpan = 86.dp.toPx()
            val peakY = 4.dp.toPx()

            fun buildTopContour(path: Path) {
                path.moveTo(0f, baseTopY)
                path.lineTo((cx - shoulderSpan).coerceAtLeast(0f), baseTopY)
                // Smooth cubic Bezier rise into the central semicircular hump
                path.cubicTo(
                    cx - humpRadius * 1.15f,
                    baseTopY,
                    cx - humpRadius * 0.88f,
                    peakY,
                    cx,
                    peakY,
                )
                // Smooth cubic Bezier descent back to the right baseline
                path.cubicTo(
                    cx + humpRadius * 0.88f,
                    peakY,
                    cx + humpRadius * 1.15f,
                    baseTopY,
                    (cx + shoulderSpan).coerceAtMost(w),
                    baseTopY,
                )
                path.lineTo(w, baseTopY)
            }

            val fillPath = Path().apply {
                buildTopContour(this)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }

            // Subtle ambient top aura along the dock silhouette
            val strokePath = Path().apply { buildTopContour(this) }
            drawPath(
                path = strokePath,
                color = dockAmbientGlow,
                style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
            )

            // Translucent midnight indigo dock body
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(dockFillTop, dockFillBottom),
                    startY = peakY,
                    endY = h,
                ),
            )

            // Crisp 1.dp translucent upper highlight border
            drawPath(
                path = strokePath,
                color = dockBorderColor,
                style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // Left (Home) & Right (Secondary Navigation / Grid) slots aligned in the baseline dock
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(bottom = navInsetBottom)
                .height(baseBarHeight)
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .semantics {
                            contentDescription = leftLabel
                            selected = leftActive
                        }
                        .clickable(role = Role.Tab) { runDebounced(onLeftClick) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = leftIcon,
                        contentDescription = null,
                        tint = leftTint,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(Modifier.height(3.dp))
                    Box(
                        modifier = Modifier
                            .size(width = if (leftActive) 16.dp else 0.dp, height = 3.dp)
                            .clip(CircleShape)
                            .background(if (leftActive) palette.accent2 else Color.Transparent),
                    )
                }
            }

            // Center spacer reserving room for the raised circular action button
            Spacer(modifier = Modifier.width(88.dp))

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .semantics {
                            contentDescription = rightLabel
                            selected = rightActive
                        }
                        .clickable(role = Role.Tab) { runDebounced(onRightClick) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = rightIcon,
                        contentDescription = null,
                        tint = rightTint,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(Modifier.height(3.dp))
                    Box(
                        modifier = Modifier
                            .size(width = if (rightActive) 16.dp else 0.dp, height = 3.dp)
                            .clip(CircleShape)
                            .background(if (rightActive) palette.accent2 else Color.Transparent),
                    )
                }
            }
        }

        // Raised Central Glowing Circular Action Button physically cradled inside the semicircular hump
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 10.dp)
                .size(72.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            palette.accent.copy(alpha = glowAlpha),
                            palette.secondary.copy(alpha = glowAlpha * 0.45f),
                            Color.Transparent,
                        ),
                    ),
                    radius = size.minDimension / 2f,
                )
            }
            Box(
                modifier = Modifier
                    .scale(centerScale)
                    .size(58.dp)
                    .shadow(
                        elevation = 14.dp,
                        shape = CircleShape,
                        ambientColor = palette.accent,
                        spotColor = palette.accent2,
                    )
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFFA78BFA),
                                palette.accent,
                                Color(0xFF4F46E5),
                            ),
                        ),
                    )
                    .border(1.2.dp, Color(0x55FFFFFF), CircleShape)
                    .semantics { contentDescription = centerLabel }
                    .clickable(
                        interactionSource = centerInteraction,
                        indication = null,
                        role = Role.Button,
                    ) { runDebounced(onCenterClick) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = centerIcon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}

@Composable
fun GlassUploadPanel(
    statusText: String?,
    onDismiss: (() -> Unit)? = null,
    onOpenProgress: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    AnimatedVisibility(
        visible = !statusText.isNullOrBlank(),
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        GlassCard(
            elevated = true,
            contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.accentSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusText ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(PillShape),
                        color = palette.accent,
                        trackColor = palette.surface3,
                    )
                }
                if (onOpenProgress != null) {
                    TextButton(
                        onClick = onOpenProgress,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("Progress", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    }
                }
                if (onDismiss != null) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "Dismiss", tint = palette.muted, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

/**
 * Dual-tone Crystal Folder illustration drawn natively on Canvas.
 */
@Composable
fun DualToneFolderIcon(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    val palette = CloudoraTheme.palette
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val backPath = Path().apply {
            moveTo(w * 0.08f, h * 0.24f)
            lineTo(w * 0.08f, h * 0.80f)
            lineTo(w * 0.92f, h * 0.80f)
            lineTo(w * 0.92f, h * 0.30f)
            lineTo(w * 0.48f, h * 0.30f)
            lineTo(w * 0.40f, h * 0.20f)
            lineTo(w * 0.14f, h * 0.20f)
            close()
        }
        drawPath(
            path = backPath,
            brush = Brush.linearGradient(listOf(palette.accent, palette.secondary)),
        )
        drawRoundRect(
            brush = Brush.linearGradient(
                listOf(palette.accent.copy(alpha = 0.88f), palette.accent2.copy(alpha = 0.78f)),
            ),
            topLeft = Offset(w * 0.10f, h * 0.34f),
            size = Size(w * 0.80f, h * 0.48f),
            cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
        )
    }
}
