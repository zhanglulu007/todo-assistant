package com.todoassistant.platform.hyperos.aikey

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.UiAutomation
import android.content.Context
import android.graphics.Rect
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.Keep
import kotlinx.serialization.encodeToString
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in a dedicated UID 2000 (`shell`) daemon process (`daemon = true`).
 *
 * Responsibilities:
 * 1. Dynamically discover `/dev/input/eventX` carrying HyperOS 4 AI Key scan code `0x02b1` (689).
 * 2. Read 24-byte Linux `struct input_event` frames via blocking `FileInputStream.read()` (0% idle CPU,
 *    read-only, NEVER calls `EVIOCGRAB` so `VOLUME_UP` on the same `gpio-keys` device stays untouched).
 * 3. Manage HyperOS 4 `Settings.System` (`double_click_mi_ai_key` / `long_press_mi_ai_key`) for zero-conflict
 *    interception and automatic restoration when disabled or switched back to `SYSTEM_DEFAULT`.
 * 4. Execute configured actions (e.g. Alipay pinned shortcut 胖乖生活, TodoAssistant voice recording,
 *    QuickAdd sheet, arbitrary apps/URIs) directly from UID 2000, bypassing Android 17 BAL limits even
 *    if `com.todoassistant` has been swiped away or killed in the background.
 */
@Keep
class AiKeyDaemonService : IAiKeyDaemon.Stub {

    @Keep
    constructor() {
        initDaemon()
    }

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) {
        initDaemon()
    }

    private val destroyed = AtomicBoolean(false)
    private val readerRunning = AtomicBoolean(false)
    private val activeConfig = AtomicReference(AiKeyConfig())
    private val activeDevicePath = AtomicReference<String?>(null)
    private val lastGesture = AtomicReference<String?>(null)
    private val lastTriggerAtMs = AtomicReference(0L)
    private val lastError = AtomicReference<String?>(null)

    private val timerExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "AiKeyTimer").apply { isDaemon = true }
        }
    private val actionExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AiKeyAction").apply { isDaemon = true }
        }
    private val hapticExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AiKeyHaptic").apply { isDaemon = true }
        }
    private val autoTapExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AiKeyAutoTap").apply { isDaemon = true }
        }
    private val autoTapGeneration = AtomicLong(0L)

    private val readerLock = Any()
    private var readerThread: Thread? = null
    @Volatile
    private var currentStream: FileInputStream? = null

    @Volatile
    private var powerManagerService: Any? = null

    @Volatile
    private var activityTaskManagerService: Any? = null

    private lateinit var gestureDetector: AiKeyGestureDetector

    private val gestureListener = object : AiKeyGestureListener {
        override fun onSingleClick() {
            val cfg = activeConfig.get()
            if (!cfg.enabled || !cfg.singleClickAction.isCustomHandled) return
            recordGesture("单击 · ${cfg.singleClickAction.displaySummary()}")
            dispatchActionAsync(cfg.singleClickAction, cfg, isLongPress = false)
        }

        override fun onDoubleClick() {
            val cfg = activeConfig.get()
            if (!cfg.enabled || !cfg.doubleClickAction.isCustomHandled) return
            recordGesture("双击 · ${cfg.doubleClickAction.displaySummary()}")
            dispatchActionAsync(cfg.doubleClickAction, cfg, isLongPress = false)
        }

        override fun onLongPressStart() {
            val cfg = activeConfig.get()
            if (!cfg.enabled || !cfg.longPressAction.isCustomHandled) return
            recordGesture("长按 · ${cfg.longPressAction.displaySummary()}")
            dispatchActionAsync(cfg.longPressAction, cfg, isLongPress = true)
        }

        override fun onLongPressEnd(holdAfterTriggerMs: Long) {
            val cfg = activeConfig.get()
            if (!cfg.enabled) return
            if (
                cfg.longPressAction.type == AiKeyActionType.TODO_VOICE_INPUT &&
                cfg.holdToStopVoiceEnabled &&
                holdAfterTriggerMs >= AiKeyConfig.HOLD_TO_STOP_VOICE_MIN_MS
            ) {
                Log.i(TAG, "HOLD_TO_STOP_VOICE holdAfterTriggerMs=$holdAfterTriggerMs floating=${cfg.voiceFloatingCardEnabled}")
                if (cfg.hapticFeedbackEnabled) {
                    firePrebakedHapticAsync(cfg.hapticStyle.releaseEffectId)
                }
                actionExecutor.execute {
                    val stopCmd = if (cfg.voiceFloatingCardEnabled) {
                        listOf(
                            "am", "start",
                            "-n", "$TODO_PACKAGE/.ui.ai.AiVoiceOverlayActivity",
                            "--es", EXTRA_VOICE_ACTION, VOICE_ACTION_STOP,
                        )
                    } else {
                        listOf(
                            "am", "start",
                            "-a", "android.intent.action.VIEW",
                            "-d", "todoassistant://assistant?voice=stop",
                            "-p", TODO_PACKAGE,
                        )
                    }
                    runCommand(stopCmd, timeoutMs = 3_000L)
                }
            }
        }
    }

    private fun initDaemon() {
        val scheduler = object : AiKeyTimerScheduler {
            override fun nowMs(): Long = SystemClock.elapsedRealtime()
            override fun schedule(delayMs: Long, task: () -> Unit): AiKeyTimerHandle {
                val future = timerExecutor.schedule(
                    { runCatching(task).onFailure { Log.w(TAG, "TIMER_ERR ${it.message}") } },
                    delayMs.coerceAtLeast(1L),
                    TimeUnit.MILLISECONDS,
                )
                return object : AiKeyTimerHandle {
                    override fun cancel() {
                        future.cancel(false)
                    }
                }
            }
        }
        gestureDetector = AiKeyGestureDetector(
            scheduler = scheduler,
            listener = gestureListener,
            initialConfig = AiKeyDetectorConfig.from(activeConfig.get()),
        )

        // Restore persisted config if daemon was restarted independently of the app UI.
        val persisted = loadPersistedConfig()
        if (persisted != null) {
            Log.i(TAG, "LOADED_PERSISTED_CONFIG enabled=${persisted.enabled}")
            applyConfigInternal(persisted, persist = false)
        } else {
            Log.i(TAG, "DAEMON_INIT_FRESH")
        }
    }

    override fun updateConfigJson(configJson: String?) {
        if (destroyed.get() || configJson.isNullOrBlank()) return
        val parsed = runCatching {
            AiKeyJson.decodeFromString<AiKeyConfig>(configJson).normalized()
        }.onFailure { err ->
            Log.w(TAG, "UPDATE_CONFIG_PARSE_FAIL err=${err.message}")
            lastError.set("配置解析失败：${err.message}")
        }.getOrNull() ?: return

        applyConfigInternal(parsed, persist = true)
    }

    override fun getStatusJson(): String {
        val cfg = activeConfig.get()
        val sysDouble = readSystemSetting(SETTING_DOUBLE_CLICK)
        val sysLong = readSystemSetting(SETTING_LONG_PRESS)
        val status = AiKeyDaemonStatus(
            serviceBound = !destroyed.get(),
            listening = readerRunning.get() && activeDevicePath.get() != null,
            enabled = cfg.enabled,
            devicePath = activeDevicePath.get(),
            lastGesture = lastGesture.get(),
            lastTriggerAtMs = lastTriggerAtMs.get(),
            systemDoubleClickValue = sysDouble,
            systemLongPressValue = sysLong,
            error = lastError.get(),
        )
        return AiKeyJson.encodeToString(status)
    }

    override fun restoreSystemDefaults(savedDoubleClick: String?, savedLongPress: String?): Boolean {
        val ok1 = restoreSingleSystemSetting(SETTING_DOUBLE_CLICK, savedDoubleClick)
        val ok2 = restoreSingleSystemSetting(SETTING_LONG_PRESS, savedLongPress)
        Log.i(TAG, "RESTORE_SYSTEM_DEFAULTS doubleOk=$ok1 longOk=$ok2")
        return ok1 && ok2
    }

    override fun triggerActionJson(actionJson: String?): Boolean {
        if (destroyed.get() || actionJson.isNullOrBlank()) return false
        val action = runCatching {
            AiKeyJson.decodeFromString<AiKeyAction>(actionJson)
        }.getOrNull() ?: return false
        val cfg = activeConfig.get()
        return executeActionNow(action, cfg, isLongPress = false)
    }

    override fun listPinnedShortcutsJson(): String {
        val output = runCommand(listOf("dumpsys", "shortcut"), timeoutMs = 4_000L)?.stdout.orEmpty()
        val items = PinnedShortcutParser.parse(output)
        return AiKeyJson.encodeToString(items)
    }

    override fun previewHaptic(effectId: Int): Boolean {
        if (destroyed.get()) return false
        firePrebakedHapticAsync(effectId)
        return true
    }

    override fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        Log.i(TAG, "DAEMON_DESTROY")
        autoTapGeneration.incrementAndGet()
        stopReader()
        runCatching { timerExecutor.shutdownNow() }
        runCatching { actionExecutor.shutdownNow() }
        runCatching { hapticExecutor.shutdownNow() }
        runCatching { autoTapExecutor.shutdownNow() }
        exitProcess(0)
    }

    private fun applyConfigInternal(config: AiKeyConfig, persist: Boolean) {
        activeConfig.set(config)
        gestureDetector.updateConfig(AiKeyDetectorConfig.from(config))
        if (persist) {
            persistConfig(config)
        }

        if (config.enabled) {
            syncSystemKeyOverrides(config)
            startReaderIfNeeded()
        } else {
            stopReader()
            restoreSystemDefaults(config.savedSystemDoubleClick, config.savedSystemLongPress)
        }
    }

    private fun syncSystemKeyOverrides(config: AiKeyConfig) {
        if (config.doubleClickAction.mutesSystemSlot) {
            writeSystemSetting(SETTING_DOUBLE_CLICK, "none")
        } else {
            restoreSingleSystemSetting(SETTING_DOUBLE_CLICK, config.savedSystemDoubleClick)
        }

        if (config.longPressAction.mutesSystemSlot) {
            writeSystemSetting(SETTING_LONG_PRESS, "none")
        } else {
            restoreSingleSystemSetting(SETTING_LONG_PRESS, config.savedSystemLongPress)
        }
    }

    private fun startReaderIfNeeded() {
        synchronized(readerLock) {
            if (readerRunning.get() && readerThread?.isAlive == true) return
            readerRunning.set(true)
            lastError.set(null)
            val thread = Thread(::readerLoop, "AiKeyEvdevReader").apply {
                isDaemon = true
            }
            readerThread = thread
            thread.start()
        }
    }

    private fun stopReader() {
        synchronized(readerLock) {
            readerRunning.set(false)
            runCatching { currentStream?.close() }
            currentStream = null
            readerThread?.interrupt()
            readerThread = null
            activeDevicePath.set(null)
            gestureDetector.reset()
        }
    }

    private fun readerLoop() {
        val frame = ByteArray(EvdevInputEvent.STRUCT_SIZE_64BIT)
        while (readerRunning.get() && !destroyed.get()) {
            val devicePath = discoverAiKeyDevice()
            if (devicePath == null) {
                activeDevicePath.set(null)
                lastError.set("未检测到 AI 实体键输入设备（0x02b1）")
                Log.w(TAG, "DISCOVERY_FAILED retrying in 5s")
                if (!sleepInterruptibly(5_000L)) break
                continue
            }

            activeDevicePath.set(devicePath)
            lastError.set(null)
            Log.i(TAG, "EVDEV_OPEN path=$devicePath")

            try {
                FileInputStream(devicePath).use { fis ->
                    currentStream = fis
                    while (readerRunning.get() && !destroyed.get()) {
                        readFully(fis, frame)
                        val event = EvdevInputEvent.parse64Bit(frame) ?: continue
                        when {
                            event.isAiKeyDown -> {
                                val cfg = activeConfig.get()
                                val shouldProcess = cfg.enabled &&
                                    (cfg.allowWhenScreenOff || isDeviceInteractive())
                                gestureDetector.onKeyDown(shouldProcess = shouldProcess)
                            }

                            event.isAiKeyUp -> {
                                gestureDetector.onKeyUp()
                            }
                        }
                    }
                }
            } catch (e: EOFException) {
                if (readerRunning.get() && !destroyed.get()) {
                    Log.w(TAG, "EVDEV_EOF path=$devicePath err=${e.message}")
                    if (!sleepInterruptibly(1_500L)) break
                }
            } catch (t: Throwable) {
                if (readerRunning.get() && !destroyed.get()) {
                    lastError.set("监听中断：${t.message ?: t.javaClass.simpleName}")
                    Log.w(TAG, "EVDEV_READ_ERR path=$devicePath err=${t.message}")
                    if (!sleepInterruptibly(2_000L)) break
                }
            } finally {
                currentStream = null
            }
        }
        Log.i(TAG, "EVDEV_READER_EXIT")
    }

    private fun readFully(fis: FileInputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val count = fis.read(dest, offset, dest.size - offset)
            if (count < 0) throw EOFException("evdev stream closed")
            offset += count
        }
    }

    private fun discoverAiKeyDevice(): String? {
        val output = runCommand(listOf("getevent", "-p"), timeoutMs = 3_000L)?.stdout.orEmpty()
        val discovered = EvdevDeviceDiscovery.findAiKeyDevicePath(output)
        if (discovered != null && File(discovered).canRead()) {
            return discovered
        }
        return null
    }

    private fun isDeviceInteractive(): Boolean {
        val binderResult = runCatching {
            val pm = powerManagerService ?: run {
                val smClass = Class.forName("android.os.ServiceManager")
                val binder = smClass.getMethod("getService", String::class.java)
                    .invoke(null, "power") as? IBinder
                if (binder != null) {
                    val stubClass = Class.forName("android.os.IPowerManager\$Stub")
                    stubClass.getMethod("asInterface", IBinder::class.java)
                        .invoke(null, binder)
                        ?.also { powerManagerService = it }
                } else {
                    null
                }
            }
            if (pm != null) {
                pm.javaClass.getMethod("isInteractive").invoke(pm) as? Boolean
            } else {
                null
            }
        }.getOrNull()
        if (binderResult != null) return binderResult

        // Fallback if hidden API reflection is blocked on future OS versions.
        val out = runCommand(listOf("dumpsys", "power"), timeoutMs = 1_500L)?.stdout.orEmpty()
        return out.contains("mWakefulness=Awake") || out.contains("mWakefulness=Hangup")
    }

    private fun recordGesture(label: String) {
        lastGesture.set(label)
        lastTriggerAtMs.set(System.currentTimeMillis())
        Log.i(TAG, "GESTURE_TRIGGERED $label")
    }

    private fun dispatchActionAsync(action: AiKeyAction, config: AiKeyConfig, isLongPress: Boolean) {
        if (config.hapticFeedbackEnabled) {
            val effectId = if (isLongPress) {
                config.hapticStyle.longPressEffectId
            } else {
                config.hapticStyle.clickEffectId
            }
            firePrebakedHapticAsync(effectId)
        }
        actionExecutor.execute {
            runCatching {
                executeActionNow(action, config, isLongPress)
            }.onFailure { err ->
                Log.w(TAG, "EXEC_ACTION_ERR action=${action.type} err=${err.message}")
            }
        }
    }

    private fun executeActionNow(action: AiKeyAction, config: AiKeyConfig, isLongPress: Boolean): Boolean {
        if (!action.isCustomHandled) return false
        // Cancel any in-flight auto-tap sequence from an earlier trigger.
        val tapGen = autoTapGeneration.incrementAndGet()
        if (config.allowWhenScreenOff && !isDeviceInteractive()) {
            runCommand(listOf("input", "keyevent", "224"), timeoutMs = 1_000L)
        }
        val cmd = buildLaunchCommand(action, config) ?: return false
        val res = runCommand(cmd, timeoutMs = 4_000L)
        val ok = res != null && res.exitCode == 0 && !res.stderr.contains("Error", ignoreCase = true)
        Log.i(
            TAG,
            "EXEC_ACTION type=${action.type} long=$isLongPress ok=$ok autoTap=${action.autoTapText.ifBlank { "-" }} exit=${res?.exitCode} out=${res?.stdout?.take(120)}",
        )
        if (ok && action.hasAutoTap) {
            autoTapExecutor.execute {
                runCatching {
                    performAutoTapSequence(action, tapGen)
                }.onFailure { err ->
                    Log.w(TAG, "AUTO_TAP_ERR target=${action.autoTapText} err=${err.message}")
                }
            }
        }
        return ok
    }

    /**
     * Waits for the launched app/mini-program to come to the foreground, locates the UI node
     * matching [AiKeyAction.autoTapText] via transient in-process [UiAutomation] (zero subprocess
     * overhead, does not suppress Accessibility services), taps its center, and verifies transition
     * to [AiKeyAction.autoTapDoneActivity] (e.g. Alipay `ToolsCaptureActivity`).
     */
    private fun performAutoTapSequence(action: AiKeyAction, gen: Long) {
        val targetText = action.autoTapText.trim()
        if (targetText.isEmpty()) return

        val startedAtMs = SystemClock.elapsedRealtime()
        val expectedPkg = inferExpectedPackage(action)
        val requiredActivity = action.autoTapRequiredActivity.trim()
        val doneActivity = action.autoTapDoneActivity.trim()

        // Phase 1: Wait until the target container Activity (e.g. XRiverActivity) is resumed.
        var seenExpectedPkg = false
        val containerDeadline = startedAtMs + AUTO_TAP_CONTAINER_WAIT_MS
        while (SystemClock.elapsedRealtime() < containerDeadline) {
            if (isAutoTapCancelled(gen)) return
            val top = getTopActivityComponent()
            if (top != null) {
                if (doneActivity.isNotEmpty() && top.contains(doneActivity, ignoreCase = true)) {
                    Log.i(TAG, "AUTO_TAP_ALREADY_DONE top=$top")
                    return
                }
                if (expectedPkg != null && top.startsWith("$expectedPkg/")) {
                    seenExpectedPkg = true
                } else if (seenExpectedPkg && expectedPkg != null) {
                    Log.i(TAG, "AUTO_TAP_ABORT_USER_LEFT top=$top")
                    return
                }
                val containerReady = when {
                    requiredActivity.isNotEmpty() -> top.contains(requiredActivity, ignoreCase = true)
                    expectedPkg != null -> top.startsWith("$expectedPkg/")
                    else -> true
                }
                if (containerReady) break
            }
            if (!sleepInterruptibly(100L)) return
        }

        if (isAutoTapCancelled(gen)) return

        // Phase 2: Transient in-process UiAutomation node search + tap.
        val uiAutoWorked = tryAutoTapWithUiAutomation(
            targetText = targetText,
            expectedPkg = expectedPkg,
            requiredActivity = requiredActivity,
            doneActivity = doneActivity,
            gen = gen,
            startedAtMs = startedAtMs,
        )
        if (uiAutoWorked || isAutoTapCancelled(gen)) return

        // Phase 3: Fallback proportional tap for 胖乖生活 bottom-center "扫一扫" tab if UiAutomation unavailable.
        if (action.target == AiKeyAction.PANGGUAI_ALIPAY_URI) {
            tryPangguaiProportionalFallbackTap(
                expectedPkg = expectedPkg,
                requiredActivity = requiredActivity,
                doneActivity = doneActivity,
                gen = gen,
                startedAtMs = startedAtMs,
            )
        }
    }

    private fun tryAutoTapWithUiAutomation(
        targetText: String,
        expectedPkg: String?,
        requiredActivity: String,
        doneActivity: String,
        gen: Long,
        startedAtMs: Long,
    ): Boolean {
        val handlerThread = HandlerThread("AiKeyUiAuto").apply { isDaemon = true }
        var uiAuto: UiAutomation? = null
        try {
            handlerThread.start()
            val connClass = Class.forName("android.app.UiAutomationConnection")
            val iConnClass = Class.forName("android.app.IUiAutomationConnection")
            val conn = connClass.getDeclaredConstructor().newInstance()
            val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnClass)
            ctor.isAccessible = true
            val instance = ctor.newInstance(handlerThread.looper, conn)
            uiAuto = instance

            // Connect without suppressing any active Accessibility services.
            val connectWithFlags = runCatching {
                UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
            }.getOrNull()
            if (connectWithFlags != null) {
                connectWithFlags.invoke(instance, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            } else {
                UiAutomation::class.java.getMethod("connect").invoke(instance)
            }

            // CRITICAL: Enable FLAG_INCLUDE_NOT_IMPORTANT_VIEWS so non-focusable child TextViews
            // inside clickable tab containers (like Alipay XRiver bottom-bar "扫一扫") are visible!
            runCatching {
                val info = instance.serviceInfo
                if (info != null) {
                    info.flags = info.flags or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    instance.serviceInfo = info
                }
            }

            val deadline = SystemClock.elapsedRealtime() + AUTO_TAP_NODE_WAIT_MS
            var tapAttempts = 0
            var firstSeenNode = false

            while (SystemClock.elapsedRealtime() < deadline && tapAttempts < AUTO_TAP_MAX_ATTEMPTS) {
                if (isAutoTapCancelled(gen)) return true
                val top = getTopActivityComponent()
                if (top != null) {
                    if (doneActivity.isNotEmpty() && top.contains(doneActivity, ignoreCase = true)) {
                        Log.i(TAG, "AUTO_TAP_DONE_IN_LOOP top=$top elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
                        return true
                    }
                    if (expectedPkg != null && !top.startsWith("$expectedPkg/")) {
                        Log.i(TAG, "AUTO_TAP_ABORT_LEFT_PKG top=$top")
                        return true
                    }
                    if (requiredActivity.isNotEmpty() && !top.contains(requiredActivity, ignoreCase = true)) {
                        // User exited mini-program back to host app (e.g. Alipay LauncherActivity) — do not tap!
                        Log.i(TAG, "AUTO_TAP_ABORT_LEFT_REQUIRED top=$top required=$requiredActivity")
                        return true
                    }
                }

                runCatching { instance.clearCache() }
                val rect = findTargetNodeBounds(instance, targetText, expectedPkg)
                if (rect != null) {
                    if (!firstSeenNode) {
                        firstSeenNode = true
                        // Let mini-program tab bar finish binding its click handler on first render.
                        if (!sleepInterruptibly(120L)) return true
                        if (isAutoTapCancelled(gen)) return true
                    }

                    // Re-verify requiredActivity right before injecting touch.
                    val preTapTop = getTopActivityComponent()
                    if (preTapTop != null) {
                        if (doneActivity.isNotEmpty() && preTapTop.contains(doneActivity, ignoreCase = true)) {
                            Log.i(TAG, "AUTO_TAP_DONE_PRE_CLICK top=$preTapTop")
                            return true
                        }
                        if (requiredActivity.isNotEmpty() && !preTapTop.contains(requiredActivity, ignoreCase = true)) {
                            Log.i(TAG, "AUTO_TAP_ABORT_PRE_CLICK top=$preTapTop")
                            return true
                        }
                    }

                    val cx = rect.centerX().toFloat()
                    val cy = rect.centerY().toFloat()
                    tapAttempts++
                    val injected = injectTouchTap(instance, cx, cy)
                    if (!injected) {
                        runCommand(listOf("input", "tap", cx.toInt().toString(), cy.toInt().toString()), timeoutMs = 1_500L)
                    }
                    Log.i(
                        TAG,
                        "AUTO_TAP_CLICK attempt=$tapAttempts text=$targetText x=${cx.toInt()} y=${cy.toInt()} injected=$injected elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}",
                    )

                    if (doneActivity.isEmpty()) {
                        return true
                    }

                    // Wait briefly and confirm the scan activity actually opened.
                    if (!sleepInterruptibly(380L)) return true
                    val postTop = getTopActivityComponent()
                    if (postTop != null && postTop.contains(doneActivity, ignoreCase = true)) {
                        Log.i(
                            TAG,
                            "AUTO_TAP_CONFIRMED top=$postTop attempts=$tapAttempts totalMs=${SystemClock.elapsedRealtime() - startedAtMs}",
                        )
                        return true
                    }
                    // Still on container activity (e.g. splash settling); wait slightly before retrying.
                    if (!sleepInterruptibly(220L)) return true
                } else {
                    if (!sleepInterruptibly(140L)) return true
                }
            }

            Log.w(TAG, "AUTO_TAP_TIMEOUT text=$targetText attempts=$tapAttempts elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
            return tapAttempts > 0
        } catch (t: Throwable) {
            Log.w(TAG, "UI_AUTOMATION_UNAVAILABLE err=${t.cause?.message ?: t.message}")
            return false
        } finally {
            uiAuto?.let { instance ->
                runCatching {
                    UiAutomation::class.java.getMethod("disconnect").invoke(instance)
                }
            }
            runCatching { handlerThread.quitSafely() }
        }
    }

    private fun findTargetNodeBounds(
        uiAuto: UiAutomation,
        targetText: String,
        expectedPkg: String?,
    ): Rect? {
        // 1. Prefer the active/focused topmost window root so background windows (e.g. Alipay
        //    LauncherActivity behind XRiverActivity) can never be matched by mistake.
        val activeRoot = runCatching { uiAuto.rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString()
            if (expectedPkg == null || pkg == expectedPkg) {
                findMatchingRectInTree(activeRoot, targetText)?.let { return it }
            }
        }

        // 2. Fallback for multi-display (e.g. Xiaomi Mirror virtual display): inspect only active
        //    application windows on Display 0 matching expectedPkg.
        val windows = runCatching { uiAuto.windows }.getOrNull().orEmpty()
        val activeAppWindow = windows.firstOrNull { win ->
            win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (win.isActive || win.isFocused) &&
                (expectedPkg == null || runCatching { win.root?.packageName?.toString() }.getOrNull() == expectedPkg)
        }
        val winRoot = runCatching { activeAppWindow?.root }.getOrNull() ?: return null
        return findMatchingRectInTree(winRoot, targetText)
    }

    private fun findMatchingRectInTree(root: AccessibilityNodeInfo, targetText: String): Rect? {
        // 1. Fast path via standard findAccessibilityNodeInfosByText
        val candidates = runCatching { root.findAccessibilityNodeInfosByText(targetText) }.getOrNull().orEmpty()
        var bestFallback: Rect? = null
        for (node in candidates) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0 || rect.centerX() <= 0 || rect.centerY() <= 0) continue
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (text == targetText || desc == targetText) {
                return rect
            } else if (bestFallback == null) {
                bestFallback = rect
            }
        }
        if (bestFallback != null) return bestFallback

        // 2. Full DFS tree walk (same traversal used by `uiautomator dump`) — handles Alipay
        //    XRiver mini-program tab bars whose custom ViewGroups are skipped by findViewsWithText.
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 600) {
            val node = stack.removeLast()
            visited++
            val text = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
            val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()
            if (text == targetText || desc == targetText) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.centerX() > 0 && rect.centerY() > 0) {
                    return rect
                }
            } else if (bestFallback == null && (text.contains(targetText) || desc.contains(targetText))) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.centerX() > 0 && rect.centerY() > 0) {
                    bestFallback = rect
                }
            }
            val childCount = runCatching { node.childCount }.getOrDefault(0)
            for (i in childCount - 1 downTo 0) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                stack.addLast(child)
            }
        }
        return bestFallback
    }

    private fun injectTouchTap(uiAuto: UiAutomation, x: Float, y: Float): Boolean = runCatching {
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val upTime = downTime + 25L
        val upEvent = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            val okDown = uiAuto.injectInputEvent(downEvent, true)
            val okUp = uiAuto.injectInputEvent(upEvent, true)
            okDown && okUp
        } finally {
            downEvent.recycle()
            upEvent.recycle()
        }
    }.getOrDefault(false)

    private fun tryPangguaiProportionalFallbackTap(
        expectedPkg: String?,
        requiredActivity: String,
        doneActivity: String,
        gen: Long,
        startedAtMs: Long,
    ) {
        val (w, h) = readPhysicalDisplaySize() ?: return
        val tapX = (w * 0.50f).toInt()
        val tapY = (h * 0.935f).toInt()
        if (!sleepInterruptibly(700L)) return

        for (attempt in 1..2) {
            if (isAutoTapCancelled(gen)) return
            val top = getTopActivityComponent() ?: return
            if (doneActivity.isNotEmpty() && top.contains(doneActivity, ignoreCase = true)) return
            if (expectedPkg != null && !top.startsWith("$expectedPkg/")) return
            if (requiredActivity.isNotEmpty() && !top.contains(requiredActivity, ignoreCase = true)) return

            runCommand(listOf("input", "tap", tapX.toString(), tapY.toString()), timeoutMs = 1_500L)
            Log.i(TAG, "AUTO_TAP_FALLBACK_CLICK attempt=$attempt x=$tapX y=$tapY elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
            if (!sleepInterruptibly(500L)) return
            val postTop = getTopActivityComponent()
            if (postTop != null && doneActivity.isNotEmpty() && postTop.contains(doneActivity, ignoreCase = true)) {
                Log.i(TAG, "AUTO_TAP_FALLBACK_CONFIRMED top=$postTop")
                return
            }
        }
    }

    private fun isAutoTapCancelled(gen: Long): Boolean =
        destroyed.get() || autoTapGeneration.get() != gen

    private fun inferExpectedPackage(action: AiKeyAction): String? = when {
        action.type == AiKeyActionType.LAUNCH_APP && action.target.isNotBlank() -> action.target.trim()
        action.component.contains('/') -> action.component.substringBefore('/').trim().ifBlank { null }
        action.target.startsWith("alipays://", ignoreCase = true) -> ALIPAY_PACKAGE
        action.target.startsWith("todoassistant://", ignoreCase = true) -> TODO_PACKAGE
        else -> null
    }

    private fun getTopActivityComponent(): String? {
        val binderResult = runCatching {
            val atm = activityTaskManagerService ?: run {
                val smClass = Class.forName("android.os.ServiceManager")
                val binder = smClass.getMethod("getService", String::class.java)
                    .invoke(null, "activity_task") as? IBinder
                if (binder != null) {
                    val stubClass = Class.forName("android.app.IActivityTaskManager\$Stub")
                    stubClass.getMethod("asInterface", IBinder::class.java)
                        .invoke(null, binder)
                        ?.also { activityTaskManagerService = it }
                } else {
                    null
                }
            } ?: return@runCatching null

            val methods = atm.javaClass.methods.filter { it.name == "getTasks" }
            val rawTasks = methods.firstOrNull { it.parameterTypes.size == 1 }?.invoke(atm, 1)
                ?: methods.firstOrNull { it.parameterTypes.size == 3 }?.invoke(atm, 1, false, false)
                ?: methods.firstOrNull { it.parameterTypes.size == 4 }?.invoke(atm, 1, false, false, 0)
            val list = rawTasks as? List<*>
            val first = list?.firstOrNull() as? ActivityManager.RunningTaskInfo
            first?.topActivity?.flattenToString()
        }.getOrNull()
        if (!binderResult.isNullOrBlank()) return binderResult

        val out = runCommand(listOf("dumpsys", "activity", "activities"), timeoutMs = 1_500L)?.stdout.orEmpty()
        return parseTopResumedActivityComponent(out)
    }

    private fun readPhysicalDisplaySize(): Pair<Int, Int>? {
        val out = runCommand(listOf("wm", "size"), timeoutMs = 1_000L)?.stdout.orEmpty()
        val match = WM_SIZE_REGEX.findAll(out).lastOrNull() ?: return null
        val w = match.groupValues[1].toIntOrNull() ?: return null
        val h = match.groupValues[2].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) w to h else null
    }

    private fun buildLaunchCommand(action: AiKeyAction, config: AiKeyConfig): List<String>? = when (action.type) {
        AiKeyActionType.TODO_VOICE_INPUT -> if (config.voiceFloatingCardEnabled) {
            listOf(
                "am", "start",
                "-n", "$TODO_PACKAGE/.ui.ai.AiVoiceOverlayActivity",
                "--es", EXTRA_VOICE_ACTION, VOICE_ACTION_START,
                "--ez", EXTRA_HOLD_TO_STOP_HINT, config.holdToStopVoiceEnabled.toString(),
            )
        } else {
            listOf(
                "am", "start",
                "-a", "android.intent.action.VIEW",
                "-d", "todoassistant://assistant?voice=1",
                "-p", TODO_PACKAGE,
            )
        }

        AiKeyActionType.TODO_QUICK_ADD -> listOf(
            "am", "start",
            "-n", "$TODO_PACKAGE/.ui.quickadd.QuickAddActivity",
            "--es", "extra_initial_mode", "task",
        )

        AiKeyActionType.TODO_QUICK_TIMER -> listOf(
            "am", "start",
            "-n", "$TODO_PACKAGE/.ui.quickadd.QuickAddActivity",
            "--es", "extra_initial_mode", "timer",
        )

        AiKeyActionType.LAUNCH_URI -> {
            val uri = action.target.trim()
            if (uri.isEmpty()) {
                null
            } else {
                buildList {
                    add("am")
                    add("start")
                    add("-a")
                    add("android.intent.action.VIEW")
                    add("-c")
                    add("android.intent.category.DEFAULT")
                    add("-d")
                    add(uri)
                    if (action.component.isNotBlank()) {
                        add("-n")
                        add(action.component.trim())
                    }
                    if (action.fromDesktop) {
                        add("--ez")
                        add("fromDesktop")
                        add("true")
                    }
                }
            }
        }

        AiKeyActionType.LAUNCH_APP -> {
            val pkg = action.target.trim()
            if (pkg.isEmpty()) {
                null
            } else if (action.component.isNotBlank()) {
                listOf(
                    "am", "start",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER",
                    "-n", action.component.trim(),
                )
            } else {
                val resolved = resolveLauncherComponent(pkg)
                if (resolved != null) {
                    listOf(
                        "am", "start",
                        "-a", "android.intent.action.MAIN",
                        "-c", "android.intent.category.LAUNCHER",
                        "-n", resolved,
                    )
                } else {
                    listOf("monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1")
                }
            }
        }

        AiKeyActionType.SYSTEM_DEFAULT, AiKeyActionType.NONE -> null
    }

    private fun resolveLauncherComponent(packageName: String): String? {
        val out = runCommand(
            listOf(
                "cmd", "package", "resolve-activity",
                "--brief",
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                packageName,
            ),
            timeoutMs = 2_000L,
        )?.stdout.orEmpty()
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && !it.startsWith("priority=") }
    }

    /**
     * Triggers Xiaomi 18's hardware-tuned X-axis prebaked haptic waveform under
     * `VibrationAttributes.USAGE_HARDWARE_FEEDBACK` (50), avoiding the sluggish open-loop
     * `oneshot` buzz while working reliably even in Do Not Disturb (`-f`) and returning
     * immediately (`-B`).
     */
    private fun firePrebakedHapticAsync(effectId: Int) {
        val safeEffectId = effectId.coerceIn(0, 5)
        hapticExecutor.execute {
            val res = runCommand(
                listOf(
                    "cmd", "vibrator_manager", "synced",
                    "-B", "-f",
                    "-u", USAGE_HARDWARE_FEEDBACK.toString(),
                    "prebaked", "-b", safeEffectId.toString(),
                ),
                timeoutMs = 1_000L,
            )
            if (res == null || res.exitCode != 0) {
                // Fallback for devices whose shell cmd does not accept -u 50 prebaked
                runCommand(
                    listOf("cmd", "vibrator_manager", "synced", "-B", "prebaked", "-b", safeEffectId.toString()),
                    timeoutMs = 1_000L,
                )
            }
        }
    }

    private fun readSystemSetting(key: String): String? {
        val raw = runCommand(listOf("settings", "get", "system", key), timeoutMs = 1_500L)
            ?.stdout
            ?.trim()
        return if (raw.isNullOrBlank() || raw == "null") null else raw
    }

    private fun writeSystemSetting(key: String, value: String): Boolean {
        val res = runCommand(listOf("settings", "put", "system", key, value), timeoutMs = 1_500L)
        return res != null && res.exitCode == 0
    }

    private fun restoreSingleSystemSetting(key: String, savedValue: String?): Boolean {
        val cmd = if (savedValue.isNullOrBlank() || savedValue == AiKeyConfig.SAVED_SYSTEM_NULL_SENTINEL || savedValue == "null") {
            listOf("settings", "delete", "system", key)
        } else {
            listOf("settings", "put", "system", key, savedValue)
        }
        val res = runCommand(cmd, timeoutMs = 1_500L)
        return res != null && res.exitCode == 0
    }

    private fun persistConfig(config: AiKeyConfig) {
        runCatching {
            val file = File(CONFIG_CACHE_PATH)
            val tmp = File("$CONFIG_CACHE_PATH.tmp")
            tmp.writeText(AiKeyJson.encodeToString(config), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(AiKeyJson.encodeToString(config), Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }.onFailure { err ->
            Log.w(TAG, "PERSIST_CONFIG_FAIL err=${err.message}")
        }
    }

    private fun loadPersistedConfig(): AiKeyConfig? = runCatching {
        val file = File(CONFIG_CACHE_PATH)
        if (!file.isFile) return@runCatching null
        AiKeyJson.decodeFromString<AiKeyConfig>(file.readText(Charsets.UTF_8)).normalized()
    }.getOrNull()

    private data class CmdOutput(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runCommand(args: List<String>, timeoutMs: Long): CmdOutput? = runCatching {
        val process = ProcessBuilder(args).start()
        val stdoutBuilder = StringBuilder()
        val stderrBuilder = StringBuilder()
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { stdoutBuilder.append(it.readText()) }
            }
        }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { stderrBuilder.append(it.readText()) }
            }
        }
        outThread.start()
        errThread.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return@runCatching null
        }
        outThread.join(300L)
        errThread.join(300L)
        CmdOutput(
            exitCode = process.exitValue(),
            stdout = stdoutBuilder.toString(),
            stderr = stderrBuilder.toString(),
        )
    }.onFailure { err ->
        Log.w(TAG, "CMD_FAIL cmd=${args.joinToString(" ")} err=${err.message}")
    }.getOrNull()

    private fun sleepInterruptibly(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        false
    }

    companion object {
        private const val TAG = "TodoAiKeyDaemon"
        private const val TODO_PACKAGE = "com.todoassistant"
        private const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
        private const val SETTING_DOUBLE_CLICK = "double_click_mi_ai_key"
        private const val SETTING_LONG_PRESS = "long_press_mi_ai_key"
        private const val CONFIG_CACHE_PATH = "/data/local/tmp/todoassistant_ai_key_config.json"
        private const val EXTRA_VOICE_ACTION = "extra_voice_action"
        private const val EXTRA_HOLD_TO_STOP_HINT = "extra_hold_to_stop_hint"
        private const val VOICE_ACTION_START = "start"
        private const val VOICE_ACTION_STOP = "stop"
        private const val USAGE_HARDWARE_FEEDBACK = 50
        private const val AUTO_TAP_CONTAINER_WAIT_MS = 6_000L
        private const val AUTO_TAP_NODE_WAIT_MS = 4_500L
        private const val AUTO_TAP_MAX_ATTEMPTS = 3
        private val TOP_RESUMED_REGEX = Regex("""topResumedActivity=ActivityRecord\{[^\s]+\s+u\d+\s+([^\s\}]+)""")
        private val WM_SIZE_REGEX = Regex("""(\d+)x(\d+)""")

        internal fun parseTopResumedActivityComponent(dumpsysOutput: String): String? =
            TOP_RESUMED_REGEX.find(dumpsysOutput)?.groupValues?.getOrNull(1)
    }
}
