package com.cloudora.client.ui.components

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Search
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cloudora.client.ui.theme.CardShape
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.PillShape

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
        content()
    }
}

@Composable
fun rememberCloudoraBottomBarInset(extraPadding: Dp = 16.dp): Dp {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    val baseInset = if (imeBottom > navBottom) imeBottom else navBottom
    return baseInset + 84.dp + extraPadding
}

@Composable
fun rememberChromeVisibleOnScroll(
    forceVisible: Boolean = false,
    key: Any? = Unit,
    readPosition: () -> Pair<Int, Int>,
): Boolean {
    var visible by remember(key) { mutableStateOf(true) }
    LaunchedEffect(key) {
        var prevIdx = 0
        var prevOff = 0
        snapshotFlow(readPosition).collect { (idx, off) ->
            if (idx == 0 && off <= 24) {
                visible = true
                prevIdx = idx
                prevOff = off
            } else {
                val movedDown = idx > prevIdx || (idx == prevIdx && off > prevOff + 20)
                val movedUp = idx < prevIdx || (idx == prevIdx && off < prevOff - 20)
                if (movedDown) {
                    visible = false
                    prevIdx = idx
                    prevOff = off
                } else if (movedUp) {
                    visible = true
                    prevIdx = idx
                    prevOff = off
                }
            }
        }
    }
    return forceVisible || visible
}

@Composable
fun rememberChromeVisibleOnScroll(
    gridState: LazyGridState,
    forceVisible: Boolean = false,
    key: Any? = Unit,
): Boolean = rememberChromeVisibleOnScroll(
    forceVisible = forceVisible,
    key = key,
    readPosition = { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset },
)

@Composable
fun rememberChromeVisibleOnScroll(
    listState: LazyListState,
    forceVisible: Boolean = false,
    key: Any? = Unit,
): Boolean = rememberChromeVisibleOnScroll(
    forceVisible = forceVisible,
    key = key,
    readPosition = { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset },
)

@Composable
fun BoxScope.SamsungGalleryTopFadeScrim(
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
) {
    val palette = CloudoraTheme.palette
    Box(
        modifier = modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    0.0f to palette.bg.copy(alpha = 0.84f),
                    0.55f to palette.bg.copy(alpha = 0.36f),
                    1.0f to Color.Transparent,
                )
            ),
    )
}

@Composable
fun BoxScope.SamsungGalleryTopOverlay(
    visible: Boolean,
    onMeasuredHeightPx: (Int) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = CloudoraTheme.palette
    SamsungGalleryTopFadeScrim()
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(
            initialOffsetY = { -it / 2 },
            animationSpec = tween(220, easing = FastOutSlowInEasing),
        ) + fadeIn(tween(180)),
        exit = slideOutVertically(
            targetOffsetY = { -it / 2 },
            animationSpec = tween(190, easing = FastOutSlowInEasing),
        ) + fadeOut(tween(140)),
        modifier = modifier.align(Alignment.TopCenter).fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { size ->
                    if (size.height > 0) onMeasuredHeightPx(size.height)
                }
                .background(
                    Brush.verticalGradient(
                        0.0f to palette.bg.copy(alpha = 0.96f),
                        0.72f to palette.bg.copy(alpha = 0.85f),
                        0.90f to palette.bg.copy(alpha = 0.42f),
                        1.0f to Color.Transparent,
                    )
                )
                .padding(bottom = 12.dp),
            content = content,
        )
    }
}

@Composable
fun CloudoraBottomNav(
    items: List<DockWheelItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    searchTabId: Int = 3,
    searchQuery: String = "",
    onSearchQueryChange: ((String) -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    val navItems = remember(items, searchTabId) { items.filter { it.id != searchTabId } }
    val searchItem = remember(items, searchTabId) { items.firstOrNull { it.id == searchTabId } }
    val searchExpanded = selectedId == searchTabId && onSearchQueryChange != null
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

    LaunchedEffect(searchExpanded) {
        if (searchExpanded) {
            delay(110)
            runCatching { searchFocusRequester.requestFocus() }
            keyboardController?.show()
        } else {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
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
        AnimatedContent(
            targetState = searchExpanded,
            transitionSpec = {
                if (targetState) {
                    (expandHorizontally(
                        expandFrom = Alignment.End,
                        animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow),
                    ) + fadeIn(tween(180))) togetherWith (shrinkHorizontally(
                        shrinkTowards = Alignment.Start,
                        animationSpec = tween(140),
                    ) + fadeOut(tween(120)))
                } else {
                    (expandHorizontally(
                        expandFrom = Alignment.Start,
                        animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow),
                    ) + fadeIn(tween(180))) togetherWith (shrinkHorizontally(
                        shrinkTowards = Alignment.End,
                        animationSpec = tween(150),
                    ) + fadeOut(tween(120)))
                }.using(SizeTransform(clip = false))
            },
            label = "dyIslandMorph",
        ) { expanded ->
            if (expanded) {
                // Morph into Dynamic Island Live Search Bar
                Surface(
                    shape = islandShape,
                    color = palette.glassElevated,
                    border = BorderStroke(1.2.dp, islandBorder),
                    shadowElevation = 18.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .height(58.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(islandSheen)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(palette.accentSoft)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    focusManager.clearFocus(force = true)
                                    keyboardController?.hide()
                                    onSelect(navItems.firstOrNull()?.id ?: 0)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ArrowBack,
                                contentDescription = "Back to dock",
                                tint = palette.text,
                                modifier = Modifier.size(19.dp),
                            )
                        }

                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = palette.muted,
                            modifier = Modifier.size(19.dp),
                        )

                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = "Search photos, 2026-08, videos…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { onSearchQueryChange?.invoke(it) },
                                singleLine = true,
                                cursorBrush = SolidColor(palette.accent),
                                textStyle = TextStyle(
                                    color = palette.text,
                                    fontSize = MaterialTheme.typography.bodyMedium.fontSize,
                                    fontWeight = FontWeight.Medium,
                                ),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(
                                    onSearch = {
                                        focusManager.clearFocus(force = true)
                                        keyboardController?.hide()
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(searchFocusRequester),
                            )
                        }

                        if (searchQuery.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(palette.accentSoft)
                                    .clickable { onSearchQueryChange?.invoke("") },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Clear search",
                                    tint = palette.text,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            } else {
                // Floating Dynamic Island Dock + Paired Search Orb
                Row(
                    modifier = Modifier.widthIn(max = 520.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = islandShape,
                        color = palette.glassSurface,
                        border = BorderStroke(1.2.dp, islandBorder),
                        shadowElevation = 18.dp,
                        modifier = Modifier
                            .weight(1f)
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
                            navItems.forEach { item ->
                                val isSelected = item.id == selectedId
                                val tabInteraction = remember { MutableInteractionSource() }
                                val tabPressScale = rememberOneUiPressScale(tabInteraction, pressedScale = 0.93f)
                                val sectionAccent = when (item.id) {
                                    0 -> palette.photosAccent
                                    1 -> palette.storageAccent
                                    2 -> palette.aiAccent
                                    else -> palette.cloudAccent
                                }
                                val pillBg by animateColorAsState(
                                    targetValue = if (isSelected) sectionAccent.copy(alpha = 0.16f) else Color.Transparent,
                                    animationSpec = tween(CloudoraTheme.motion.duration(180)),
                                    label = "islandPillBg",
                                )
                                val iconTint by animateColorAsState(
                                    targetValue = if (isSelected) sectionAccent else palette.muted,
                                    animationSpec = tween(CloudoraTheme.motion.duration(180)),
                                    label = "islandIconTint",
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

                    if (searchItem != null) {
                        val isSearchSelected = selectedId == searchItem.id
                        val searchInteraction = remember { MutableInteractionSource() }
                        val searchPressScale = rememberOneUiPressScale(searchInteraction, pressedScale = 0.92f)
                        Surface(
                            shape = CircleShape,
                            color = if (isSearchSelected) palette.accent else palette.glassSurface,
                            border = BorderStroke(1.2.dp, islandBorder),
                            shadowElevation = 14.dp,
                            modifier = Modifier
                                .size(60.dp)
                                .graphicsLayer {
                                    scaleX = searchPressScale
                                    scaleY = searchPressScale
                                }
                                .clip(CircleShape)
                                .semantics {
                                    contentDescription = searchItem.label
                                    selected = isSearchSelected
                                }
                                .clickable(
                                    interactionSource = searchInteraction,
                                    indication = null,
                                    role = Role.Tab,
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(searchItem.id)
                                },
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .then(if (!isSearchSelected) Modifier.background(islandSheen) else Modifier),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = searchItem.icon,
                                    contentDescription = searchItem.label,
                                    tint = if (isSearchSelected) palette.onAccent else palette.text,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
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
    val borderColor = if (elevated) palette.highlightBorder else palette.border
    val bg = if (elevated) palette.glassElevated else palette.surface
    val interactionSource = remember { MutableInteractionSource() }
    val pressScale = if (onClick != null) rememberOneUiPressScale(interactionSource, pressedScale = 0.978f) else 1f
    Surface(
        shape = CardShape,
        color = bg,
        border = BorderStroke(0.8.dp, borderColor),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .then(
                if (onClick != null) {
                    Modifier.clip(CardShape).clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                } else Modifier
            ),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content,
        )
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
    val clamped by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "glassProgress",
    )
    val fillBrush = remember(palette) { palette.accentGradient }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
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
            shape = RoundedCornerShape(28.dp),
            color = palette.surface,
            border = BorderStroke(0.8.dp, palette.highlightBorder),
            shadowElevation = 18.dp,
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
 * Mathematically symmetrical, C1-continuous cubic BÃ©zier silhouette for the Cloudora curved dock.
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
        label = "dockEntrance",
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
    val humpHeight = 26.dp
    val shoulderSpan = 74.dp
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
        label = "dockCenterScale",
    )
    val glowAlpha by animateFloatAsState(
        targetValue = if (centerPressed) 0.60f else (0.30f + 0.22f * centerProximity),
        animationSpec = tween(durationMillis = 180),
        label = "dockCenterGlow",
    )

    val activeTint = if (palette.isDark) Color(0xFFF8FAFC) else palette.accent
    val inactiveTint = if (palette.isDark) Color(0xFFAAB4DB) else palette.muted

    val dockFillTop = if (palette.isDark) Color(0xEE121833) else Color(0xF2FFFFFF)
    val dockFillBottom = if (palette.isDark) Color(0xFA090D1E) else Color(0xF7F1F5FF)
    val dockBorderColor = if (palette.isDark) Color(0x2EFFFFFF) else Color(0xCCD8E2FF)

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
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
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
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = if (isHighlighted) activeTint else inactiveTint,
                        modifier = Modifier.size(21.dp),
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
                modifier = Modifier.weight(1f).fillMaxHeight(),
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
                    label = "wheelCenterIcon",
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
            color = palette.secondary,
        )
        drawRoundRect(
            color = palette.accent.copy(alpha = 0.88f),
            topLeft = Offset(w * 0.10f, h * 0.34f),
            size = Size(w * 0.80f, h * 0.48f),
            cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
        )
    }
}
