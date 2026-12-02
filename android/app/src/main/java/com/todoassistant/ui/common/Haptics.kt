package com.todoassistant.ui.common

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role

/**
 * Global haptics preference CompositionLocal (`02-交互与易用性改造.md` §2.2).
 */
val LocalHapticsEnabled = compositionLocalOf { true }

enum class TodoHapticKind {
    /** Checking off a task or recording finished. */
    CONFIRM,
    /** Swipe crossing action threshold. */
    GESTURE_THRESHOLD,
    /** Starting a timer, +10m extend, recording start. */
    CONTEXT_CLICK,
    /** Segmented control switch, chip select, wheel picker tick. */
    SEGMENT_TICK,
    /** Context menu / long press. */
    LONG_PRESS,
    /** Destructive confirm or action error. */
    REJECT,
}

@Stable
class TodoHaptics(
    private val view: View,
    private val enabled: Boolean,
) {
    fun perform(kind: TodoHapticKind) {
        if (!enabled) return
        val constant = when (kind) {
            TodoHapticKind.CONFIRM -> HapticFeedbackConstants.CONFIRM
            TodoHapticKind.GESTURE_THRESHOLD -> HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            TodoHapticKind.CONTEXT_CLICK -> HapticFeedbackConstants.CONTEXT_CLICK
            TodoHapticKind.SEGMENT_TICK -> HapticFeedbackConstants.SEGMENT_TICK
            TodoHapticKind.LONG_PRESS -> HapticFeedbackConstants.LONG_PRESS
            TodoHapticKind.REJECT -> HapticFeedbackConstants.REJECT
        }
        view.performHapticFeedback(constant)
    }

    fun confirm() = perform(TodoHapticKind.CONFIRM)
    fun gestureThreshold() = perform(TodoHapticKind.GESTURE_THRESHOLD)
    fun contextClick() = perform(TodoHapticKind.CONTEXT_CLICK)
    fun segmentTick() = perform(TodoHapticKind.SEGMENT_TICK)
    fun longPress() = perform(TodoHapticKind.LONG_PRESS)
    fun reject() = perform(TodoHapticKind.REJECT)
}

@Composable
fun rememberTodoHaptics(): TodoHaptics {
    val view = LocalView.current
    val enabled = LocalHapticsEnabled.current
    return remember(view, enabled) { TodoHaptics(view, enabled) }
}

fun Modifier.hapticClick(
    kind: TodoHapticKind = TodoHapticKind.CONTEXT_CLICK,
    enabled: Boolean = true,
    onClickLabel: String? = null,
    role: Role? = null,
    onClick: () -> Unit,
): Modifier = composed {
    val haptics = rememberTodoHaptics()
    clickable(
        enabled = enabled,
        onClickLabel = onClickLabel,
        role = role,
    ) {
        haptics.perform(kind)
        onClick()
    }
}
