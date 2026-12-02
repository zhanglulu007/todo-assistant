package com.todoassistant.platform

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton

data class LiveUpdateCheckResult(
    val apiSupported: Boolean,
    val canPostPromoted: Boolean,
    val hasPromotableCharacteristics: Boolean,
    val isPromotedOngoingActive: Boolean,
    val detail: String,
)

/**
 * T-B3 / 01 §5.2: Self-inspection and settings navigation for Android 16+ Live Updates
 * (`POST_PROMOTED_NOTIFICATIONS` / `FLAG_PROMOTED_ONGOING`).
 */
@Singleton
class LiveUpdateDiagnostics @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    fun canPostPromotedNotifications(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            runCatching { notificationManager.canPostPromotedNotifications() }.getOrDefault(false)
        } else {
            false
        }

    suspend fun verifyPostedNotification(
        notificationId: Int,
        builtNotification: Notification,
    ): LiveUpdateCheckResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return LiveUpdateCheckResult(
                apiSupported = false,
                canPostPromoted = false,
                hasPromotableCharacteristics = false,
                isPromotedOngoingActive = false,
                detail = "Android 15 及以下使用标准常驻计时通知",
            )
        }

        val canPost = canPostPromotedNotifications()
        val hasChars = runCatching { builtNotification.hasPromotableCharacteristics() }.getOrDefault(false)
        // P2-1: NotificationManagerService enqueues notify() asynchronously; retry briefly before concluding.
        var activePosted: Notification? = null
        for (attempt in 0 until 4) {
            activePosted = runCatching {
                notificationManager.activeNotifications.firstOrNull { it.id == notificationId }?.notification
            }.getOrNull()
            if (activePosted != null) break
            if (attempt < 3) delay(80L)
        }
        val promotedFlagActive = activePosted != null &&
            ((activePosted.flags and Notification.FLAG_PROMOTED_ONGOING) != 0)

        val detail = when {
            !canPost -> "系统未允许本应用发送实时更新，请前往通知设置开启"
            !hasChars -> "通知特征未满足实时更新要求（请检查 ongoing/标题/非分组）"
            promotedFlagActive -> "实时更新已晋升（状态栏胶囊与锁屏置顶可用）"
            else -> "已请求实时更新，但系统未晋升（可能被系统策略限制或已达并发上限）"
        }

        Log.i(
            AlarmConstants.LIVE_TIMER_LOG_TAG,
            "LIVE_UPDATE_CHECK notifId=$notificationId canPost=$canPost hasChars=$hasChars promotedFlag=$promotedFlagActive detail=\"$detail\"",
        )
        runCatching {
            preferencesRepository.recordLiveUpdateCheck(promotedFlagActive, detail)
        }

        return LiveUpdateCheckResult(
            apiSupported = true,
            canPostPromoted = canPost,
            hasPromotableCharacteristics = hasChars,
            isPromotedOngoingActive = promotedFlagActive,
            detail = detail,
        )
    }

    fun createPromotionSettingsIntent(): Intent {
        val candidate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }
        val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        val resolved = if (candidate.resolveActivity(context.packageManager) != null) candidate else fallback
        return resolved.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
