package com.cloudora.client.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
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

/**
 * Mathematically symmetrical, C1-continuous cubic Bézier silhouette for the Cloudora curved dock.
 * Shared across shadow, clipping, fill, and upper contour stroke so all layers align identically.
 */
class CloudoraCurvedDockShape(
    private val humpHeight: Dp = 26.dp,
    private val shoulderSpan: Dp = 74.dp,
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
        label = "dockEntrance",
    )

    // Watch-crown rotary interpolation state (0f = Left, 1f = Center, 2f = Right)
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
    val humpHeight = 26.dp
    val shoulderSpan = 74.dp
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
        label = "dockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.58f else (0.24f + 0.24f * centerProximity),
        animationSpec = tween(durationMillis = 200),
        label = "dockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFA5B0D6) else palette.muted

    val leftTint by animateColorAsState(
        targetValue = if (leftProximity > 0.5f) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 200),
        label = "leftIconTint",
    )
    val rightTint by animateColorAsState(
        targetValue = if (rightProximity > 0.5f) activeTint else inactiveTint,
        animationSpec = tween(durationMillis = 200),
        label = "rightIconTint",
    )

    val dockFillTop = if (palette.isDark) Color(0xEE121833) else Color(0xF2FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFC090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2EFFFFFF) else Color(0xCCD8E2FF)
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
                        // Swipe left rotates wheel forward (0 -> 1 -> 2); swipe right rotates backward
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
        // Unified Shape-backed dock surface: shadow, clip, fill, and upper contour stroke share identical geometry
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

        // Left & Right permanent dock controls with Watch-Crown interpolation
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

        // Raised Central Glowing Circular Action Button precisely centered inside the semicircular hump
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
