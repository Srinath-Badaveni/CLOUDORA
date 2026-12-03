package com.cloudora.client.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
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

@Immutable
data class GlassNavItem(
    val id: Int,
    val label: String,
    val icon: ImageVector,
    val isCenterAction: Boolean = false,
)

@Composable
fun GlassNavigationBar(
    items: List<GlassNavItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val haptics = LocalHapticFeedback.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = palette.surface2,
            border = BorderStroke(
                1.dp,
                Brush.verticalGradient(listOf(palette.highlightBorder, palette.border)),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = 16.dp,
                    shape = RoundedCornerShape(26.dp),
                    ambientColor = palette.accent.copy(alpha = 0.25f),
                    spotColor = palette.accent.copy(alpha = 0.25f),
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { item ->
                    val selected = item.id == selectedId
                    if (item.isCenterAction) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(palette.accentGradient)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(item.id)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                item.icon,
                                contentDescription = item.label,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(18.dp))
                                .background(if (selected) palette.accentSoft else Color.Transparent)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(item.id)
                                }
                                .padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = if (selected) palette.accent else palette.muted,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) palette.text else palette.muted,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                    }
                }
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
