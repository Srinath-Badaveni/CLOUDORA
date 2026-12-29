package com.pocketcloud.agent.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pocketcloud.agent.ui.theme.CardShape
import com.pocketcloud.agent.ui.theme.CloudoraMotion
import com.pocketcloud.agent.ui.theme.CloudoraSemanticRole
import com.pocketcloud.agent.ui.theme.CloudoraSpacing
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import com.pocketcloud.agent.ui.theme.ControlShape
import com.pocketcloud.agent.ui.theme.PillShape
import com.pocketcloud.agent.ui.theme.TabularStyle
import com.pocketcloud.agent.ui.theme.ThemePreset
import com.pocketcloud.agent.ui.theme.resolveCloudoraPalette

enum class ButtonVariant { Primary, Secondary, Ghost, Danger }
enum class StatusTone { Ok, Warn, Danger, Muted, Accent }

@Composable
fun rememberOneUiPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.962f,
): Float {
    val reduceMotion = CloudoraTheme.motion.reduceMotion
    if (reduceMotion) return 1f
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "oneUiPressScale",
    )
    return scale
}

@Composable
fun rememberCloudoraBottomBarInset(extraPadding: Dp = 16.dp): Dp {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    val baseInset = if (imeBottom > navBottom) imeBottom else navBottom
    return baseInset + 84.dp + extraPadding
}

@Composable
fun CloudoraButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: ButtonVariant = ButtonVariant.Primary,
    role: CloudoraSemanticRole = CloudoraSemanticRole.NEUTRAL,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    isSuccess: Boolean = false,
    leadingIcon: ImageVector? = null,
    height: Dp = 48.dp,
) {
    val palette = CloudoraTheme.palette
    val effectiveEnabled = enabled && !isLoading
    val alpha = if (effectiveEnabled || isLoading) 1f else 0.42f
    val shape = PillShape
    val interactionSource = remember { MutableInteractionSource() }
    val scale = if (effectiveEnabled) rememberOneUiPressScale(interactionSource, pressedScale = 0.97f) else 1f
    val haptic = rememberCloudoraHaptic()
    val primaryBrush = remember(palette, role) { palette.roleGradient(role) }
    val primaryInk = palette.ctaInk

    when (variant) {
        ButtonVariant.Primary -> {
            Box(
                modifier = modifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .defaultMinSize(minHeight = height)
                    .clip(shape)
                    .background(primaryBrush, alpha = alpha)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = effectiveEnabled,
                        role = Role.Button,
                        onClick = {
                            haptic()
                            onClick()
                        },
                    )
                    .padding(horizontal = CloudoraSpacing.lg, vertical = CloudoraSpacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = primaryInk,
                        )
                    } else if (isSuccess) {
                        Text("✓", color = primaryInk, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    } else if (leadingIcon != null) {
                        Icon(leadingIcon, contentDescription = null, tint = primaryInk, modifier = Modifier.size(18.dp))
                    }
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelLarge,
                        color = primaryInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        ButtonVariant.Secondary -> {
            val secBg = if (role != CloudoraSemanticRole.NEUTRAL) palette.roleAccent(role).copy(alpha = 0.12f) else palette.surface2
            val secBorder = if (role != CloudoraSemanticRole.NEUTRAL) palette.roleAccent(role).copy(alpha = 0.28f) else palette.border
            OutlinedButton(
                onClick = {
                    haptic()
                    onClick()
                },
                enabled = effectiveEnabled,
                interactionSource = interactionSource,
                shape = shape,
                border = BorderStroke(1.dp, secBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = secBg,
                    contentColor = palette.text,
                ),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.lg, vertical = CloudoraSpacing.sm),
                modifier = modifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .defaultMinSize(minHeight = height),
            ) {
                if (leadingIcon != null) {
                    Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(CloudoraSpacing.xs))
                }
                Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        ButtonVariant.Ghost -> {
            TextButton(
                onClick = onClick,
                enabled = enabled,
                interactionSource = interactionSource,
                shape = shape,
                colors = ButtonDefaults.textButtonColors(contentColor = palette.accent),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                modifier = modifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .defaultMinSize(minHeight = height),
            ) {
                if (leadingIcon != null) {
                    Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(CloudoraSpacing.xs))
                }
                Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        ButtonVariant.Danger -> {
            OutlinedButton(
                onClick = onClick,
                enabled = enabled,
                interactionSource = interactionSource,
                shape = shape,
                border = BorderStroke(0.8.dp, palette.danger.copy(alpha = 0.35f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = palette.dangerSoft,
                    contentColor = palette.danger,
                ),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.lg, vertical = CloudoraSpacing.sm),
                modifier = modifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .defaultMinSize(minHeight = height),
            ) {
                if (leadingIcon != null) {
                    Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(CloudoraSpacing.xs))
                }
                Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun CloudoraIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tinted: Boolean = false,
) {
    val palette = CloudoraTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    val scale = if (enabled) rememberOneUiPressScale(interactionSource, pressedScale = 0.92f) else 1f
    val bgColor by animateColorAsState(
        targetValue = if (tinted) palette.accentSoft else palette.surface2,
        animationSpec = tween(150),
        label = "iconBtnBg",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = CircleShape,
        color = bgColor,
        border = BorderStroke(0.8.dp, if (tinted) palette.accent.copy(alpha = 0.45f) else palette.border),
        modifier = modifier
            .size(46.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (!enabled) palette.muted.copy(alpha = 0.45f) else if (tinted) palette.accent else palette.text,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

enum class CloudoraCardEmphasis { HERO, STANDARD, COMPACT }

@Composable
fun CloudoraCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    role: CloudoraSemanticRole = CloudoraSemanticRole.NEUTRAL,
    emphasis: CloudoraCardEmphasis = CloudoraCardEmphasis.STANDARD,
    contentPadding: PaddingValues = PaddingValues(
        if (emphasis == CloudoraCardEmphasis.COMPACT) CloudoraSpacing.sm else CloudoraSpacing.md,
    ),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    val dur = CloudoraTheme.motion.duration(CloudoraMotion.NormalMs)
    val targetBorder = when {
        role != CloudoraSemanticRole.NEUTRAL -> palette.roleBorder(role)
        elevated -> palette.highlightBorder
        else -> palette.border
    }
    val targetBg = when {
        role != CloudoraSemanticRole.NEUTRAL -> palette.cardSurface(role)
        elevated -> palette.glassElevated
        else -> palette.surface
    }
    val borderColor by animateColorAsState(targetBorder, tween(dur), label = "agentCardBorder")
    val bgColor by animateColorAsState(targetBg, tween(dur), label = "agentCardBg")
    val interactionSource = remember { MutableInteractionSource() }
    val scale = if (onClick != null) rememberOneUiPressScale(interactionSource, pressedScale = 0.978f) else 1f
    Surface(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .then(
                if (onClick != null) Modifier.clip(CardShape).clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                else Modifier
            ),
        shape = CardShape,
        color = bgColor,
        border = BorderStroke(if (emphasis == CloudoraCardEmphasis.HERO) 1.dp else 0.8.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        val innerMod = if (emphasis == CloudoraCardEmphasis.HERO) {
            Modifier.background(palette.roleHeroBrush(role)).padding(contentPadding)
        } else {
            Modifier.padding(contentPadding)
        }
        Column(modifier = innerMod, content = content)
    }
}

@Composable
fun StatusPill(
    text: String,
    tone: StatusTone = StatusTone.Muted,
    showDot: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val (bg, fg) = when (tone) {
        StatusTone.Ok -> palette.okSoft to palette.ok
        StatusTone.Warn -> palette.warnSoft to palette.warn
        StatusTone.Danger -> palette.dangerSoft to palette.danger
        StatusTone.Accent -> palette.accentSoft to palette.accent
        StatusTone.Muted -> palette.surface2 to palette.muted
    }
    Surface(
        modifier = modifier,
        shape = PillShape,
        color = bg,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showDot) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(fg))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun CloudoraChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
) {
    val palette = CloudoraTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    val scale = if (enabled) rememberOneUiPressScale(interactionSource, pressedScale = 0.94f) else 1f
    val bg by animateColorAsState(
        targetValue = if (selected) palette.accent else palette.surface2,
        animationSpec = tween(150),
        label = "chipBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) palette.onAccent else if (enabled) palette.muted else palette.muted.copy(alpha = 0.45f),
        animationSpec = tween(150),
        label = "chipFg",
    )
    val borderCol by animateColorAsState(
        targetValue = if (selected) palette.accent else palette.border,
        animationSpec = tween(150),
        label = "chipBorder",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = PillShape,
        color = bg,
        border = BorderStroke(0.9.dp, borderCol),
        modifier = modifier
            .defaultMinSize(minHeight = 36.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Immutable
data class SegmentedOption<T>(
    val value: T,
    val label: String,
)

@Composable
fun <T> SegmentedControl(
    selected: T,
    options: List<SegmentedOption<T>>,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    Row(
        modifier = modifier
            .clip(PillShape)
            .background(palette.surface2)
            .border(0.8.dp, palette.border, PillShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { opt ->
            val isSel = opt.value == selected
            val bg by animateColorAsState(
                targetValue = if (isSel) palette.surface else Color.Transparent,
                animationSpec = tween(160),
                label = "segBg",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 36.dp)
                    .clip(PillShape)
                    .background(bg)
                    .clickable(role = Role.Tab) { onSelect(opt.value) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt.label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSel) palette.accent else palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun StorageRing(
    percent: Int,
    modifier: Modifier = Modifier,
    size: Dp = 76.dp,
    strokeWidth: Dp = 7.dp,
    label: String? = null,
) {
    val palette = CloudoraTheme.palette
    val clamped = percent.coerceIn(0, 100)
    val animatedPct by animateFloatAsState(
        targetValue = clamped / 100f,
        animationSpec = tween(260, easing = FastOutSlowInEasing),
        label = "ringProgress",
    )
    val trackColor = palette.surface2
    val activeBrush = remember(clamped, palette) {
        when {
            clamped >= 90 -> Brush.linearGradient(listOf(palette.danger, palette.danger))
            clamped >= 75 -> Brush.linearGradient(listOf(palette.warn, palette.warn))
            else -> palette.accentGradient
        }
    }

    Box(
        modifier = modifier
            .size(size)
            .semantics { contentDescription = label ?: "$clamped% storage used" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (animatedPct > 0f) {
                drawArc(
                    brush = activeBrush,
                    startAngle = -90f,
                    sweepAngle = animatedPct * 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Text(
            text = "$clamped%",
            style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
            fontWeight = FontWeight.SemiBold,
            color = palette.text,
        )
    }
}

@Composable
fun CloudoraProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    tone: StatusTone = StatusTone.Accent,
) {
    val palette = CloudoraTheme.palette
    val clamped by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "barProgress",
    )
    val fillBrush = remember(tone, palette) {
        when (tone) {
            StatusTone.Ok -> Brush.linearGradient(listOf(palette.ok, palette.ok))
            StatusTone.Warn -> Brush.linearGradient(listOf(palette.warn, palette.warn))
            StatusTone.Danger -> Brush.linearGradient(listOf(palette.danger, palette.danger))
            else -> palette.accentGradient
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(PillShape)
            .background(palette.surface2),
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(clamped)
                    .clip(PillShape)
                    .background(fillBrush),
            )
        }
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    Column(
        modifier = modifier.fillMaxWidth().padding(CloudoraSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(palette.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(CloudoraSpacing.xxs))
        Text(title, style = MaterialTheme.typography.titleMedium, color = palette.text, textAlign = TextAlign.Center)
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
            textAlign = TextAlign.Center,
        )
        if (action != null) {
            Spacer(Modifier.height(CloudoraSpacing.xs))
            action()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudoraBottomSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        contentColor = palette.text,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(42.dp)
                    .height(4.dp)
                    .clip(PillShape)
                    .background(palette.muted.copy(alpha = 0.35f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = CloudoraSpacing.lg)
                .padding(bottom = CloudoraSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            content()
        }
    }
}

@Composable
fun CloudoraToastBanner(
    message: String?,
    tone: StatusTone = StatusTone.Accent,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = fadeIn(tween(150)),
        exit = fadeOut(tween(150)),
        modifier = modifier,
    ) {
        if (!message.isNullOrBlank()) {
            val borderCol = when (tone) {
                StatusTone.Ok -> palette.ok
                StatusTone.Danger -> palette.danger
                StatusTone.Warn -> palette.warn
                else -> palette.accent
            }
            Surface(
                shape = ControlShape,
                color = palette.surface2,
                border = BorderStroke(1.dp, borderCol.copy(alpha = 0.6f)),
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.text,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Immutable
data class DockWheelItem(
    val id: Int,
    val label: String,
    val icon: ImageVector,
)

@Immutable
data class RotaryWheelConfig(
    val dragSensitivityDp: Dp = 76.dp,
    val velocityInertiaFactor: Float = 0.14f,
    val snapStiffness: Float = Spring.StiffnessMediumLow,
    val snapDampingRatio: Float = 0.74f,
    val detentCooldownMs: Long = 35L,
    val hapticsEnabled: Boolean = true,
)

/**
 * Floating Samsung One UI 9 Dynamic Island dock matching Cloudora Client's bottom navigation bar.
 */
@Composable
fun CloudoraBottomNav(
    items: List<DockWheelItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val palette = CloudoraTheme.palette
    val haptics = LocalHapticFeedback.current
    val islandShape = RoundedCornerShape(32.dp)
    val islandBorder = remember(palette) {
        Brush.verticalGradient(
            listOf(
                palette.highlightBorder,
                palette.border,
                palette.highlightBorder.copy(alpha = 0.42f),
            )
        )
    }
    val islandSheen = remember(palette) {
        Brush.verticalGradient(
            listOf(
                palette.glassSheenTop,
                palette.glassSheenBottom,
            )
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.Transparent,
                        palette.bg.copy(alpha = 0.16f),
                        palette.bg.copy(alpha = 0.36f),
                    )
                )
            )
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = islandShape,
            color = palette.glassSurface,
            border = BorderStroke(1.2.dp, islandBorder),
            shadowElevation = 18.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .height(62.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(islandSheen)
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { item ->
                    val isSelected = item.id == selectedId
                    val tabInteraction = remember { MutableInteractionSource() }
                    val tabPressScale = rememberOneUiPressScale(tabInteraction, pressedScale = 0.93f)
                    val pillBg by animateColorAsState(
                        targetValue = if (isSelected) palette.accent.copy(alpha = 0.16f) else Color.Transparent,
                        animationSpec = tween(CloudoraTheme.motion.duration(180)),
                        label = "agentIslandPillBg",
                    )
                    val iconTint by animateColorAsState(
                        targetValue = if (isSelected) palette.accent else palette.muted,
                        animationSpec = tween(CloudoraTheme.motion.duration(180)),
                        label = "agentIslandIconTint",
                    )

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .graphicsLayer {
                                scaleX = tabPressScale
                                scaleY = tabPressScale
                            }
                            .clip(PillShape)
                            .background(pillBg)
                            .semantics {
                                contentDescription = item.label
                                selected = isSelected
                            }
                            .clickable(
                                interactionSource = tabInteraction,
                                indication = null,
                                role = Role.Tab,
                            ) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(item.id)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.height(1.dp))
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = iconTint,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CloudoraCurvedDock(
    items: List<DockWheelItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    config: RotaryWheelConfig = RotaryWheelConfig(),
) {
    CloudoraBottomNav(
        items = items,
        selectedId = selectedId,
        onSelect = onSelect,
        modifier = modifier,
    )
}

@Composable
fun rememberCloudoraHaptic(): () -> Unit {
    val haptics = LocalHapticFeedback.current
    val enabled = CloudoraTheme.motion.hapticsEnabled
    return remember(haptics, enabled) {
        {
            if (enabled) {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
            }
        }
    }
}

@Composable
fun CloudoraSkeletonBlock(
    modifier: Modifier = Modifier,
    height: Dp = 16.dp,
    shape: androidx.compose.ui.graphics.Shape = ControlShape,
) {
    val palette = CloudoraTheme.palette
    val reduceMotion = CloudoraTheme.motion.reduceMotion
    val alpha = if (reduceMotion) {
        0.55f
    } else {
        val inf = rememberInfiniteTransition(label = "agentSkeletonPulse")
        val a by inf.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.75f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "agentSkeletonAlpha",
        )
        a
    }
    Box(
        modifier = modifier
            .height(height)
            .clip(shape)
            .background(palette.surface2.copy(alpha = alpha)),
    )
}

@Composable
fun CloudoraConnectionPulse(
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val reduceMotion = CloudoraTheme.motion.reduceMotion
    val color = if (connected) palette.ok else palette.warn
    val pulseScale = if (connected && !reduceMotion) {
        val inf = rememberInfiniteTransition(label = "agentConnPulse")
        val s by inf.animateFloat(
            initialValue = 1f,
            targetValue = 1.65f,
            animationSpec = infiniteRepeatable(
                animation = tween(1300, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "agentConnScale",
        )
        s
    } else {
        1f
    }
    Box(modifier = modifier.size(16.dp), contentAlignment = Alignment.Center) {
        if (connected && !reduceMotion) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .graphicsLayer {
                        scaleX = pulseScale
                        scaleY = pulseScale
                        alpha = (1.65f - pulseScale).coerceIn(0f, 0.45f)
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

@Composable
fun CloudoraSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val haptic = rememberCloudoraHaptic()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable {
                haptic()
                onCheckedChange(!checked)
            }
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.text)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = palette.muted)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = { v ->
                haptic()
                onCheckedChange(v)
            },
        )
    }
}

@Composable
fun CloudoraAccentIconBadge(
    icon: ImageVector,
    role: CloudoraSemanticRole,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val palette = CloudoraTheme.palette
    val accent = palette.roleAccent(role)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = if (palette.isDark) 0.16f else 0.12f))
            .border(0.8.dp, accent.copy(alpha = 0.28f), RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(size * 0.52f))
    }
}

@Composable
fun CloudoraAnimatedProgressBar(
    progress: Float,
    role: CloudoraSemanticRole = CloudoraSemanticRole.NEUTRAL,
    modifier: Modifier = Modifier,
    height: Dp = 6.dp,
) {
    val palette = CloudoraTheme.palette
    val dur = CloudoraTheme.motion.duration(CloudoraMotion.SlowMs)
    val animated by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = dur, easing = FastOutSlowInEasing),
        label = "agentAuroraProgress",
    )
    val fillBrush = remember(palette, role) { palette.roleGradient(role) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(PillShape)
            .background(palette.surface2),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(animated)
                .fillMaxHeight()
                .clip(PillShape)
                .background(fillBrush),
        )
    }
}

@Composable
fun CloudoraEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    role: CloudoraSemanticRole = CloudoraSemanticRole.NEUTRAL,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    CloudoraCard(
        modifier = modifier.fillMaxWidth(),
        role = role,
        emphasis = CloudoraCardEmphasis.STANDARD,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = CloudoraSpacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
        ) {
            CloudoraAccentIconBadge(icon = icon, role = role, size = 48.dp)
            Text(title, style = MaterialTheme.typography.titleMedium, color = palette.text)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            if (!actionText.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                CloudoraButton(text = actionText, variant = ButtonVariant.Secondary, height = 40.dp, onClick = onAction)
            }
        }
    }
}

@Composable
fun CloudoraThemePresetSelector(
    selected: ThemePreset,
    onSelect: (ThemePreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val haptic = rememberCloudoraHaptic()
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        ThemePreset.entries.forEach { preset ->
            val isSelected = preset == selected
            val darkPreview = remember(preset) { resolveCloudoraPalette(isDark = true, preset = preset) }
            val lightPreview = remember(preset) { resolveCloudoraPalette(isDark = false, preset = preset) }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(ControlShape)
                    .clickable {
                        haptic()
                        onSelect(preset)
                    },
                shape = ControlShape,
                color = if (isSelected) palette.surface2 else palette.surface,
                border = BorderStroke(
                    width = if (isSelected) 1.5.dp else 0.8.dp,
                    color = if (isSelected) palette.accent else palette.border,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(8.dp)),
                    ) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxHeight().background(lightPreview.bg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(lightPreview.cloudAccent))
                        }
                        Box(
                            modifier = Modifier.weight(1f).fillMaxHeight().background(darkPreview.bg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(darkPreview.dropAccent))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(darkPreview.cloudAccent))
                        Box(Modifier.size(6.dp).clip(CircleShape).background(darkPreview.dropAccent))
                        Box(Modifier.size(6.dp).clip(CircleShape).background(darkPreview.backupAccent))
                    }
                    Text(
                        text = preset.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) palette.text else palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
