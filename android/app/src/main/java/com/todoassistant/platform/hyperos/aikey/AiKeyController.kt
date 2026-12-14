package com.todoassistant.platform.hyperos.aikey

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import com.todoassistant.BuildConfig
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

data class LaunchableAppItem(
    val packageName: String,
    val label: String,
    val component: String,
)

/**
 * Coordinates the HyperOS 4 physical AI Key Shizuku daemon (`AiKeyDaemonService`, UID 2000)
 * with app preferences, Shizuku availability, pinned desktop shortcut discovery, and safe
 * restoration of system `double_click_mi_ai_key` / `long_press_mi_ai_key` defaults.
 */
@Singleton
class AiKeyController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
    private val shizukuAvailability: ShizukuAvailability,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)
    private val bindMutex = Mutex()

    @Volatile
    private var daemonBinder: IAiKeyDaemon? = null
    @Volatile
    private var bindWaiter: CompletableDeferred<IAiKeyDaemon?>? = null
    @Volatile
    private var isBindRequested = false

    private val _daemonStatus = MutableStateFlow(AiKeyDaemonStatus())
    val daemonStatus: StateFlow<AiKeyDaemonStatus> = _daemonStatus.asStateFlow()

    private val _pinnedShortcuts = MutableStateFlow<List<PinnedShortcutItem>>(emptyList())
    val pinnedShortcuts: StateFlow<List<PinnedShortcutItem>> = _pinnedShortcuts.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, AiKeyDaemonService::class.java.name),
        )
            .daemon(true)
            .processNameSuffix(DAEMON_PROCESS_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag(DAEMON_TAG)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val proxy = if (service != null && service.pingBinder()) {
                IAiKeyDaemon.Stub.asInterface(service)
            } else {
                null
            }
            daemonBinder = proxy
            bindWaiter?.complete(proxy)
            Log.i(TAG, "DAEMON_CONNECTED ok=${proxy != null}")
            appScope.launch {
                val cfg = preferencesRepository.getAiKeyConfig()
                if (proxy != null && cfg.enabled) {
                    pushConfigToDaemonLocked(proxy, cfg)
                }
                refreshStatusInternal()
                if (proxy != null) {
                    refreshPinnedShortcutsInternal()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "DAEMON_DISCONNECTED")
            daemonBinder = null
            isBindRequested = false
            bindWaiter?.complete(null)
            _daemonStatus.value = buildLocalFallbackStatus(error = null)
        }
    }

    fun isHyperOsDevice(): Boolean = HyperIslandSupport.isXiaomiHyperOs()

    /**
     * Starts reactive synchronization between Shizuku state, saved [AiKeyConfig],
     * and the standalone UID 2000 [AiKeyDaemonService].
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        if (!isHyperOsDevice()) return

        appScope.launch {
            combine(
                shizukuAvailability.snapshot,
                preferencesRepository.aiKeyConfigFlow,
            ) { shizuku, config -> shizuku.isReady to config }.collect { (shizukuReady, config) ->
                syncDaemonWithConfig(shizukuReady = shizukuReady, config = config)
            }
        }
    }

    suspend fun updateConfig(transform: (AiKeyConfig) -> AiKeyConfig): AiKeyConfig {
        val current = preferencesRepository.getAiKeyConfig()
        var next = transform(current).normalized()

        // Capture original HyperOS Settings.System values once before muting them.
        if (next.enabled) {
            if (next.doubleClickAction.mutesSystemSlot && next.savedSystemDoubleClick == null) {
                val currentSys = readSystemSettingOrNull(SETTING_DOUBLE_CLICK)
                if (currentSys != "none") {
                    next = next.copy(
                        savedSystemDoubleClick = currentSys ?: AiKeyConfig.SAVED_SYSTEM_NULL_SENTINEL,
                    )
                }
            }
            if (next.longPressAction.mutesSystemSlot && next.savedSystemLongPress == null) {
                val currentSys = readSystemSettingOrNull(SETTING_LONG_PRESS)
                if (currentSys != "none") {
                    next = next.copy(
                        savedSystemLongPress = currentSys ?: AiKeyConfig.SAVED_SYSTEM_NULL_SENTINEL,
                    )
                }
            }
        }

        preferencesRepository.setAiKeyConfig(next)
        return next
    }

    suspend fun refreshStatus(): AiKeyDaemonStatus = withContext(Dispatchers.IO) {
        shizukuAvailability.refresh()
        val cfg = preferencesRepository.getAiKeyConfig()
        if (cfg.enabled && shizukuAvailability.isReady() && daemonBinder?.asBinder()?.pingBinder() != true) {
            bindMutex.withLock {
                ensureBoundLocked()
            }
        }
        refreshStatusInternal()
    }

    suspend fun refreshPinnedShortcuts(): List<PinnedShortcutItem> = withContext(Dispatchers.IO) {
        refreshPinnedShortcutsInternal()
    }

    /**
     * Immediately fires a hardware prebaked X-axis haptic preview for [style] (preferring the
     * UID 2000 daemon so the feel is 100% identical to real AI key triggers, with local
     * [VibratorManager] fallback when Shizuku is unbound).
     */
    suspend fun previewHapticStyle(style: AiKeyHapticStyle, isLongPress: Boolean = false) =
        withContext(Dispatchers.IO) {
            val effectId = if (isLongPress) style.longPressEffectId else style.clickEffectId
            val binder = daemonBinder?.takeIf { it.asBinder().pingBinder() }
            if (binder != null) {
                val ok = runCatching { binder.previewHaptic(effectId) }.getOrDefault(false)
                if (ok) return@withContext
            }
            previewHapticLocally(effectId)
        }

    /**
     * Executes an [AiKeyAction] immediately (via UID 2000 daemon when bound, or local fallback).
     */
    suspend fun testAction(action: AiKeyAction): Boolean = withContext(Dispatchers.IO) {
        if (!action.isCustomHandled) return@withContext false
        val binder = daemonBinder?.takeIf { it.asBinder().pingBinder() }
        if (binder != null) {
            val ok = runCatching {
                binder.triggerActionJson(AiKeyJson.encodeToString(action))
            }.getOrDefault(false)
            if (ok) return@withContext true
        }
        val cfg = preferencesRepository.getAiKeyConfig()
        launchLocallyFallback(action, cfg)
    }

    /**
     * Disables AI key interception, restores HyperOS original `double_click_mi_ai_key` /
     * `long_press_mi_ai_key` values, and tears down the daemon process cleanly.
     */
    suspend fun restoreSystemDefaults(): Boolean = withContext(Dispatchers.IO) {
        _busy.value = true
        try {
            val current = preferencesRepository.getAiKeyConfig()
            val updated = current.copy(enabled = false)
            preferencesRepository.setAiKeyConfig(updated)

            if (!shizukuAvailability.isReady()) {
                _daemonStatus.value = buildLocalFallbackStatus(error = "Shizuku 未就绪，无法写入系统设置")
                return@withContext false
            }

            bindMutex.withLock {
                val binder = ensureBoundLocked() ?: return@withLock false
                val ok = runCatching {
                    binder.restoreSystemDefaults(
                        current.savedSystemDoubleClick,
                        current.savedSystemLongPress,
                    )
                }.getOrDefault(false)
                unbindLocked(removeDaemon = true)
                _daemonStatus.value = buildLocalFallbackStatus(error = null)
                ok
            }
        } finally {
            _busy.value = false
        }
    }

    suspend fun listLaunchableApps(): List<LaunchableAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())

        val seen = HashSet<String>()
        resolved.mapNotNull { info ->
            val act = info.activityInfo ?: return@mapNotNull null
            val pkg = act.packageName ?: return@mapNotNull null
            if (!seen.add(pkg)) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                ?.trim()
                ?.ifBlank { pkg }
                ?: pkg
            LaunchableAppItem(
                packageName = pkg,
                label = label,
                component = "$pkg/${act.name}",
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    private suspend fun syncDaemonWithConfig(shizukuReady: Boolean, config: AiKeyConfig) {
        bindMutex.withLock {
            if (!shizukuReady) {
                daemonBinder = null
                isBindRequested = false
                _daemonStatus.value = buildLocalFallbackStatus(
                    error = if (config.enabled) "等待 Shizuku 就绪后自动激活监听" else null,
                )
                return
            }

            if (config.enabled) {
                val binder = ensureBoundLocked()
                if (binder != null) {
                    pushConfigToDaemonLocked(binder, config)
                    refreshStatusInternal()
                    if (_pinnedShortcuts.value.isEmpty()) {
                        refreshPinnedShortcutsInternal()
                    }
                } else {
                    _daemonStatus.value = buildLocalFallbackStatus(
                        error = "Shizuku 后台守护服务连接超时，请点击「刷新状态」重试",
                    )
                }
            } else {
                val existing = daemonBinder?.takeIf { it.asBinder().pingBinder() }
                if (existing != null) {
                    runCatching {
                        existing.updateConfigJson(AiKeyJson.encodeToString(config))
                    }
                    unbindLocked(removeDaemon = true)
                } else if (isBindRequested) {
                    unbindLocked(removeDaemon = true)
                }
                _daemonStatus.value = buildLocalFallbackStatus(error = null)
            }
        }
    }

    private suspend fun ensureBoundLocked(): IAiKeyDaemon? {
        val existing = daemonBinder
        if (existing != null && existing.asBinder().pingBinder()) {
            return existing
        }
        if (!shizukuAvailability.isReady()) return null

        val waiter = CompletableDeferred<IAiKeyDaemon?>()
        bindWaiter = waiter
        isBindRequested = true

        val requested = runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            true
        }.onFailure { err ->
            Log.w(TAG, "BIND_USER_SERVICE_FAIL err=${err.message}")
            isBindRequested = false
            waiter.complete(null)
        }.getOrDefault(false)

        if (!requested) return null
        return withTimeoutOrNull(BIND_TIMEOUT_MS) { waiter.await() }
    }

    private fun unbindLocked(removeDaemon: Boolean) {
        runCatching {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, removeDaemon)
        }.onFailure { err ->
            Log.w(TAG, "UNBIND_USER_SERVICE_ERR err=${err.message}")
        }
        daemonBinder = null
        isBindRequested = false
    }

    private fun pushConfigToDaemonLocked(binder: IAiKeyDaemon, config: AiKeyConfig) {
        runCatching {
            binder.updateConfigJson(AiKeyJson.encodeToString(config))
        }.onFailure { err ->
            Log.w(TAG, "PUSH_CONFIG_FAIL err=${err.message}")
        }
    }

    private fun refreshStatusInternal(): AiKeyDaemonStatus {
        val binder = daemonBinder?.takeIf { it.asBinder().pingBinder() }
        val status = if (binder != null) {
            runCatching {
                val raw = binder.statusJson
                AiKeyJson.decodeFromString<AiKeyDaemonStatus>(raw)
            }.getOrElse { err ->
                buildLocalFallbackStatus(error = "状态读取失败：${err.message}")
            }
        } else {
            buildLocalFallbackStatus(error = null)
        }
        _daemonStatus.value = status
        return status
    }

    private fun refreshPinnedShortcutsInternal(): List<PinnedShortcutItem> {
        val binder = daemonBinder?.takeIf { it.asBinder().pingBinder() }
        val discovered = if (binder != null) {
            runCatching {
                val raw = binder.listPinnedShortcutsJson()
                AiKeyJson.decodeFromString<List<PinnedShortcutItem>>(raw)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val merged = LinkedHashMap<String, PinnedShortcutItem>()
        discovered.forEach { item ->
            merged["${item.packageName}|${item.id}"] = item
        }
        // Always include the known 胖乖生活 Alipay preset if Alipay is installed and not already listed.
        val alipayInstalled = runCatching {
            context.packageManager.getPackageInfo(ALIPAY_PACKAGE, 0)
            true
        }.getOrDefault(false)
        val pangguaiKey = "$ALIPAY_PACKAGE|${AiKeyAction.PANGGUAI_ALIPAY_APP_ID}"
        if (alipayInstalled && pangguaiKey !in merged) {
            merged[pangguaiKey] = PinnedShortcutItem(
                id = AiKeyAction.PANGGUAI_ALIPAY_APP_ID,
                packageName = ALIPAY_PACKAGE,
                label = "胖乖生活",
                launchUri = AiKeyAction.PANGGUAI_ALIPAY_URI,
                fromDesktop = true,
            )
        }

        val list = merged.values.toList()
        _pinnedShortcuts.value = list
        return list
    }

    private fun buildLocalFallbackStatus(error: String?): AiKeyDaemonStatus = AiKeyDaemonStatus(
        serviceBound = false,
        listening = false,
        enabled = false,
        devicePath = null,
        systemDoubleClickValue = readSystemSettingOrNull(SETTING_DOUBLE_CLICK),
        systemLongPressValue = readSystemSettingOrNull(SETTING_LONG_PRESS),
        error = error,
    )

    private fun readSystemSettingOrNull(key: String): String? = runCatching {
        Settings.System.getString(context.contentResolver, key)?.takeIf { it.isNotBlank() && it != "null" }
    }.getOrNull()

    private fun previewHapticLocally(effectId: Int) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            val predefined = when (effectId) {
                1 -> VibrationEffect.EFFECT_DOUBLE_CLICK
                2 -> VibrationEffect.EFFECT_TICK
                5 -> VibrationEffect.EFFECT_HEAVY_CLICK
                else -> VibrationEffect.EFFECT_CLICK
            }
            val effect = VibrationEffect.createPredefined(predefined)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                vibrator.vibrate(effect)
            }
        }
    }

    private fun launchLocallyFallback(action: AiKeyAction, config: AiKeyConfig): Boolean = runCatching {
        val intent = when (action.type) {
            AiKeyActionType.TODO_VOICE_INPUT -> if (config.voiceFloatingCardEnabled) {
                Intent().setClassName(
                    context.packageName,
                    "com.todoassistant.ui.ai.AiVoiceOverlayActivity",
                )
                    .putExtra("extra_voice_action", "start")
                    .putExtra("extra_hold_to_stop_hint", config.holdToStopVoiceEnabled)
            } else {
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("todoassistant://assistant?voice=1"),
                ).setPackage(context.packageName)
            }

            AiKeyActionType.TODO_QUICK_ADD -> Intent().setClassName(
                context.packageName,
                "com.todoassistant.ui.quickadd.QuickAddActivity",
            ).putExtra("extra_initial_mode", "task")

            AiKeyActionType.TODO_QUICK_TIMER -> Intent().setClassName(
                context.packageName,
                "com.todoassistant.ui.quickadd.QuickAddActivity",
            ).putExtra("extra_initial_mode", "timer")

            AiKeyActionType.LAUNCH_URI -> Intent(
                Intent.ACTION_VIEW,
                Uri.parse(action.target),
            ).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                if (action.component.contains('/')) {
                    ComponentName.unflattenFromString(action.component)?.let { setComponent(it) }
                }
                if (action.fromDesktop) {
                    putExtra("fromDesktop", true)
                }
            }

            AiKeyActionType.LAUNCH_APP -> context.packageManager.getLaunchIntentForPackage(action.target)
                ?: return@runCatching false

            AiKeyActionType.SYSTEM_DEFAULT, AiKeyActionType.NONE -> return@runCatching false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        private const val TAG = "TodoAiKeyController"
        private const val DAEMON_PROCESS_SUFFIX = "ai_key_daemon"
        private const val DAEMON_TAG = "todoassistant_ai_key_daemon"
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val SETTING_DOUBLE_CLICK = "double_click_mi_ai_key"
        private const val SETTING_LONG_PRESS = "long_press_mi_ai_key"
        private const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
    }
}
