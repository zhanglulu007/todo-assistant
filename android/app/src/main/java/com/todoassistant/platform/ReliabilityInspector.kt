package com.todoassistant.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.TestReminderReceiver
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

enum class ReliabilityTier(val labelZh: String) {
    REQUIRED("必需"),
    RECOMMENDED("推荐"),
    OPTIONAL("可选"),
}

enum class ReliabilityStatus {
    READY,
    WARNING,
    MISSING,
    INFO,
}

enum class ReliabilityCheckId {
    NOTIFICATIONS,
    V2_CHANNELS,
    FULL_SCREEN_AND_ALARM,
    EXACT_ALARM,
    BATTERY_OPTIMIZATION,
    HYPEROS_AUTOSTART,
    HYPEROS_LOCKSCREEN_AND_POPUP,
    LIVE_UPDATE,
    HYPER_ISLAND,
    ALARM_BYPASS_DND,
    FEATURE_PERMISSIONS,
}

data class ReliabilityCheckItem(
    val id: ReliabilityCheckId,
    val title: String,
    val description: String,
    val statusText: String,
    val status: ReliabilityStatus,
    val tier: ReliabilityTier,
    val actionLabel: String?,
    val supportsManualConfirm: Boolean = false,
    val manualConfirmed: Boolean = false,
)

data class ReliabilityReport(
    val items: List<ReliabilityCheckItem> = emptyList(),
    val scoredReadyCount: Int = 0,
    val scoredTotalCount: Int = 0,
    val requiredMissingCount: Int = 0,
    val isXiaomiDevice: Boolean = false,
    val lastTestResult: String? = null,
) {
    val allRequiredReady: Boolean get() = requiredMissingCount == 0
    val allScoredReady: Boolean get() = scoredTotalCount > 0 && scoredReadyCount >= scoredTotalCount
}

/**
 * T-E1 / `02-交互与易用性改造.md` §3.2:
 * Comprehensive 11-item reliability inspection engine backing Onboarding, Today warning banner,
 * Settings badge, and the Reliability Center screen.
 */
@Singleton
class ReliabilityInspector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
    private val todoRepository: TodoRepository,
    private val liveUpdateDiagnostics: LiveUpdateDiagnostics,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)

    val isXiaomiFamily: Boolean
        get() = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true) ||
            Build.BRAND.equals("POCO", ignoreCase = true)

    fun isNotificationPermissionGranted(): Boolean {
        val runtimeGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        return runtimeGranted && notificationManager.areNotificationsEnabled()
    }

    fun canUseFullScreenIntent(): Boolean = notificationManager.canUseFullScreenIntent()

    fun isIgnoringBatteryOptimizations(): Boolean =
        powerManager.isIgnoringBatteryOptimizations(context.packageName)

    suspend fun inspectAll(): ReliabilityReport {
        NotificationChannelRegistry.ensureChannels(context)
        val notifOk = isNotificationPermissionGranted()
        val exactAlarmOk = alarmManager.canScheduleExactAlarms()
        val batteryOk = isIgnoringBatteryOptimizations()
        val fullScreenOk = canUseFullScreenIntent()

        val coreChannels = NotificationChannelRegistry.inspectReminderChannels(context)
        val degradedChannels = coreChannels.filter { it.isDegraded }
        val channelsOk = notifOk && degradedChannels.isEmpty()

        val hasAlarmTasks = runCatching {
            todoRepository.observeAllTasksWithDetails().first().any { !it.task.archived && it.task.ackMode == AckMode.ALARM }
        }.getOrDefault(false)
        val alarmChannel = coreChannels.firstOrNull { it.channelId == NotificationChannelRegistry.CHANNEL_ALARM_V2 }
        val alarmFullOk = fullScreenOk && (alarmChannel?.isDegraded != true)

        val autostartConfirmed = preferencesRepository.hyperosAutostartConfirmedFlow.first()
        val lockscreenConfirmed = preferencesRepository.hyperosLockscreenConfirmedFlow.first()
        val bgPopupConfirmed = preferencesRepository.hyperosBgPopupConfirmedFlow.first()
        val hyperLockAndPopupOk = lockscreenConfirmed && bgPopupConfirmed

        val isApi36Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
        val canPostPromoted = liveUpdateDiagnostics.canPostPromotedNotifications()
        val lastLivePromoted = preferencesRepository.lastLiveUpdatePromotedFlow.first()
        val lastLiveDetail = preferencesRepository.lastLiveUpdateDetailFlow.first()
        val hyperIslandEnabled = preferencesRepository.hyperIslandEnabledFlow.first()
        val hyperIslandCap = HyperIslandSupport.inspect(context)
        val hyperSupported = hyperIslandCap.protocolVersion >= 3
        val hyperHasFocus = hyperIslandCap.canShowFocus
        val lastTestResult = preferencesRepository.lastTestReminderResultFlow.first()

        val alarmCanBypassDnd = alarmChannel?.canBypassDnd == true

        val calOk = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val camOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        val items = buildList {
            // 1. Notifications
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.NOTIFICATIONS,
                    title = "通知权限",
                    description = "按时接收待办提醒与计时到点通知。未开启时所有提醒将无法弹出。",
                    statusText = if (notifOk) "已开启" else "未开启",
                    status = if (notifOk) ReliabilityStatus.READY else ReliabilityStatus.MISSING,
                    tier = ReliabilityTier.REQUIRED,
                    actionLabel = if (notifOk) "通知设置" else "去开启",
                ),
            )

            // 2. v2 Reminder channels health
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.V2_CHANNELS,
                    title = "提醒渠道与声音",
                    description = "确认「到点提醒 / 需确认 / 强提醒」渠道未被静音或降级，避免错过重要事项。",
                    statusText = if (channelsOk) {
                        "全部正常"
                    } else if (!notifOk) {
                        "请先开启通知权限"
                    } else {
                        "${degradedChannels.size} 个渠道被静音或关闭"
                    },
                    status = if (channelsOk) ReliabilityStatus.READY else ReliabilityStatus.MISSING,
                    tier = ReliabilityTier.REQUIRED,
                    actionLabel = "检查渠道",
                ),
            )

            // 3. Full-Screen Intent & alarm_v2
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.FULL_SCREEN_AND_ALARM,
                    title = "全屏通知与强提醒",
                    description = "锁屏时强提醒会像闹钟一样全屏弹出并持续响铃。未开启时只会显示普通通知。",
                    statusText = if (alarmFullOk) "已就绪" else if (!fullScreenOk) "未允许全屏通知" else "强提醒渠道异常",
                    status = if (alarmFullOk) ReliabilityStatus.READY else if (hasAlarmTasks) ReliabilityStatus.MISSING else ReliabilityStatus.WARNING,
                    tier = if (hasAlarmTasks) ReliabilityTier.REQUIRED else ReliabilityTier.RECOMMENDED,
                    actionLabel = if (alarmFullOk) "查看设置" else "去开启",
                ),
            )

            // 4. Exact Alarm
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.EXACT_ALARM,
                    title = "精确闹钟",
                    description = "允许系统在熄屏待机时准点唤醒，确保到点提醒与计时不延迟。",
                    statusText = if (exactAlarmOk) "系统已允许" else "未允许",
                    status = if (exactAlarmOk) ReliabilityStatus.READY else ReliabilityStatus.MISSING,
                    tier = ReliabilityTier.REQUIRED,
                    actionLabel = if (exactAlarmOk) null else "去开启",
                ),
            )

            // 5. Battery optimization
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.BATTERY_OPTIMIZATION,
                    title = "省电策略「无限制」",
                    description = "避免系统后台冻结进程导致闹钟延迟或小部件不刷新。",
                    statusText = if (batteryOk) "已忽略电池优化" else "受省电策略限制",
                    status = if (batteryOk) ReliabilityStatus.READY else ReliabilityStatus.WARNING,
                    tier = ReliabilityTier.RECOMMENDED,
                    actionLabel = if (batteryOk) "电池设置" else "去设置",
                ),
            )

            // 6. HyperOS Autostart
            if (isXiaomiFamily) {
                add(
                    ReliabilityCheckItem(
                        id = ReliabilityCheckId.HYPEROS_AUTOSTART,
                        title = "HyperOS 自启动",
                        description = "开机或被系统清理后重新接管闹钟调度。未开启时重启手机可能漏提醒。",
                        statusText = if (autostartConfirmed) "已确认开启" else "需手动确认",
                        status = if (autostartConfirmed) ReliabilityStatus.READY else ReliabilityStatus.WARNING,
                        tier = ReliabilityTier.RECOMMENDED,
                        actionLabel = if (autostartConfirmed) "查看设置" else "去开启",
                        supportsManualConfirm = true,
                        manualConfirmed = autostartConfirmed,
                    ),
                )

                // 7. HyperOS Lockscreen & Background Popup
                add(
                    ReliabilityCheckItem(
                        id = ReliabilityCheckId.HYPEROS_LOCKSCREEN_AND_POPUP,
                        title = "锁屏显示与后台弹出界面",
                        description = "HyperOS 下强提醒全屏响铃需开启「锁屏显示」与「后台弹出界面」。",
                        statusText = if (hyperLockAndPopupOk) "已确认开启" else "需手动确认",
                        status = if (hyperLockAndPopupOk) ReliabilityStatus.READY else ReliabilityStatus.WARNING,
                        tier = ReliabilityTier.RECOMMENDED,
                        actionLabel = "权限设置",
                        supportsManualConfirm = true,
                        manualConfirmed = hyperLockAndPopupOk,
                    ),
                )
            }

            // 8. Live Update (Android 16+)
            val liveText = when {
                !isApi36Plus -> "需 Android 16 及以上系统"
                !canPostPromoted -> "未开启实时活动权限"
                lastLivePromoted == true -> "已晋升为状态栏实时活动"
                lastLivePromoted == false -> "已授权（最近一次未晋升：${lastLiveDetail ?: "系统限制"}）"
                else -> "已授权，启动计时后自动展示"
            }
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.LIVE_UPDATE,
                    title = "实时活动（Live Update）",
                    description = "计时进行中在状态栏与锁屏常驻实时倒计时胶囊。",
                    statusText = liveText,
                    status = when {
                        !isApi36Plus -> ReliabilityStatus.INFO
                        canPostPromoted -> ReliabilityStatus.READY
                        else -> ReliabilityStatus.WARNING
                    },
                    tier = ReliabilityTier.OPTIONAL,
                    actionLabel = if (isApi36Plus) "系统设置" else null,
                ),
            )

            // 9. HyperOS Super Island
            val islandText = when {
                !hyperSupported -> "当前设备不支持（自动使用标准实时活动）"
                !hyperIslandEnabled -> "已在显示设置中关闭"
                !hyperHasFocus -> "设备支持，需系统授权焦点通知"
                else -> "已支持（协议 v${hyperIslandCap.protocolVersion}）"
            }
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.HYPER_ISLAND,
                    title = "小米超级岛（实验）",
                    description = "计时与响铃时在顶部灵动岛展示实时状态；不可用时自动回退标准通知。",
                    statusText = islandText,
                    status = if (hyperSupported && hyperHasFocus && hyperIslandEnabled) {
                        ReliabilityStatus.READY
                    } else {
                        ReliabilityStatus.INFO
                    },
                    tier = ReliabilityTier.OPTIONAL,
                    actionLabel = if (hyperSupported && !hyperHasFocus) "通知设置" else null,
                ),
            )

            // 10. DND bypass on alarm_v2 (user-controlled per 01 §2.2)
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.ALARM_BYPASS_DND,
                    title = "勿扰模式时允许强提醒",
                    description = "如需在系统勿扰下仍让强提醒响铃，请在「强提醒」渠道手动开启「忽略勿扰」。",
                    statusText = if (alarmCanBypassDnd) "已开启忽略勿扰" else "遵循系统勿扰",
                    status = if (alarmCanBypassDnd) ReliabilityStatus.READY else ReliabilityStatus.INFO,
                    tier = ReliabilityTier.OPTIONAL,
                    actionLabel = "渠道设置",
                ),
            )

            // 11. Feature permissions summary
            val featParts = listOf(
                "日历" to calOk,
                "麦克风" to micOk,
                "相机" to camOk,
            ).joinToString(" · ") { (name, ok) -> if (ok) "$name ✓" else "$name 未授权" }
            add(
                ReliabilityCheckItem(
                    id = ReliabilityCheckId.FEATURE_PERMISSIONS,
                    title = "功能权限（按需授权）",
                    description = "仅在使用系统日历同步、语音输入或扫码配对时请求。",
                    statusText = featParts,
                    status = ReliabilityStatus.INFO,
                    tier = ReliabilityTier.OPTIONAL,
                    actionLabel = "应用权限",
                ),
            )
        }

        val scored = items.filter { it.tier == ReliabilityTier.REQUIRED || it.tier == ReliabilityTier.RECOMMENDED }
        val scoredReady = scored.count { it.status == ReliabilityStatus.READY }
        val requiredMissing = items.count { it.tier == ReliabilityTier.REQUIRED && it.status != ReliabilityStatus.READY }

        return ReliabilityReport(
            items = items,
            scoredReadyCount = scoredReady,
            scoredTotalCount = scored.size,
            requiredMissingCount = requiredMissing,
            isXiaomiDevice = isXiaomiFamily,
            lastTestResult = lastTestResult,
        )
    }

    @SuppressLint("BatteryLife")
    fun createActionIntent(id: ReliabilityCheckId): Intent {
        val packageUri = Uri.parse("package:${context.packageName}")
        val candidate = when (id) {
            ReliabilityCheckId.NOTIFICATIONS, ReliabilityCheckId.HYPER_ISLAND ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }

            ReliabilityCheckId.V2_CHANNELS ->
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, NotificationChannelRegistry.CHANNEL_REMINDER_V2)
                }

            ReliabilityCheckId.FULL_SCREEN_AND_ALARM ->
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, packageUri)

            ReliabilityCheckId.EXACT_ALARM ->
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)

            ReliabilityCheckId.BATTERY_OPTIMIZATION -> {
                if (isIgnoringBatteryOptimizations()) {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                } else {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
                }
            }

            ReliabilityCheckId.HYPEROS_AUTOSTART ->
                resolveXiaomiAutoStartIntent() ?: createAppDetailsIntent(packageUri)

            ReliabilityCheckId.HYPEROS_LOCKSCREEN_AND_POPUP ->
                resolveMiuiPermEditorIntent() ?: createAppDetailsIntent(packageUri)

            ReliabilityCheckId.LIVE_UPDATE ->
                liveUpdateDiagnostics.createPromotionSettingsIntent()

            ReliabilityCheckId.ALARM_BYPASS_DND ->
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, NotificationChannelRegistry.CHANNEL_ALARM_V2)
                }

            ReliabilityCheckId.FEATURE_PERMISSIONS ->
                createAppDetailsIntent(packageUri)
        }

        val resolved = if (canResolve(candidate)) {
            candidate
        } else if (id == ReliabilityCheckId.V2_CHANNELS || id == ReliabilityCheckId.ALARM_BYPASS_DND || id == ReliabilityCheckId.LIVE_UPDATE) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }.takeIf(::canResolve) ?: createAppDetailsIntent(packageUri)
        } else {
            createAppDetailsIntent(packageUri)
        }
        return resolved.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun createChannelSettingsIntent(channelId: String): Intent {
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
        }
        val resolved = if (canResolve(intent)) {
            intent
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }
        return resolved.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun scheduleTestReminder(delaySeconds: Int = 10): Long {
        val triggerAtMs = System.currentTimeMillis() + delaySeconds * 1_000L
        val intent = Intent(context, TestReminderReceiver::class.java).apply {
            action = AlarmConstants.ACTION_TEST_REMINDER_FIRE
        }
        val pi = PendingIntent.getBroadcast(
            context,
            900_999,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        return triggerAtMs
    }

    private fun resolveXiaomiAutoStartIntent(): Intent? {
        val miuiIntent = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            )
        }
        return miuiIntent.takeIf(::canResolve)
    }

    private fun resolveMiuiPermEditorIntent(): Intent? {
        val permEditor = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            putExtra("extra_pkgname", context.packageName)
        }
        return permEditor.takeIf(::canResolve)
    }

    private fun createAppDetailsIntent(packageUri: Uri): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)

    private fun canResolve(intent: Intent): Boolean =
        intent.resolveActivity(context.packageManager) != null
}
