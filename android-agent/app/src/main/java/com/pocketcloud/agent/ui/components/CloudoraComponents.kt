package com.pocketcloud.agent.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pocketcloud.agent.ui.theme.CardShape
import com.pocketcloud.agent.ui.theme.CloudoraSpacing
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import com.pocketcloud.agent.ui.theme.ControlShape
import com.pocketcloud.agent.ui.theme.PillShape
import com.pocketcloud.agent.ui.theme.TabularStyle

enum class ButtonVariant { Primary, Secondary, Ghost, Danger }
enum class StatusTone { Ok, Warn, Danger, Muted, Accent }

@Composable
fun CloudoraButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: ButtonVariant = ButtonVariant.Primary,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    height: Dp = 48.dp,
) {
    val palette = CloudoraTheme.palette
    val alpha = if (enabled) 1f else 0.45f

    when (variant) {
        ButtonVariant.Primary -> {
            Box(
                modifier = modifier
                    .defaultMinSize(minHeight = height)
                    .clip(ControlShape)
                    .background(palette.accentGradient, alpha = alpha)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                    .padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    if (leadingIcon != null) {
                        Icon(leadingIcon, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        ButtonVariant.Secondary -> {
            OutlinedButton(
                onClick = onClick,
                enabled = enabled,
                shape = ControlShape,
                border = BorderStroke(1.dp, palette.border),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = palette.surface2,
                    contentColor = palette.text,
                ),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                modifier = modifier.defaultMinSize(minHeight = height),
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
                shape = ControlShape,
                colors = ButtonDefaults.textButtonColors(contentColor = palette.muted),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                modifier = modifier.defaultMinSize(minHeight = height),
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
                shape = ControlShape,
                border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.4f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = palette.dangerSoft,
                    contentColor = palette.danger,
                ),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.sm),
                modifier = modifier.defaultMinSize(minHeight = height),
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
fun CloudoraCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(CloudoraSpacing.md),
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    Surface(
        modifier = modifier,
        shape = CardShape,
        color = if (elevated) palette.surface2 else palette.surface,
        border = BorderStroke(1.dp, palette.border),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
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
            .border(1.dp, palette.border, PillShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEach { opt ->
            val isSel = opt.value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 38.dp)
                    .clip(PillShape)
                    .background(if (isSel) palette.surface3 else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(opt.value) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt.label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSel) palette.text else palette.muted,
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
    size: Dp = 80.dp,
    strokeWidth: Dp = 8.dp,
    label: String? = null,
) {
    val palette = CloudoraTheme.palette
    val clamped = percent.coerceIn(0, 100)
    val trackColor = palette.surface2
    val activeBrush = when {
        clamped >= 90 -> Brush.linearGradient(listOf(palette.danger, palette.danger))
        clamped >= 75 -> Brush.linearGradient(listOf(palette.warn, palette.warn))
        else -> palette.accentGradient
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
            if (clamped > 0) {
                drawArc(
                    brush = activeBrush,
                    startAngle = -90f,
                    sweepAngle = (clamped / 100f) * 360f,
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
    val clamped = progress.coerceIn(0f, 1f)
    val fillBrush = when (tone) {
        StatusTone.Ok -> Brush.linearGradient(listOf(palette.ok, palette.ok))
        StatusTone.Warn -> Brush.linearGradient(listOf(palette.warn, palette.warn))
        StatusTone.Danger -> Brush.linearGradient(listOf(palette.danger, palette.danger))
        else -> palette.accentGradient
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(PillShape)
            .background(palette.surface2)
            .border(1.dp, palette.border, PillShape),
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
                .size(56.dp)
                .clip(RoundedCornerShape(16.dp))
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
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(PillShape)
                    .background(palette.border),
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
        label = "agentDockEntrance",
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
        label = "agentDockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.55f else if (centerActive) 0.42f else 0.30f,
        animationSpec = tween(durationMillis = 220),
        label = "agentDockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFA5B0D6) else palette.muted

    val leftTint by animateColorAsState(
        targetValue = if (leftActive) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 220),
        label = "agentLeftTint",
    )
    val rightTint by animateColorAsState(
        targetValue = if (rightActive) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 220),
        label = "agentRightTint",
    )

    val dockFillTop = if (palette.isDark) Color(0xEC121833) else Color(0xF0FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFA090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2BFFFFFF) else Color(0xCCD8E2FF)
    val dockAmbientGlow = palette.accent.copy(alpha = if (palette.isDark) 0.16f else 0.10f)
    val violetGlow = Color(0xFFA78BFA)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight)
            .graphicsLayer {
                alpha = entranceProgress
                translationY = (1f - entranceProgress) * 24f
            },
    ) {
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
                path.cubicTo(
                    cx - humpRadius * 1.15f,
                    baseTopY,
                    cx - humpRadius * 0.88f,
                    peakY,
                    cx,
                    peakY,
                )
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

            val strokePath = Path().apply { buildTopContour(this) }
            drawPath(
                path = strokePath,
                color = dockAmbientGlow,
                style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round),
            )
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(dockFillTop, dockFillBottom),
                    startY = peakY,
                    endY = h,
                ),
            )
            drawPath(
                path = strokePath,
                color = dockBorderColor,
                style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
            )
        }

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
                            violetGlow.copy(alpha = glowAlpha * 0.45f),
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
                                violetGlow,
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
