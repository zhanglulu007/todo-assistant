package com.todoassistant.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

enum class PermissionCheckId {
    NOTIFICATIONS,
    EXACT_ALARM,
    BATTERY_OPTIMIZATION,
    FULL_SCREEN_INTENT,
    XIAOMI_AUTOSTART,
    NOTIFICATION_CHANNEL,
}

enum class PermissionBadgeState {
    GRANTED,
    MISSING,
    MANUAL_CHECK,
}

data class PermissionCheckItem(
    val id: PermissionCheckId,
    val title: String,
    val subtitle: String,
    val statusText: String,
    val state: PermissionBadgeState,
    val actionLabel: String,
)

@Singleton
class PermissionStatusChecker @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)

    fun isNotificationPermissionGranted(): Boolean {
        val runtimeGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        return runtimeGranted && notificationManager.areNotificationsEnabled()
    }

    fun inspectAll(): List<PermissionCheckItem> {
        val notificationsOk = isNotificationPermissionGranted()
        val exactAlarmOk = alarmManager.canScheduleExactAlarms()
        val ignoringBatteryOk = powerManager.isIgnoringBatteryOptimizations(context.packageName)
        val fullScreenOk = notificationManager.canUseFullScreenIntent()

        val channel = notificationManager.getNotificationChannel(NotificationChannelRegistry.CHANNEL_REMINDER_V2)
        val channelImportance = channel?.importance ?: NotificationManager.IMPORTANCE_NONE
        val channelOk = notificationsOk && channel != null && channelImportance >= NotificationManager.IMPORTANCE_HIGH
        val channelDetail = when {
            channel == null -> "渠道未初始化"
            channelImportance == NotificationManager.IMPORTANCE_NONE -> "渠道已被关闭"
            channelImportance < NotificationManager.IMPORTANCE_HIGH -> "重要级别偏低（无悬浮弹窗）"
            !notificationsOk -> "通知总开关未开启"
            else -> "高优先级（悬浮/声音/震动/锁屏）"
        }

        val isXiaomiFamily = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
            Build.BRAND.equals("Redmi", ignoreCase = true) ||
            Build.BRAND.equals("POCO", ignoreCase = true)
        val hasMiuiAutoStartActivity = resolveXiaomiAutoStartIntent() != null

        return listOf(
            PermissionCheckItem(
                id = PermissionCheckId.NOTIFICATIONS,
                title = "通知权限",
                subtitle = "POST_NOTIFICATIONS · 允许发送到期提醒通知",
                statusText = if (notificationsOk) "已授权" else "未授权",
                state = if (notificationsOk) PermissionBadgeState.GRANTED else PermissionBadgeState.MISSING,
                actionLabel = if (notificationsOk) "通知设置" else "去授权",
            ),
            PermissionCheckItem(
                id = PermissionCheckId.EXACT_ALARM,
                title = "精确闹钟权限",
                subtitle = "USE_EXACT_ALARM / setAlarmClock · 保证准点触发",
                statusText = if (exactAlarmOk) "已允许" else "未允许",
                state = if (exactAlarmOk) PermissionBadgeState.GRANTED else PermissionBadgeState.MISSING,
                actionLabel = "闹钟设置",
            ),
            PermissionCheckItem(
                id = PermissionCheckId.BATTERY_OPTIMIZATION,
                title = "忽略电池优化",
                subtitle = "HyperOS 省电策略建议设为「无限制」",
                statusText = if (ignoringBatteryOk) "已忽略" else "受省电限制",
                state = if (ignoringBatteryOk) PermissionBadgeState.GRANTED else PermissionBadgeState.MISSING,
                actionLabel = if (ignoringBatteryOk) "电池设置" else "去设置",
            ),
            PermissionCheckItem(
                id = PermissionCheckId.FULL_SCREEN_INTENT,
                title = "全屏通知权限",
                subtitle = "USE_FULL_SCREEN_INTENT · 锁屏强提醒必需",
                statusText = if (fullScreenOk) "已允许" else "未允许",
                state = if (fullScreenOk) PermissionBadgeState.GRANTED else PermissionBadgeState.MISSING,
                actionLabel = "全屏设置",
            ),
            run {
                val autoStartOp = if (isXiaomiFamily) {
                    MiuiAppOpsInspector.checkOp(context, MiuiAppOpsInspector.OP_AUTO_START)
                } else {
                    MiuiOpState.UNAVAILABLE
                }
                val (statusText, state) = when (autoStartOp) {
                    MiuiOpState.ALLOWED -> "已开启" to PermissionBadgeState.GRANTED
                    MiuiOpState.DENIED -> "未开启" to PermissionBadgeState.MISSING
                    MiuiOpState.UNAVAILABLE ->
                        (if (hasMiuiAutoStartActivity) "需手动确认" else "打开应用详情") to PermissionBadgeState.MANUAL_CHECK
                }
                PermissionCheckItem(
                    id = PermissionCheckId.XIAOMI_AUTOSTART,
                    title = "小米自启动管理",
                    subtitle = if (isXiaomiFamily) {
                        "HyperOS 必选：允许自启动，否则后台/重启后可能拦截闹钟"
                    } else {
                        "非小米机型可在应用详情中检查后台启动策略"
                    },
                    statusText = statusText,
                    state = state,
                    actionLabel = if (state == PermissionBadgeState.GRANTED) "查看设置" else "去开启",
                )
            },
            PermissionCheckItem(
                id = PermissionCheckId.NOTIFICATION_CHANNEL,
                title = "系统通知渠道设置",
                subtitle = "确认「提醒」渠道已开启锁屏通知、悬浮通知和声音",
                statusText = channelDetail,
                state = if (channelOk) PermissionBadgeState.GRANTED else PermissionBadgeState.MISSING,
                actionLabel = "渠道设置",
            ),
        )
    }

    @SuppressLint("BatteryLife")
    fun createSettingsIntent(id: PermissionCheckId): Intent {
        val packageUri = Uri.parse("package:${context.packageName}")
        val candidate = when (id) {
            PermissionCheckId.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }

            PermissionCheckId.EXACT_ALARM -> Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)

            PermissionCheckId.BATTERY_OPTIMIZATION -> {
                if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                } else {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
                }
            }

            PermissionCheckId.FULL_SCREEN_INTENT -> Intent(
                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                packageUri,
            )

            PermissionCheckId.XIAOMI_AUTOSTART -> resolveXiaomiAutoStartIntent()
                ?: createAppDetailsIntent(packageUri)

            PermissionCheckId.NOTIFICATION_CHANNEL -> Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, NotificationChannelRegistry.CHANNEL_REMINDER_V2)
            }
        }

        val resolved = if (canResolve(candidate)) {
            candidate
        } else if (id == PermissionCheckId.NOTIFICATION_CHANNEL) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            createAppDetailsIntent(packageUri)
        }
        return resolved.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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

    private fun createAppDetailsIntent(packageUri: Uri): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)

    private fun canResolve(intent: Intent): Boolean =
        intent.resolveActivity(context.packageManager) != null
}
