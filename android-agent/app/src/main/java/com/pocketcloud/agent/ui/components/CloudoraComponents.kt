package com.pocketcloud.agent.ui.components

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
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

/**
 * Mathematically symmetrical, C1-continuous convex upward dome silhouette for the Cloudora curved dock.
 * Shared across shadow, clipping, fill, and upper contour stroke so all layers align identically.
 */
class CloudoraCurvedDockShape(
    private val humpHeight: Dp = 28.dp,
    private val shoulderSpan: Dp = 76.dp,
    private val peakInset: Dp = 2.dp,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val path = Path()
        with(density) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val baseTopY = humpHeight.toPx()
            val peakY = peakInset.toPx()
            val span = shoulderSpan.toPx().coerceAtMost(cx * 0.85f)
            val c1Offset = span * 0.70f
            val c2Offset = span * 0.46f

            path.moveTo(0f, baseTopY)
            path.lineTo((cx - span).coerceAtLeast(0f), baseTopY)
            path.cubicTo(cx - c1Offset, baseTopY, cx - c2Offset, peakY, cx, peakY)
            path.cubicTo(cx + c2Offset, peakY, cx + c1Offset, baseTopY, (cx + span).coerceAtMost(w), baseTopY)
            path.lineTo(w, baseTopY)
            path.lineTo(w, h)
            path.lineTo(0f, h)
            path.close()
        }
        return Outline.Generic(path)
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
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val activeSlot = when {
        leftActive -> 0
        centerActive -> 1
        rightActive -> 2
        else -> 0
    }

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val entranceProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 240, easing = FastOutSlowInEasing),
        label = "agentDockEntrance",
    )

    val crownPos = remember { Animatable(activeSlot.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    LaunchedEffect(activeSlot) {
        if (!isDragging) {
            crownPos.animateTo(
                targetValue = activeSlot.toFloat(),
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            )
        }
    }

    var lastTapMs by remember { mutableLongStateOf(0L) }
    fun selectSlot(slot: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTapMs < 180L) return
        lastTapMs = now
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        when (slot) {
            0 -> onLeftClick()
            1 -> onCenterClick()
            2 -> onRightClick()
        }
    }

    val navInsetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val baseBarHeight = 66.dp
    val humpHeight = 28.dp
    val shoulderSpan = 76.dp
    val peakInset = 2.dp
    val totalHeight = baseBarHeight + humpHeight + navInsetBottom
    val dockShape = remember { CloudoraCurvedDockShape(humpHeight, shoulderSpan, peakInset) }

    val centerInteraction = remember { MutableInteractionSource() }
    val centerPressed by centerInteraction.collectIsPressedAsState()
    val centerProximity = (1f - abs(crownPos.value - 1f)).coerceIn(0f, 1f)
    val leftProximity = (1f - abs(crownPos.value - 0f)).coerceIn(0f, 1f)
    val rightProximity = (1f - abs(crownPos.value - 2f)).coerceIn(0f, 1f)

    val centerScale by animateFloatAsState(
        targetValue = if (centerPressed) 0.91f else (0.97f + 0.08f * centerProximity),
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "agentDockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.58f else (0.24f + 0.24f * centerProximity),
        animationSpec = tween(durationMillis = 200),
        label = "agentDockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFA5B0D6) else palette.muted

    val leftTint by animateColorAsState(
        targetValue = if (leftProximity > 0.5f) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 200),
        label = "agentLeftTint",
    )
    val rightTint by animateColorAsState(
        targetValue = if (rightProximity > 0.5f) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 200),
        label = "agentRightTint",
    )

    val dockFillTop = if (palette.isDark) Color(0xEE121833) else Color(0xF2FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFC090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2EFFFFFF) else Color(0xCCD8E2FF)
    val violetGlow = Color(0xFFA78BFA)
    val dragStepPx = with(density) { 88.dp.toPx() }
    val wheelRadiusPx = with(density) { 220.dp.toPx() }
    val arcShiftPx = with(density) { 18.dp.toPx() }
    val stepAngleRad = (22.0 * PI / 180.0)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight)
            .graphicsLayer {
                alpha = entranceProgress
                translationY = (1f - entranceProgress) * 24f
            }
            .pointerInput(activeSlot) {
                val velocityTracker = VelocityTracker()
                var lastTickSlot = crownPos.value.roundToInt().coerceIn(0, 2)
                detectHorizontalDragGestures(
                    onDragStart = {
                        isDragging = true
                        velocityTracker.resetTracking()
                        lastTickSlot = crownPos.value.roundToInt().coerceIn(0, 2)
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        val next = (crownPos.value - dragAmount / dragStepPx).coerceIn(-0.28f, 2.28f)
                        val tickSlot = next.roundToInt().coerceIn(0, 2)
                        if (tickSlot != lastTickSlot) {
                            lastTickSlot = tickSlot
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        scope.launch { crownPos.snapTo(next) }
                    },
                    onDragEnd = {
                        isDragging = false
                        val vx = velocityTracker.calculateVelocity().x
                        val angularVel = -vx / dragStepPx
                        val projected = (crownPos.value + angularVel * 0.14f).coerceIn(0f, 2f)
                        val targetSlot = projected.roundToInt().coerceIn(0, 2)
                        scope.launch {
                            crownPos.animateTo(
                                targetValue = targetSlot.toFloat(),
                                initialVelocity = angularVel,
                                animationSpec = spring(
                                    dampingRatio = 0.72f,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                            )
                        }
                        selectSlot(targetSlot)
                    },
                    onDragCancel = {
                        isDragging = false
                        scope.launch {
                            crownPos.animateTo(
                                targetValue = activeSlot.toFloat(),
                                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                            )
                        }
                    },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 16.dp,
                    shape = dockShape,
                    ambientColor = palette.accent.copy(alpha = 0.28f),
                    spotColor = palette.accent2.copy(alpha = 0.24f),
                )
                .clip(dockShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(dockFillTop, dockFillBottom),
                    ),
                )
                .drawWithCache {
                    val w = size.width
                    val cx = w / 2f
                    val baseTopY = humpHeight.toPx()
                    val peakY = peakInset.toPx()
                    val span = shoulderSpan.toPx().coerceAtMost(cx * 0.85f)
                    val c1Offset = span * 0.70f
                    val c2Offset = span * 0.46f
                    val contour = Path().apply {
                        moveTo(0f, baseTopY)
                        lineTo((cx - span).coerceAtLeast(0f), baseTopY)
                        cubicTo(cx - c1Offset, baseTopY, cx - c2Offset, peakY, cx, peakY)
                        cubicTo(cx + c2Offset, peakY, cx + c1Offset, baseTopY, (cx + span).coerceAtMost(w), baseTopY)
                        lineTo(w, baseTopY)
                    }
                    onDrawWithContent {
                        drawContent()
                        drawPath(
                            path = contour,
                            color = dockBorderColor,
                            style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                },
        )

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
                        .graphicsLayer {
                            val delta = 0f - crownPos.value
                            val theta = delta * stepAngleRad
                            val s = 0.86f + 0.24f * leftProximity
                            scaleX = s
                            scaleY = s
                            alpha = 0.52f + 0.48f * leftProximity
                            translationX = (sin(theta) * arcShiftPx).toFloat()
                            translationY = ((1.0 - cos(theta)) * wheelRadiusPx).toFloat()
                            rotationZ = delta * 14f
                        }
                        .clip(RoundedCornerShape(16.dp))
                        .semantics {
                            contentDescription = leftLabel
                            selected = leftActive
                        }
                        .clickable(role = Role.Tab) { selectSlot(0) }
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
                            .size(width = (18f * leftProximity).dp, height = 3.dp)
                            .clip(CircleShape)
                            .background(if (leftProximity > 0.35f) palette.accent2 else Color.Transparent),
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
                        .graphicsLayer {
                            val delta = 2f - crownPos.value
                            val theta = delta * stepAngleRad
                            val s = 0.86f + 0.24f * rightProximity
                            scaleX = s
                            scaleY = s
                            alpha = 0.52f + 0.48f * rightProximity
                            translationX = (sin(theta) * arcShiftPx).toFloat()
                            translationY = ((1.0 - cos(theta)) * wheelRadiusPx).toFloat()
                            rotationZ = delta * 14f
                        }
                        .clip(RoundedCornerShape(16.dp))
                        .semantics {
                            contentDescription = rightLabel
                            selected = rightActive
                        }
                        .clickable(role = Role.Tab) { selectSlot(2) }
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
                            .size(width = (18f * rightProximity).dp, height = 3.dp)
                            .clip(CircleShape)
                            .background(if (rightProximity > 0.35f) palette.accent2 else Color.Transparent),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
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
                    .semantics {
                        contentDescription = centerLabel
                        selected = centerActive
                    }
                    .clickable(
                        interactionSource = centerInteraction,
                        indication = null,
                        role = Role.Button,
                    ) { selectSlot(1) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = centerIcon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier
                        .size(26.dp)
                        .graphicsLayer {
                            rotationZ = (1f - crownPos.value) * 14f
                        },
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

@Composable
fun CloudoraCurvedDock(
    items: List<DockWheelItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    config: RotaryWheelConfig = RotaryWheelConfig(),
) {
    if (items.isEmpty()) return
    val palette = CloudoraTheme.palette
    val haptics = LocalHapticFeedback.current
    val view = LocalView.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    val n = items.size
    val activeIdx = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val entranceProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 240, easing = FastOutSlowInEasing),
        label = "agentDockEntrance",
    )

    val wheelPos = remember { Animatable(activeIdx.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    LaunchedEffect(activeIdx) {
        if (!isDragging && wheelPos.value.roundToInt().coerceIn(0, n - 1) != activeIdx) {
            if (reducedMotion) {
                wheelPos.snapTo(activeIdx.toFloat())
            } else {
                wheelPos.animateTo(
                    targetValue = activeIdx.toFloat(),
                    animationSpec = spring(
                        dampingRatio = config.snapDampingRatio,
                        stiffness = config.snapStiffness,
                    ),
                )
            }
        }
    }

    var lastTickMs by remember { mutableLongStateOf(0L) }
    fun fireDetentTick() {
        if (!config.hapticsEnabled) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTickMs < config.detentCooldownMs) return
        lastTickMs = now
        val ok = view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (!ok) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun fireConfirmHaptic() {
        if (!config.hapticsEnabled) return
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        val ok = view.performHapticFeedback(code)
        if (!ok) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    var lastTapMs by remember { mutableLongStateOf(0L) }
    fun selectDestination(idx: Int) {
        val clamped = idx.coerceIn(0, n - 1)
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTapMs < 180L) return
        lastTapMs = now
        scope.launch {
            if (reducedMotion) {
                wheelPos.snapTo(clamped.toFloat())
            } else {
                wheelPos.animateTo(
                    targetValue = clamped.toFloat(),
                    animationSpec = spring(
                        dampingRatio = config.snapDampingRatio,
                        stiffness = config.snapStiffness,
                    ),
                )
            }
            fireConfirmHaptic()
            onSelect(items[clamped].id)
        }
    }

    val navInsetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val baseBarHeight = 68.dp
    val humpHeight = 28.dp
    val shoulderSpan = 76.dp
    val peakInset = 2.dp
    val totalHeight = baseBarHeight + humpHeight + navInsetBottom
    val dockShape = remember { CloudoraCurvedDockShape(humpHeight, shoulderSpan, peakInset) }

    val previewIdx = wheelPos.value.roundToInt().coerceIn(0, n - 1)
    val centerItem = items[previewIdx]
    val deltaCenter = previewIdx - wheelPos.value
    val centerProximity = (1f - abs(deltaCenter)).coerceIn(0f, 1f)

    val centerInteraction = remember { MutableInteractionSource() }
    val centerPressed by centerInteraction.collectIsPressedAsState()
    val centerScale by animateFloatAsState(
        targetValue = if (centerPressed) 0.91f else (0.96f + 0.08f * centerProximity),
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "agentDockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.60f else (0.30f + 0.22f * centerProximity),
        animationSpec = tween(durationMillis = 180),
        label = "agentDockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFAAB4DB) else palette.muted

    val dockFillTop = if (palette.isDark) Color(0xEE121833) else Color(0xF2FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFA090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2EFFFFFF) else Color(0xCCD8E2FF)
    val violetGlow = Color(0xFFA78BFA)

    val dragStepPx = with(density) { config.dragSensitivityDp.toPx() }
    val virtualWheelDropPx = with(density) { 180.dp.toPx() }
    val centerDeadzonePx = with(density) { 48.dp.toPx() }
    val detentAngleRad = (16.0 * PI / 180.0)
    val arcDropMaxPx = with(density) { 18.dp.toPx() }
    val arcShiftMaxPx = with(density) { 5.dp.toPx() }
    val arcStepAngleRad = (14.0 * PI / 180.0)

    val leftCount = n / 2
    val leftIndices = (0 until leftCount).toList()
    val rightIndices = (leftCount until n).toList()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(totalHeight)
            .graphicsLayer {
                alpha = entranceProgress
                translationY = (1f - entranceProgress) * 24f
            }
            .pointerInput(n, activeIdx) {
                val wheelCx = size.width / 2f
                val wheelCy = size.height + virtualWheelDropPx
                val velocityTracker = VelocityTracker()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var prevPos = down.position
                    val dragStart = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                        change.consume()
                        prevPos = change.position
                    }
                    if (dragStart != null) {
                        isDragging = true
                        velocityTracker.resetTracking()
                        velocityTracker.addPosition(dragStart.uptimeMillis, dragStart.position)
                        var lastDetent = wheelPos.value.roundToInt().coerceIn(0, n - 1)
                        val completed = drag(dragStart.id) { change ->
                            val curPos = change.position
                            val dx = curPos.x - prevPos.x
                            velocityTracker.addPosition(change.uptimeMillis, curPos)

                            val dist = hypot((curPos.x - wheelCx).toDouble(), (curPos.y - wheelCy).toDouble())
                            val deltaDetent = if (dist < centerDeadzonePx) {
                                dx / dragStepPx
                            } else {
                                val prevAngle = atan2((prevPos.y - wheelCy).toDouble(), (prevPos.x - wheelCx).toDouble())
                                val curAngle = atan2((curPos.y - wheelCy).toDouble(), (curPos.x - wheelCx).toDouble())
                                val dAngle = atan2(sin(curAngle - prevAngle), cos(curAngle - prevAngle))
                                (dAngle / detentAngleRad).toFloat()
                            }
                            prevPos = curPos
                            change.consume()

                            val next = (wheelPos.value + deltaDetent).coerceIn(-0.25f, (n - 1) + 0.25f)
                            val curDetent = next.roundToInt().coerceIn(0, n - 1)
                            if (curDetent != lastDetent) {
                                lastDetent = curDetent
                                fireDetentTick()
                            }
                            scope.launch { wheelPos.snapTo(next) }
                        }

                        if (completed) {
                            val vx = velocityTracker.calculateVelocity().x
                            val velDetents = vx / dragStepPx
                            val projected = (wheelPos.value + velDetents * config.velocityInertiaFactor).coerceIn(0f, (n - 1).toFloat())
                            val targetIdx = projected.roundToInt().coerceIn(0, n - 1)
                            scope.launch {
                                if (reducedMotion) {
                                    wheelPos.snapTo(targetIdx.toFloat())
                                } else {
                                    wheelPos.animateTo(
                                        targetValue = targetIdx.toFloat(),
                                        initialVelocity = velDetents,
                                        animationSpec = spring(
                                            dampingRatio = config.snapDampingRatio,
                                            stiffness = config.snapStiffness,
                                        ),
                                    )
                                }
                                isDragging = false
                                fireConfirmHaptic()
                                onSelect(items[targetIdx].id)
                            }
                        } else {
                            scope.launch {
                                if (reducedMotion) {
                                    wheelPos.snapTo(activeIdx.toFloat())
                                } else {
                                    wheelPos.animateTo(
                                        targetValue = activeIdx.toFloat(),
                                        animationSpec = spring(
                                            dampingRatio = config.snapDampingRatio,
                                            stiffness = config.snapStiffness,
                                        ),
                                    )
                                }
                                isDragging = false
                            }
                        }
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 16.dp,
                    shape = dockShape,
                    ambientColor = palette.accent.copy(alpha = 0.28f),
                    spotColor = palette.accent2.copy(alpha = 0.24f),
                )
                .clip(dockShape)
                .background(Brush.verticalGradient(colors = listOf(dockFillTop, dockFillBottom)))
                .drawWithCache {
                    val w = size.width
                    val cx = w / 2f
                    val baseTopY = humpHeight.toPx()
                    val peakY = peakInset.toPx()
                    val span = shoulderSpan.toPx().coerceAtMost(cx * 0.85f)
                    val c1Offset = span * 0.70f
                    val c2Offset = span * 0.46f
                    val contour = Path().apply {
                        moveTo(0f, baseTopY)
                        lineTo((cx - span).coerceAtLeast(0f), baseTopY)
                        cubicTo(cx - c1Offset, baseTopY, cx - c2Offset, peakY, cx, peakY)
                        cubicTo(cx + c2Offset, peakY, cx + c1Offset, baseTopY, (cx + span).coerceAtMost(w), baseTopY)
                        lineTo(w, baseTopY)
                    }
                    onDrawWithContent {
                        drawContent()
                        drawPath(
                            path = contour,
                            color = dockBorderColor,
                            style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(bottom = navInsetBottom)
                .height(baseBarHeight)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun WingSlot(idx: Int, modifier: Modifier) {
                val item = items[idx]
                val delta = idx - wheelPos.value
                val clampedDelta = delta.coerceIn(-2f, 2f)
                val proximity = (1f - abs(delta).coerceAtMost(1f)).coerceIn(0f, 1f)
                val isHighlighted = idx == previewIdx

                Column(
                    modifier = modifier
                        .defaultMinSize(minWidth = 44.dp, minHeight = 48.dp)
                        .graphicsLayer {
                            val theta = clampedDelta * arcStepAngleRad
                            val s = 0.90f + 0.20f * proximity
                            scaleX = s
                            scaleY = s
                            alpha = 0.62f + 0.38f * proximity
                            translationX = (sin(theta) * arcShiftMaxPx).toFloat()
                            translationY = ((1.0 - cos(theta)) * arcDropMaxPx).toFloat()
                            rotationZ = clampedDelta * 7f
                        }
                        .clip(RoundedCornerShape(14.dp))
                        .semantics {
                            contentDescription = item.label
                            selected = item.id == selectedId
                        }
                        .clickable(role = Role.Tab) { selectDestination(idx) }
                        .padding(horizontal = 2.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = if (isHighlighted) activeTint else inactiveTint,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isHighlighted) activeTint else inactiveTint,
                        fontWeight = if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Box(
                        modifier = Modifier
                            .size(width = if (isHighlighted) 14.dp else 0.dp, height = 2.5.dp)
                            .clip(CircleShape)
                            .background(if (isHighlighted) palette.accent2 else Color.Transparent),
                    )
                }
            }

            Row(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                leftIndices.forEach { idx ->
                    WingSlot(idx, Modifier.weight(1f))
                }
            }

            Spacer(modifier = Modifier.width(86.dp))

            Row(
                modifier = Modifier.weight(1.35f).fillMaxHeight(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                rightIndices.forEach { idx ->
                    WingSlot(idx, Modifier.weight(1f))
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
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
                    .semantics {
                        contentDescription = centerItem.label
                        selected = centerItem.id == selectedId
                    }
                    .clickable(
                        interactionSource = centerInteraction,
                        indication = null,
                        role = Role.Button,
                    ) { selectDestination(previewIdx) },
                contentAlignment = Alignment.Center,
            ) {
                AnimatedContent(
                    targetState = centerItem,
                    transitionSpec = {
                        (fadeIn(tween(140)) + scaleIn(tween(140), initialScale = 0.82f))
                            .togetherWith(fadeOut(tween(110)) + scaleOut(tween(110), targetScale = 0.82f))
                    },
                    label = "agentWheelCenterIcon",
                ) { target ->
                    Icon(
                        imageVector = target.icon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier
                            .size(26.dp)
                            .graphicsLayer {
                                rotationZ = deltaCenter * 18f
                            },
                    )
                }
            }
        }
    }
}
