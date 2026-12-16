package com.todoassistant.platform

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks device interactive (screen on/off) state and idle screen-off duration for power-aware
 * widget, timer-tick, and background sync gating.
 */
@Singleton
class ScreenStateTracker @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val powerManager: PowerManager? = context.getSystemService(PowerManager::class.java)
    private val screenOffSinceElapsedMs = AtomicLong(
        if (powerManager?.isInteractive == false) SystemClock.elapsedRealtime() else 0L,
    )
    private val dirtyTimerWidgetsWhileScreenOff = AtomicBoolean(false)

    val isInteractive: Boolean
        get() = runCatching { powerManager?.isInteractive != false }.getOrDefault(true)

    fun onScreenOff(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        screenOffSinceElapsedMs.compareAndSet(0L, nowElapsedMs)
    }

    fun onScreenOn() {
        screenOffSinceElapsedMs.set(0L)
    }

    fun screenOffDurationMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        if (isInteractive) {
            screenOffSinceElapsedMs.set(0L)
            return 0L
        }
        val since = screenOffSinceElapsedMs.get()
        if (since <= 0L) {
            screenOffSinceElapsedMs.compareAndSet(0L, nowElapsedMs)
            return 0L
        }
        return (nowElapsedMs - since).coerceAtLeast(0L)
    }

    fun markTimerWidgetsDirtyWhileScreenOff() {
        dirtyTimerWidgetsWhileScreenOff.set(true)
    }

    fun consumeTimerWidgetsDirtyWhileScreenOff(): Boolean =
        dirtyTimerWidgetsWhileScreenOff.getAndSet(false)
}
