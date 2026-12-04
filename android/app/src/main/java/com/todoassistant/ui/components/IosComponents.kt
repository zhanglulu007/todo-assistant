package com.todoassistant.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBackIos
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle

object TodoMotion {
    val EaseOutQuart = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

    val SnappySpring = spring<Float>(
        dampingRatio = 0.82f,
        stiffness = 500f,
    )

    val SnappySpringDp = spring<Dp>(
        dampingRatio = 0.82f,
        stiffness = 500f,
    )

    val GentleSpring = spring<Float>(
        dampingRatio = 0.88f,
        stiffness = 360f,
    )

    fun <T> smoothTween(durationMillis: Int = 280) = tween<T>(
        durationMillis = durationMillis,
        easing = EaseOutQuart,
    )

    val NavSlideTween = tween<IntOffset>(
        durationMillis = 300,
        easing = EaseOutQuart,
    )

    val NavFadeTween = tween<Float>(
        durationMillis = 220,
        easing = EaseOutQuart,
    )
}

@Composable
fun Modifier.pressScale(
    pressedScale: Float = 0.97f,
    enabled: Boolean = true,
): Modifier {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = TodoMotion.SnappySpring,
        label = "press_scale",
    )
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .pointerInput(enabled) {
            if (!enabled) {
                pressed = false
                return@pointerInput
            }
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    pressed = event.changes.any { it.pressed }
                }
            }
        }
}

@Composable
fun Modifier.pressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.97f,
): Modifier {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = TodoMotion.SnappySpring,
        label = "interaction_press_scale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

@Composable
fun IosGroupedCard(
    modifier: Modifier = Modifier,
    containerColor: Color = TodoTheme.colors.groupedSurface,
    borderColor: Color = TodoTheme.colors.hairline,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(0.5.dp, borderColor),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            content = content,
        )
    }
}

@Composable
fun IosSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    leadingIcon: ImageVector? = null,
    accentColor: Color = TodoTheme.colors.textSecondary,
    badgeContainerColor: Color = TodoTheme.colors.inputFill,
    badgeContentColor: Color = TodoTheme.colors.textSecondary,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                IosBadgePill(
                    text = count.toString(),
                    containerColor = badgeContainerColor,
                    contentColor = badgeContentColor,
                )
            }
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                content = trailing,
            )
        }
    }
}

@Composable
fun IosInsetDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 16.dp,
    endIndent: Dp = 0.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = endIndent),
        thickness = 0.5.dp,
        color = TodoTheme.colors.divider,
    )
}

@Composable
fun IosCircularCheckbox(
    checked: Boolean,
    onCheckedChange: () -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = TodoTheme.colors.accent,
    checkedColor: Color = TodoTheme.colors.success,
    contentDescriptionText: String = if (checked) "已完成" else "标记完成",
) {
    val scale by animateFloatAsState(
        targetValue = if (checked) 1.06f else 1f,
        animationSpec = TodoMotion.SnappySpring,
        label = "checkbox_scale",
    )
    val fillColor by animateColorAsState(
        targetValue = if (checked) checkedColor else Color.Transparent,
        animationSpec = TodoMotion.smoothTween(180),
        label = "checkbox_fill",
    )
    val strokeColor by animateColorAsState(
        targetValue = if (checked) checkedColor else accentColor,
        animationSpec = TodoMotion.smoothTween(180),
        label = "checkbox_stroke",
    )
    val checkScale by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = TodoMotion.SnappySpring,
        label = "checkbox_mark",
    )

    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .semantics { contentDescription = contentDescriptionText }
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { onCheckedChange() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(fillColor)
                .border(width = 2.dp, color = strokeColor, shape = CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checkScale > 0.01f) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = TodoTheme.colors.onSuccess,
                    modifier = Modifier
                        .size(15.dp)
                        .scale(checkScale),
                )
            }
        }
    }
}

@Composable
fun <T> IosSegmentedControl(
    options: List<T>,
    selectedOption: T,
    onSelect: (T) -> Unit,
    labelProvider: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val colors = TodoTheme.colors
    val fontScale = LocalDensity.current.fontScale
    val rawSelectedIndex = options.indexOf(selectedOption)
    val hasValidSelection = rawSelectedIndex >= 0
    val selectedIndex = rawSelectedIndex.coerceAtLeast(0)
    val barHeight = if (fontScale >= 1.3f) 46.dp else 40.dp
    val segmentStyle = if (options.size >= 4 && fontScale >= 1.25f) {
        MaterialTheme.typography.labelMedium
    } else {
        MaterialTheme.typography.labelLarge
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight)
            .clip(RoundedCornerShape(11.dp))
            .background(colors.inputFill)
            .padding(3.dp),
    ) {
        val segmentWidth = maxWidth / options.size
        val thumbOffset by animateDpAsState(
            targetValue = segmentWidth * selectedIndex,
            animationSpec = TodoMotion.SnappySpringDp,
            label = "segment_thumb_offset",
        )

        val haptics = rememberTodoHaptics()
        if (hasValidSelection) {
            Surface(
                modifier = Modifier
                    .offset { IntOffset(thumbOffset.roundToPx(), 0) }
                    .width(segmentWidth)
                    .fillMaxHeight(),
                shape = RoundedCornerShape(8.5.dp),
                color = colors.segmentThumb,
                border = BorderStroke(0.5.dp, colors.hairline),
                shadowElevation = if (colors.isDark) 0.dp else 1.dp,
            ) {}
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .selectableGroup(),
        ) {
            options.forEach { option ->
                val selected = hasValidSelection && option == selectedOption
                val textColor by animateColorAsState(
                    targetValue = when {
                        !enabled -> colors.textDisabled
                        selected -> colors.textPrimary
                        else -> colors.textSecondary
                    },
                    animationSpec = TodoMotion.smoothTween(180),
                    label = "segment_text_color",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.5.dp))
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                // Q2-01: Allow re-selecting current option so manual confirmation registers
                                haptics.segmentTick()
                                onSelect(option)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labelProvider(option),
                        style = segmentStyle.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun IosBadgePill(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = TodoTheme.colors.inputFill,
    contentColor: Color = TodoTheme.colors.textSecondary,
    leadingIcon: ImageVector? = null,
    dotColor: Color? = null,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(999.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (dotColor != null) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            } else if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun IosEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    iconTint: Color = TodoTheme.colors.accent,
    iconContainerColor: Color = TodoTheme.colors.accentContainer,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = TodoTheme.colors
    IosGroupedCard(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(iconContainerColor),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(28.dp),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                textAlign = TextAlign.Center,
            )
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onAction,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun IosPageHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    showBottomDivider: Boolean = false,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 16.dp, top = 14.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val fontScale = LocalDensity.current.fontScale
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = if (fontScale >= 1.3f) {
                        MaterialTheme.typography.headlineMedium
                    } else {
                        MaterialTheme.typography.headlineLarge
                    },
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = if (actions != null) 8.dp else 0.dp),
                )
                if (actions != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        content = actions,
                    )
                }
            }
            if (subtitle != null) {
                subtitle()
            }
        }
        if (showBottomDivider) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.divider)
        }
    }
}

@Composable
fun CircularTimerRing(
    progress: Float,
    isOverdue: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 76.dp,
    strokeWidth: Dp = 6.dp,
    activeColor: Color = TodoTheme.colors.warning,
    overdueColor: Color = TodoTheme.colors.danger,
    trackColor: Color = TodoTheme.colors.inputFill,
    centerContent: @Composable () -> Unit = {},
) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 650, easing = TodoMotion.EaseOutQuart),
        label = "timer_ring_progress",
    )
    val ringColor by animateColorAsState(
        targetValue = if (isOverdue) overdueColor else activeColor,
        animationSpec = TodoMotion.smoothTween(260),
        label = "timer_ring_color",
    )

    val pulseAlpha = if (isOverdue) {
        val infiniteTransition = rememberInfiniteTransition(label = "timer_overdue_pulse")
        val alpha by infiniteTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = TodoMotion.EaseOutQuart),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "timer_overdue_alpha",
        )
        alpha
    } else {
        1f
    }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size)) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            val topLeft = Offset(inset, inset)

            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )

            val sweep = if (isOverdue) 360f else (360f * animatedProgress).coerceIn(0f, 360f)
            if (sweep > 0.5f) {
                drawArc(
                    color = ringColor.copy(alpha = pulseAlpha),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        centerContent()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun IosNumericStepper(
    textValue: String,
    onTextChange: (String) -> Unit,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
    unitLabel: String? = null,
    decrementEnabled: Boolean = true,
    incrementEnabled: Boolean = true,
    onLongDecrement: (() -> Unit)? = null,
    onLongIncrement: (() -> Unit)? = null,
    onDone: () -> Unit = {},
) {
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var isFocused by remember { mutableStateOf(false) }
    var tfv by remember { mutableStateOf(TextFieldValue(textValue, TextRange(textValue.length))) }
    if (tfv.text != textValue) {
        tfv = TextFieldValue(textValue, TextRange(textValue.length))
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.inputFill)
            .border(
                width = if (isFocused) 1.2.dp else 0.5.dp,
                color = if (isFocused) colors.accent else colors.hairline,
                shape = RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(36.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (decrementEnabled) colors.groupedSurface else Color.Transparent)
                .combinedClickable(
                    enabled = decrementEnabled,
                    onClick = {
                        haptics.segmentTick()
                        onDecrement()
                    },
                    onLongClick = {
                        haptics.segmentTick()
                        (onLongDecrement ?: onDecrement)()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Remove,
                contentDescription = "减少",
                tint = if (decrementEnabled) colors.textPrimary else colors.textDisabled,
                modifier = Modifier.size(18.dp),
            )
        }

        Row(
            modifier = Modifier
                .width(if (unitLabel != null) 78.dp else 56.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (isFocused) colors.groupedSurface else Color.Transparent)
                .border(
                    width = if (isFocused) 1.dp else 0.5.dp,
                    color = if (isFocused) colors.accent else colors.hairline.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(8.dp),
                )
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            BasicTextField(
                value = tfv,
                onValueChange = { next ->
                    val filtered = next.text.filter { it.isDigit() }.take(4)
                    tfv = next.copy(
                        text = filtered,
                        selection = TextRange(
                            next.selection.start.coerceAtMost(filtered.length),
                            next.selection.end.coerceAtMost(filtered.length),
                        ),
                    )
                    onTextChange(filtered)
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium.tnumTextStyle().copy(
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.SemiBold,
                ),
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        onDone()
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { fs ->
                        isFocused = fs.isFocused
                        if (fs.isFocused) {
                            tfv = tfv.copy(selection = TextRange(0, tfv.text.length))
                        }
                    },
            )
            if (unitLabel != null) {
                Text(
                    text = unitLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
        }

        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(36.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(if (incrementEnabled) colors.groupedSurface else Color.Transparent)
                .combinedClickable(
                    enabled = incrementEnabled,
                    onClick = {
                        haptics.segmentTick()
                        onIncrement()
                    },
                    onLongClick = {
                        haptics.segmentTick()
                        (onLongIncrement ?: onIncrement)()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "增加",
                tint = if (incrementEnabled) colors.textPrimary else colors.textDisabled,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Uniform iOS-style top navigation bar for all secondary pages (`02-交互与易用性改造.md` §2.5).
 * Left: "‹ ParentLabel" button; Center: compact title; Right: optional action(s).
 */
@Composable
fun IosSubPageTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    parentLabel: String = "返回",
    showBottomDivider: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .statusBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 8.dp),
        ) {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBackIos,
                    contentDescription = parentLabel,
                    tint = colors.accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = parentLabel,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.accent,
                    maxLines = 1,
                )
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 92.dp),
            )

            if (actions != null) {
                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    content = actions,
                )
            }
        }
        if (showBottomDivider) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.divider)
        }
    }
}

enum class GroupedPosition {
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM,
}

fun groupedPositionOf(index: Int, count: Int): GroupedPosition = when {
    count <= 1 -> GroupedPosition.SINGLE
    index == 0 -> GroupedPosition.TOP
    index >= count - 1 -> GroupedPosition.BOTTOM
    else -> GroupedPosition.MIDDLE
}

fun groupedItemShape(position: GroupedPosition, radius: Dp = 16.dp): Shape = when (position) {
    GroupedPosition.SINGLE -> RoundedCornerShape(radius)
    GroupedPosition.TOP -> RoundedCornerShape(topStart = radius, topEnd = radius)
    GroupedPosition.MIDDLE -> RoundedCornerShape(0.dp)
    GroupedPosition.BOTTOM -> RoundedCornerShape(bottomStart = radius, bottomEnd = radius)
}

/**
 * Placeholder shimmer skeleton row shown while `isLoaded == false` (U-16).
 */
@Composable
fun IosSkeletonRow(
    position: GroupedPosition = GroupedPosition.SINGLE,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val infiniteTransition = rememberInfiniteTransition(label = "skeleton_pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.72f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = TodoMotion.EaseOutQuart),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeleton_alpha",
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = groupedItemShape(position),
        color = colors.groupedSurface,
        border = BorderStroke(0.5.dp, colors.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(colors.inputFill.copy(alpha = alpha)),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.68f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.inputFill.copy(alpha = alpha)),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.38f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(colors.inputFill.copy(alpha = alpha * 0.8f)),
                )
            }
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.inputFill.copy(alpha = alpha)),
            )
        }
    }
}
