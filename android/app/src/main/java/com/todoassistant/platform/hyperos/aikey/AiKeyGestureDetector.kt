package com.todoassistant.platform.hyperos.aikey

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JVM Linux 64-bit `struct input_event` parser (24 bytes per event on arm64 Android).
 *
 * Layout (little-endian):
 * - bytes 0..7:   tv_sec (int64)
 * - bytes 8..15:  tv_usec (int64)
 * - bytes 16..17: type (uint16) — EV_KEY = 1
 * - bytes 18..19: code (uint16) — HyperOS 4 Xiaomi 18 AI key scan code = 689 (0x02b1)
 * - bytes 20..23: value (int32) — 0 = UP, 1 = DOWN, 2 = REPEAT
 */
data class EvdevInputEvent(
    val tvSec: Long,
    val tvUsec: Long,
    val type: Int,
    val code: Int,
    val value: Int,
) {
    val timestampMs: Long
        get() = tvSec * 1_000L + (tvUsec / 1_000L)

    val isAiKeyDown: Boolean
        get() = type == EV_KEY && code == MI_AI_SCAN_CODE && value == VALUE_DOWN

    val isAiKeyUp: Boolean
        get() = type == EV_KEY && code == MI_AI_SCAN_CODE && value == VALUE_UP

    companion object {
        const val STRUCT_SIZE_64BIT = 24
        const val EV_KEY = 1
        const val MI_AI_SCAN_CODE = 689 // 0x02b1 (KEY_MACRO_RECORD_STOP in Linux headers, mapped to MI_AI in gpio-keys.kl)
        const val VALUE_UP = 0
        const val VALUE_DOWN = 1
        const val VALUE_REPEAT = 2

        fun parse64Bit(buffer: ByteArray, offset: Int = 0): EvdevInputEvent? {
            if (offset < 0 || offset + STRUCT_SIZE_64BIT > buffer.size) return null
            val bb = ByteBuffer.wrap(buffer, offset, STRUCT_SIZE_64BIT).order(ByteOrder.LITTLE_ENDIAN)
            val tvSec = bb.long
            val tvUsec = bb.long
            val type = bb.short.toInt() and 0xFFFF
            val code = bb.short.toInt() and 0xFFFF
            val value = bb.int
            return EvdevInputEvent(
                tvSec = tvSec,
                tvUsec = tvUsec,
                type = type,
                code = code,
                value = value,
            )
        }
    }
}

/**
 * Pure JVM parser for `getevent -p` output to dynamically discover which `/dev/input/eventX`
 * carries scan code `02b1` (689) on Xiaomi HyperOS 4 devices.
 */
object EvdevDeviceDiscovery {
    private val ADD_DEVICE_REGEX = Regex("""add device \d+:\s*(/dev/input/event\d+)""")
    private val AI_KEY_HEX_TOKEN = Regex("""\b02b1\b""", RegexOption.IGNORE_CASE)

    fun findAiKeyDevicePath(geteventPropertiesOutput: String): String? {
        if (geteventPropertiesOutput.isBlank()) return null
        var currentDevice: String? = null
        var inKeySection = false
        for (rawLine in geteventPropertiesOutput.lineSequence()) {
            val line = rawLine.trim()
            val devMatch = ADD_DEVICE_REGEX.find(line)
            if (devMatch != null) {
                currentDevice = devMatch.groupValues[1]
                inKeySection = false
                continue
            }
            if (line.startsWith("KEY (0001):")) {
                inKeySection = true
                if (AI_KEY_HEX_TOKEN.containsMatchIn(line) && currentDevice != null) {
                    return currentDevice
                }
                continue
            }
            if (inKeySection) {
                if (line.contains("(") && line.contains("):")) {
                    // Entered next event type section (e.g. ABS, SW, MSC)
                    inKeySection = false
                } else if (AI_KEY_HEX_TOKEN.containsMatchIn(line) && currentDevice != null) {
                    return currentDevice
                }
            }
        }
        return null
    }
}

interface AiKeyTimerHandle {
    fun cancel()
}

interface AiKeyTimerScheduler {
    fun nowMs(): Long
    fun schedule(delayMs: Long, task: () -> Unit): AiKeyTimerHandle
}

data class AiKeyDetectorConfig(
    val singleClickEnabled: Boolean,
    val doubleClickEnabled: Boolean,
    val longPressEnabled: Boolean,
    /**
     * When true, a single press waits [doubleClickTimeoutMs] after UP before firing [onSingleClick]
     * so neither our own double-click nor HyperOS native double-click falsely triggers a single click.
     */
    val waitDoubleClickWindow: Boolean,
    val doubleClickTimeoutMs: Long = AiKeyConfig.DEFAULT_DOUBLE_CLICK_TIMEOUT_MS,
    val longPressTimeoutMs: Long = AiKeyConfig.DEFAULT_LONG_PRESS_TIMEOUT_MS,
) {
    companion object {
        fun from(config: AiKeyConfig): AiKeyDetectorConfig {
            val normalized = config.normalized()
            return AiKeyDetectorConfig(
                singleClickEnabled = normalized.singleClickAction.isCustomHandled,
                doubleClickEnabled = normalized.doubleClickAction.isCustomHandled,
                longPressEnabled = normalized.longPressAction.isCustomHandled,
                // Wait out double-click window unless user explicitly muted double-click to NONE.
                waitDoubleClickWindow = normalized.doubleClickAction.type != AiKeyActionType.NONE,
                doubleClickTimeoutMs = normalized.doubleClickTimeoutMs,
                longPressTimeoutMs = normalized.longPressTimeoutMs,
            )
        }
    }
}

interface AiKeyGestureListener {
    fun onSingleClick()
    fun onDoubleClick()
    fun onLongPressStart()
    fun onLongPressEnd(holdAfterTriggerMs: Long)
}

/**
 * Deterministic, thread-safe gesture state machine for the HyperOS 4 physical AI button.
 *
 * Calibrated against real Xiaomi 18 hardware timings:
 * - Natural single press duration: ~100–355 ms
 * - Fast double click: ~102 ms down, ~104 ms gap, ~114 ms down; fires immediately on 2nd DOWN (~1 ms latency)
 * - Long press threshold: 480 ms default (cleanly above natural single press, matching HyperOS 500 ms feel)
 * - Smart Push-to-Talk support: emits both [onLongPressStart] and [onLongPressEnd] with hold duration after trigger
 */
class AiKeyGestureDetector(
    private val scheduler: AiKeyTimerScheduler,
    private val listener: AiKeyGestureListener,
    initialConfig: AiKeyDetectorConfig,
) {
    private val lock = Any()
    private var config: AiKeyDetectorConfig = initialConfig

    private var isKeyDown: Boolean = false
    private var ignoredCurrentPress: Boolean = false
    private var consumedCurrentPress: Boolean = false
    private var longPressFired: Boolean = false
    private var longPressTriggeredAtMs: Long = 0L
    private var pendingClickCount: Int = 0

    private var longPressHandle: AiKeyTimerHandle? = null
    private var singleClickHandle: AiKeyTimerHandle? = null

    fun updateConfig(newConfig: AiKeyDetectorConfig) {
        synchronized(lock) {
            config = newConfig
            resetLocked()
        }
    }

    fun reset() {
        synchronized(lock) {
            resetLocked()
        }
    }

    /**
     * @param shouldProcess Returns false (e.g. screen is off and `allowWhenScreenOff == false`)
     *   to ignore this physical press and its matching UP event cleanly.
     */
    fun onKeyDown(shouldProcess: Boolean = true) {
        var fireDoubleClick = false
        synchronized(lock) {
            if (isKeyDown) return
            isKeyDown = true

            if (!shouldProcess) {
                ignoredCurrentPress = true
                // Cancel any pending single click from an earlier press before screen turned off.
                singleClickHandle?.cancel()
                singleClickHandle = null
                pendingClickCount = 0
                return
            }

            ignoredCurrentPress = false
            consumedCurrentPress = false
            longPressFired = false
            longPressTriggeredAtMs = 0L

            if (pendingClickCount == 1) {
                // Second press arrived within the double-click window!
                singleClickHandle?.cancel()
                singleClickHandle = null
                pendingClickCount = 0
                consumedCurrentPress = true
                if (config.doubleClickEnabled) {
                    fireDoubleClick = true
                }
            } else if (config.longPressEnabled) {
                val expectedToken = Any()
                longPressToken = expectedToken
                longPressHandle?.cancel()
                longPressHandle = scheduler.schedule(config.longPressTimeoutMs) {
                    onLongPressTimeout(expectedToken)
                }
            }
        }
        if (fireDoubleClick) {
            listener.onDoubleClick()
        }
    }

    fun onKeyUp() {
        var fireSingleClickNow = false
        var fireLongPressEndMs: Long? = null

        synchronized(lock) {
            if (!isKeyDown) return
            isKeyDown = false
            longPressHandle?.cancel()
            longPressHandle = null
            longPressToken = null

            if (ignoredCurrentPress) {
                ignoredCurrentPress = false
                return
            }

            if (longPressFired) {
                val elapsed = (scheduler.nowMs() - longPressTriggeredAtMs).coerceAtLeast(0L)
                longPressFired = false
                consumedCurrentPress = false
                pendingClickCount = 0
                fireLongPressEndMs = elapsed
            } else if (consumedCurrentPress) {
                consumedCurrentPress = false
                pendingClickCount = 0
            } else {
                // Completed a short press (UP before longPressTimeoutMs).
                if (config.waitDoubleClickWindow) {
                    pendingClickCount = 1
                    val token = Any()
                    singleClickToken = token
                    singleClickHandle?.cancel()
                    singleClickHandle = scheduler.schedule(config.doubleClickTimeoutMs) {
                        onSingleClickWindowExpired(token)
                    }
                } else {
                    pendingClickCount = 0
                    if (config.singleClickEnabled) {
                        fireSingleClickNow = true
                    }
                }
            }
        }

        if (fireLongPressEndMs != null) {
            listener.onLongPressEnd(fireLongPressEndMs)
        } else if (fireSingleClickNow) {
            listener.onSingleClick()
        }
    }

    private var longPressToken: Any? = null
    private var singleClickToken: Any? = null

    private fun onLongPressTimeout(token: Any) {
        var shouldFire = false
        synchronized(lock) {
            if (longPressToken !== token || !isKeyDown || ignoredCurrentPress || consumedCurrentPress) {
                return
            }
            longPressToken = null
            longPressHandle = null
            longPressFired = true
            consumedCurrentPress = true
            longPressTriggeredAtMs = scheduler.nowMs()
            pendingClickCount = 0
            shouldFire = config.longPressEnabled
        }
        if (shouldFire) {
            listener.onLongPressStart()
        }
    }

    private fun onSingleClickWindowExpired(token: Any) {
        var shouldFire = false
        synchronized(lock) {
            if (singleClickToken !== token || pendingClickCount != 1 || isKeyDown) {
                return
            }
            singleClickToken = null
            singleClickHandle = null
            pendingClickCount = 0
            shouldFire = config.singleClickEnabled
        }
        if (shouldFire) {
            listener.onSingleClick()
        }
    }

    private fun resetLocked() {
        longPressHandle?.cancel()
        longPressHandle = null
        longPressToken = null
        singleClickHandle?.cancel()
        singleClickHandle = null
        singleClickToken = null
        isKeyDown = false
        ignoredCurrentPress = false
        consumedCurrentPress = false
        longPressFired = false
        longPressTriggeredAtMs = 0L
        pendingClickCount = 0
    }
}
