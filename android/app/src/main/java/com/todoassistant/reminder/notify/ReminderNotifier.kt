package com.todoassistant.reminder.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.AttentionCounter
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.Task
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationAction
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationIcon
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.LockscreenPrivacy
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceActionReceiver
import com.todoassistant.reminder.delivery.DeliveryPlan
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class NotifiedDigestEntry(
    val occurrenceId: String,
    val taskId: String,
    val title: String,
    val subtitle: String,
    val timezone: String,
    val firedAtMs: Long,
    val isLeadReminder: Boolean = false,
)

/**
 * T-B4 / T-B6 / T-A1 (`docs/android-v1.2/01-系统集成界面设计.md` §2):
 * - Separates CONFIRM / MISSED into `GROUP_ATTENTION` (`todo_attention`, ongoing cards, NO `setTimeoutAfter`),
 *   with its summary carrying `setNumber(attentionCounter.countNow().needsAttention)`.
 * - Collapses ALL normal NOTIFY / DEADLINE LEAD / quiet informational alerts into a single replaceable
 *   notification card `NotificationIds.NOTIFIED_DIGEST` (`900_010`) (`InboxStyle` when >= 2 unread, `setNumber(0)`),
 *   preventing HyperOS 4.0 from inflating launcher badges to 4 / 8 (SP-2b / N2-03).
 * - Enforces 3-tier `LockscreenPrivacy` (`PUBLIC` / `PRIVATE` / `SECRET`) and Decision D17 `setAuthenticationRequired`.
 */
@Singleton
class ReminderNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
    private val attentionCounter: AttentionCounter,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val digestLock = Any()
    private val digestPrefs by lazy {
        context.getSharedPreferences(NOTIFIED_DIGEST_PREFS, Context.MODE_PRIVATE)
    }

    suspend fun showReminder(
        occurrence: Occurrence,
        task: Task,
        firedAtMs: Long,
        isLeadReminder: Boolean = false,
        firedLeadMinutes: Int? = null,
        silentQuietDelivery: Boolean = false,
        deliveryPlan: DeliveryPlan? = null,
    ) {
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val model = ReminderPresentation.of(
            occurrence = occurrence,
            task = task,
            nowMs = firedAtMs,
            zone = zone,
            isLeadReminder = isLeadReminder,
            firedLeadMinutes = firedLeadMinutes,
        )

        val shouldMergeIntoNotifiedDigest = deliveryPlan?.mergeIntoNotifiedDigest
            ?: (model.kind == PresentationKind.DELIVERED ||
                model.kind == PresentationKind.LEAD_WARNING ||
                (silentQuietDelivery && task.ackMode == AckMode.NOTIFY))

        if (shouldMergeIntoNotifiedDigest) {
            val channelId = deliveryPlan?.channelId ?: resolveChannelId(
                kind = model.kind,
                ackMode = task.ackMode,
                isLeadReminder = isLeadReminder,
                silentQuietDelivery = silentQuietDelivery,
            )
            val isSilent = deliveryPlan?.suppressChannelSound ?: silentQuietDelivery
            val subBadge = deliveryPlan?.subTextBadge ?: if (silentQuietDelivery) "夜间静默" else null
            postOrUpdateNotifiedDigest(
                entry = NotifiedDigestEntry(
                    occurrenceId = occurrence.id,
                    taskId = task.id,
                    title = task.title,
                    subtitle = model.subtitle,
                    timezone = task.timezone,
                    firedAtMs = firedAtMs,
                    isLeadReminder = isLeadReminder,
                ),
                channelId = channelId,
                category = deliveryPlan?.category ?: NotificationCompat.CATEGORY_REMINDER,
                isSilent = isSilent,
                subTextBadge = subBadge,
                privacyMode = privacyMode,
            )
            return
        }

        val channelId = deliveryPlan?.channelId ?: resolveChannelId(
            kind = model.kind,
            ackMode = task.ackMode,
            isLeadReminder = isLeadReminder,
            silentQuietDelivery = silentQuietDelivery,
        )
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)
        val attentionBadgeCount = runCatching { attentionCounter.countNow().needsAttention.coerceAtLeast(1) }.getOrDefault(1)

        val builder = buildOccurrenceNotificationBuilder(
            context = context,
            channelId = channelId,
            occurrence = occurrence,
            task = task,
            model = model,
            firedAtMs = firedAtMs,
            privacyMode = privacyMode,
            silentQuietDelivery = silentQuietDelivery,
            deliveryPlan = deliveryPlan,
            attentionBadgeCount = attentionBadgeCount,
        )

        runCatching {
            notificationManager.notify(notifId, builder.build())
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "NOTIFY_V2 occId=${occurrence.id} notifId=$notifId kind=${model.kind} channel=$channelId " +
                    "quiet=$silentQuietDelivery plan=${deliveryPlan?.reason ?: "legacy"}",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFY_V2_FAILED occId=${occurrence.id} err=${err.message}", err)
        }

        refreshGroupSummary(justPostedNotifId = notifId)
    }

    /**
     * N9: Replaces residual ongoing nag notification with a dismissible, silent "已错过" card in `todo_attention`.
     */
    suspend fun showMissedNotification(
        occurrence: Occurrence,
        task: Task,
        missedAtMs: Long,
    ) {
        NotificationChannelRegistry.ensureChannels(context)
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val model = ReminderPresentation.of(
            occurrence = occurrence,
            task = task,
            nowMs = missedAtMs,
            zone = zone,
        )
        val notifId = NotificationIds.occurrenceNotificationId(occurrence.id)
        val nagCount = occurrence.nagCount.coerceAtLeast(1)
        val body = "${model.subtitle}（催办${nagCount}次未确认）"
        val missedClock = ReminderPresentation.formatTime(missedAtMs, zone)
        val cardActions = model.actions.take(3).mapNotNull { act ->
            val pi = buildPendingIntentForAction(context, occurrence.id, task.timezone, act.kind)
                ?: return@mapNotNull null
            NotifCardAction(
                label = act.label.replace(" ", ""),
                pendingIntent = pi,
                style = if (act.isPrimary) NotifButtonStyle.PRIMARY_RED else NotifButtonStyle.SECONDARY,
            )
        }
        val cards = NotificationCardRenderer.buildReminderCard(
            context = context,
            theme = NotifCardTheme.RED,
            iconRes = R.drawable.ic_stat_confirm,
            headerText = "已错过 · $missedClock",
            badgeText = "已错过",
            title = task.title,
            body = body,
            actions = cardActions,
        )

        val builder = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_CONFIRM_V2)
            .setSmallIcon(R.drawable.ic_stat_confirm)
            .setColor(accentColorInt(PresentationAccent.DANGER))
            .setContentTitle("${task.title} · 已错过")
            .setContentText(body)
            .setWhen(missedAtMs)
            .setShowWhen(true)
            .setSilent(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSortKey("a")
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setGroup(NotificationIds.GROUP_ATTENTION)
            .setContentIntent(buildDeepLinkOccurrenceIntent(context, occurrence.id))
            .setDeleteIntent(buildDismissedPendingIntent(context, occurrence.id, task.timezone))
        NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = false)

        applyPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = PresentationKind.MISSED,
            timeEpochMs = occurrence.scheduledAtMs ?: missedAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
            smallIconRes = R.drawable.ic_stat_confirm,
        )

        runCatching {
            notificationManager.notify(notifId, builder.build())
            Log.i(AlarmConstants.PROD_LOG_TAG, "NOTIFY_MISSED occId=${occurrence.id} notifId=$notifId")
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFY_MISSED_FAILED occId=${occurrence.id} err=${err.message}", err)
        }
        refreshGroupSummary(justPostedNotifId = notifId)
    }

    /**
     * T-B4: Single replaceable notification (`NotificationIds.NOTIFIED_DIGEST = 900_010`) for all
     * NOTIFY / DEADLINE LEAD / quiet informational alerts.
     */
    suspend fun postOrUpdateNotifiedDigest(
        entry: NotifiedDigestEntry,
        channelId: String,
        category: String,
        isSilent: Boolean,
        subTextBadge: String?,
        privacyMode: String,
    ) {
        val entries = synchronized(digestLock) {
            val cutoff = entry.firedAtMs - NOTIFIED_ENTRY_TTL_MS
            val current = loadNotifiedEntriesLocked()
                .filter { it.occurrenceId != entry.occurrenceId && it.firedAtMs >= cutoff }
                .toMutableList()
            current.add(0, entry)
            val trimmed = current.take(MAX_NOTIFIED_ENTRIES)
            saveNotifiedEntriesLocked(trimmed)
            trimmed
        }
        renderNotifiedDigest(
            entries = entries,
            channelId = channelId,
            category = category,
            isSilent = isSilent,
            subTextBadge = subTextBadge,
            privacyMode = privacyMode,
        )
    }

    fun removeFromNotifiedDigest(occurrenceId: String) {
        val remaining = synchronized(digestLock) {
            val current = loadNotifiedEntriesLocked()
            val filtered = current.filterNot { it.occurrenceId == occurrenceId }
            if (filtered.size == current.size) return
            saveNotifiedEntriesLocked(filtered)
            filtered
        }
        if (remaining.isEmpty()) {
            notificationManager.cancel(NotificationIds.NOTIFIED_DIGEST)
        } else {
            val privacyMode = preferencesRepository.cachedLockscreenPrivacyMode
            renderNotifiedDigest(
                entries = remaining,
                channelId = NotificationChannelRegistry.CHANNEL_QUIET_V2,
                category = NotificationCompat.CATEGORY_EVENT,
                isSilent = true,
                subTextBadge = null,
                privacyMode = privacyMode,
            )
        }
    }

    fun dismissNotifiedDigestAll() {
        synchronized(digestLock) {
            saveNotifiedEntriesLocked(emptyList())
        }
        notificationManager.cancel(NotificationIds.NOTIFIED_DIGEST)
    }

    private fun renderNotifiedDigest(
        entries: List<NotifiedDigestEntry>,
        channelId: String,
        category: String,
        isSilent: Boolean,
        subTextBadge: String?,
        privacyMode: String,
    ) {
        if (entries.isEmpty()) {
            notificationManager.cancel(NotificationIds.NOTIFIED_DIGEST)
            return
        }

        val dismissAllPi = buildBroadcastAction(
            context = context,
            action = AlarmConstants.ACTION_NOTIFIED_DIGEST_DISMISS_ALL,
            requestCode = 4_900_010,
        )

        val builder = if (entries.size == 1) {
            val single = entries.first()
            val donePi = buildActionBroadcast(
                context = context,
                occurrenceId = single.occurrenceId,
                action = AlarmConstants.ACTION_OCCURRENCE_DONE,
                timezone = single.timezone,
                codeBase = 2_300_000,
            )
            val ackPi = buildActionBroadcast(
                context = context,
                occurrenceId = single.occurrenceId,
                action = AlarmConstants.ACTION_OCCURRENCE_ACKNOWLEDGE,
                timezone = single.timezone,
                codeBase = 4_400_000,
            )
            val zone = runCatching { ZoneId.of(single.timezone) }.getOrDefault(ZoneId.systemDefault())
            val clock = ReminderPresentation.formatTime(single.firedAtMs, zone)
            val theme = if (single.isLeadReminder) NotifCardTheme.INDIGO else NotifCardTheme.BLUE
            val sub = subTextBadge ?: if (single.isLeadReminder) "截止预警" else null
            val header = if (single.isLeadReminder) {
                "截止预警 · $clock"
            } else {
                "提醒 · $clock"
            }
            val cards = NotificationCardRenderer.buildReminderCard(
                context = context,
                theme = theme,
                iconRes = R.drawable.ic_stat_reminder,
                headerText = header,
                badgeText = sub,
                title = single.title,
                body = single.subtitle,
                actions = listOf(
                    NotifCardAction("知道了", ackPi, NotifButtonStyle.SECONDARY),
                    NotifCardAction("完成", donePi, NotifButtonStyle.PRIMARY_BLUE),
                ),
            )
            NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_reminder)
                .setColor(accentColorInt(if (single.isLeadReminder) PresentationAccent.AI else PresentationAccent.ACCENT))
                .setContentTitle(single.title)
                .setContentText(single.subtitle)
                .setWhen(single.firedAtMs)
                .setShowWhen(true)
                .setNumber(0)
                .setCategory(category)
                .setPriority(if (isSilent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
                .setSilent(isSilent)
                .setAutoCancel(true)
                .setOngoing(false)
                .setContentIntent(
                    buildDeepLinkOccurrenceIntent(
                        context = context,
                        occurrenceId = single.occurrenceId,
                        clearDigest = "notified_digest",
                    ),
                )
                .setDeleteIntent(dismissAllPi)
                .apply {
                    NotificationCardRenderer.applyCustomCard(this, cards, enableHeadsUp = !isSilent)
                    val subLabel = subTextBadge ?: if (single.isLeadReminder) "截止预警" else null
                    if (subLabel != null) setSubText(subLabel)
                }
        } else {
            val title = "${entries.size}条已提醒待办"
            val top = entries.take(5)
            val openTodayPi = buildOpenTodayPendingIntent(
                context = context,
                requestCode = NotificationIds.NOTIFIED_DIGEST,
                clearDigest = "notified_digest",
            )
            val compact = top.joinToString("、") { it.title }
            val zone = ZoneId.systemDefault()
            val latestClock = ReminderPresentation.formatTime(entries.first().firedAtMs, zone)
            val cardLines = entries.take(4).map { e -> "• ${e.title}（${e.subtitle}）" }
            val extraForCard = (entries.size - cardLines.size).coerceAtLeast(0)
            val cards = NotificationCardRenderer.buildDigestCard(
                context = context,
                theme = NotifCardTheme.BLUE,
                iconRes = R.drawable.ic_stat_reminder,
                headerText = "已提醒 · $latestClock",
                badgeText = subTextBadge ?: "${entries.size}条",
                title = title,
                compactSummary = compact,
                lines = cardLines,
                moreText = if (extraForCard > 0) "另有 ${extraForCard} 条" else null,
                actions = listOf(
                    NotifCardAction("全部知道了", dismissAllPi, NotifButtonStyle.SECONDARY),
                    NotifCardAction("打开今日", openTodayPi, NotifButtonStyle.PRIMARY_BLUE),
                ),
            )
            NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_stat_reminder)
                .setColor(accentColorInt(PresentationAccent.ACCENT))
                .setContentTitle(title)
                .setContentText(compact)
                .setWhen(entries.first().firedAtMs)
                .setShowWhen(true)
                .setNumber(0)
                .setCategory(category)
                .setPriority(if (isSilent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
                .setSilent(isSilent)
                .setAutoCancel(true)
                .setOngoing(false)
                .setContentIntent(openTodayPi)
                .setDeleteIntent(dismissAllPi)
                .apply {
                    NotificationCardRenderer.applyCustomCard(this, cards, enableHeadsUp = !isSilent)
                    if (subTextBadge != null) setSubText(subTextBadge)
                }
        }

        applyPrivacy(
            context = context,
            builder = builder,
            privacyMode = privacyMode,
            kind = if (entries.size == 1 && entries.first().isLeadReminder) PresentationKind.LEAD_WARNING else PresentationKind.DELIVERED,
            timeEpochMs = entries.first().firedAtMs,
            count = entries.size,
            isTimer = false,
            chronoBaseMs = null,
            channelId = channelId,
            smallIconRes = R.drawable.ic_stat_reminder,
        )

        runCatching {
            notificationManager.notify(NotificationIds.NOTIFIED_DIGEST, builder.build())
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "NOTIFIED_DIGEST_POSTED count=${entries.size} channel=$channelId silent=$isSilent",
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "NOTIFIED_DIGEST_FAILED err=${err.message}", err)
        }
    }

    private fun loadNotifiedEntriesLocked(): List<NotifiedDigestEntry> {
        val raw = digestPrefs.getString(KEY_NOTIFIED_ENTRIES, null) ?: return emptyList()
        return runCatching {
            TodoJson.json.decodeFromString<List<NotifiedDigestEntry>>(raw)
        }.getOrDefault(emptyList())
    }

    private fun saveNotifiedEntriesLocked(entries: List<NotifiedDigestEntry>) {
        if (entries.isEmpty()) {
            digestPrefs.edit().remove(KEY_NOTIFIED_ENTRIES).apply()
        } else {
            digestPrefs.edit().putString(KEY_NOTIFIED_ENTRIES, TodoJson.json.encodeToString(entries)).apply()
        }
    }

    /**
     * N11: Reliability status alert (at most once per 24 hours).
     */
    suspend fun maybePostReliabilityStatus(
        missingSummary: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!notificationManager.areNotificationsEnabled()) return false
        val lastAt = preferencesRepository.getLastStatusNotifAtMs()
        if (nowMs - lastAt < 24L * 3_600_000L) return false

        NotificationChannelRegistry.ensureChannels(context)
        val openIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://settings/reliability"),
            context,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NotificationIds.RELIABILITY_STATUS,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cards = NotificationCardRenderer.buildReminderCard(
            context = context,
            theme = NotifCardTheme.ORANGE,
            iconRes = R.drawable.ic_stat_status,
            headerText = "提醒可靠性",
            badgeText = "待检查",
            title = "提醒可能不准时：$missingSummary",
            body = "前往配置以保证准时送达",
            actions = listOf(
                NotifCardAction("去配置", pi, NotifButtonStyle.PRIMARY_BLUE),
            ),
        )
        val notif = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_STATUS_V2)
            .setSmallIcon(R.drawable.ic_stat_status)
            .setColor(accentColorInt(PresentationAccent.WARNING))
            .setContentTitle("提醒可能不准时：$missingSummary")
            .setContentText("点按前往「提醒可靠性」完成配置")
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .also { NotificationCardRenderer.applyCustomCard(it, cards, enableHeadsUp = false) }
            .build()

        return runCatching {
            notificationManager.notify(NotificationIds.RELIABILITY_STATUS, notif)
            preferencesRepository.setLastStatusNotifAtMs(nowMs)
            true
        }.getOrDefault(false)
    }

    fun cancelReliabilityStatus() {
        notificationManager.cancel(NotificationIds.RELIABILITY_STATUS)
    }

    suspend fun cancelOccurrenceNotification(occurrenceId: String) {
        val notifId = NotificationIds.occurrenceNotificationId(occurrenceId)
        notificationManager.cancel(notifId)
        removeFromNotifiedDigest(occurrenceId)
        refreshGroupSummary(justCancelledNotifId = notifId)
    }

    /**
     * N12 / T-A1 / T-B4: Maintains `todo_attention` group summary (>= 2 active attention cards)
     * and sets launcher badge strictly via `AttentionCounter.countNow().needsAttention`.
     */
    suspend fun refreshGroupSummary(
        justPostedNotifId: Int? = null,
        justCancelledNotifId: Int? = null,
    ) {
        runCatching {
            val activeIds = notificationManager.activeNotifications
                .filter { sbn ->
                    sbn.id != NotificationIds.GROUP_SUMMARY &&
                        sbn.notification.group == NotificationIds.GROUP_ATTENTION
                }
                .mapTo(LinkedHashSet()) { it.id }
            if (justPostedNotifId != null && justPostedNotifId != NotificationIds.GROUP_SUMMARY) {
                activeIds.add(justPostedNotifId)
            }
            if (justCancelledNotifId != null) {
                activeIds.remove(justCancelledNotifId)
            }
            if (activeIds.size < 2) {
                notificationManager.cancel(NotificationIds.GROUP_SUMMARY)
                return
            }

            val unifiedAttentionCount = attentionCounter.countNow().needsAttention.coerceAtLeast(activeIds.size)
            val contentPi = buildOpenTodayPendingIntent(context, NotificationIds.GROUP_SUMMARY)

            val summary = NotificationCompat.Builder(context, NotificationChannelRegistry.CHANNEL_CONFIRM_V2)
                .setSmallIcon(R.drawable.ic_stat_confirm)
                .setColor(accentColorInt(PresentationAccent.WARNING))
                .setContentTitle("${activeIds.size} 条需确认待办")
                .setContentText("点击展开查看并处理")
                .setNumber(unifiedAttentionCount)
                .setSortKey("a")
                .setGroup(NotificationIds.GROUP_ATTENTION)
                .setGroupSummary(true)
                .setSilent(true)
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .build()

            notificationManager.notify(NotificationIds.GROUP_SUMMARY, summary)
        }.onFailure { err ->
            Log.w(AlarmConstants.PROD_LOG_TAG, "GROUP_SUMMARY_REFRESH_ERROR err=${err.message}")
        }
    }

    companion object {
        private const val NOTIFIED_DIGEST_PREFS = "todo_notified_digest_v1"
        private const val KEY_NOTIFIED_ENTRIES = "entries_json"
        private const val MAX_NOTIFIED_ENTRIES = 20
        private const val NOTIFIED_ENTRY_TTL_MS = 24L * 3_600_000L

        fun resolveChannelId(
            kind: PresentationKind,
            ackMode: AckMode,
            isLeadReminder: Boolean,
            silentQuietDelivery: Boolean,
        ): String = when {
            silentQuietDelivery -> NotificationChannelRegistry.CHANNEL_QUIET_V2
            kind == PresentationKind.LEAD_WARNING || isLeadReminder -> NotificationChannelRegistry.CHANNEL_DEADLINE_V2
            kind == PresentationKind.ALARM_RINGING -> NotificationChannelRegistry.CHANNEL_ALARM_V2
            kind == PresentationKind.NAGGING || ackMode == AckMode.CONFIRM -> NotificationChannelRegistry.CHANNEL_CONFIRM_V2
            else -> NotificationChannelRegistry.CHANNEL_REMINDER_V2
        }

        fun buildOccurrenceNotificationBuilder(
            context: Context,
            channelId: String,
            occurrence: Occurrence,
            task: Task,
            model: PresentationModel,
            firedAtMs: Long,
            privacyMode: String,
            silentQuietDelivery: Boolean = false,
            deliveryPlan: DeliveryPlan? = null,
            attentionBadgeCount: Int = 1,
        ): NotificationCompat.Builder {
            // Only app-level Night Quiet Hours downgrades CONFIRM ongoing/priority; System DND keeps CONFIRM persistent.
            val isAppNightQuiet = silentQuietDelivery
            val isConfirmNag = (model.kind == PresentationKind.NAGGING || task.ackMode == AckMode.CONFIRM) &&
                !isAppNightQuiet
            val isLead = model.kind == PresentationKind.LEAD_WARNING
            val notesFirstLine = task.notes.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            val body = if (!notesFirstLine.isNullOrBlank()) {
                "${model.subtitle}\n$notesFirstLine"
            } else {
                model.subtitle
            }
            val suppressSound = deliveryPlan?.suppressChannelSound ?: isAppNightQuiet
            val onlyAlertOnce = deliveryPlan?.onlyAlertOnce ?: isAppNightQuiet
            val category = deliveryPlan?.category ?: if (model.kind == PresentationKind.ALARM_RINGING) {
                NotificationCompat.CATEGORY_ALARM
            } else {
                NotificationCompat.CATEGORY_REMINDER
            }

            val subText = when {
                isConfirmNag -> {
                    val countPart = ReminderPresentation.formatNagCountSummary(occurrence, task)
                    val badge = deliveryPlan?.subTextBadge
                    if (badge != null) "$countPart · $badge" else countPart
                }
                isLead -> "截止预警"
                deliveryPlan?.subTextBadge != null -> deliveryPlan.subTextBadge
                isAppNightQuiet -> "夜间静默"
                else -> null
            }

            val zone = runCatching { ZoneId.of(task.timezone) }.getOrDefault(ZoneId.systemDefault())
            val clock = ReminderPresentation.formatTime(firedAtMs, zone)
            val cardTheme = when {
                model.kind == PresentationKind.ALARM_RINGING -> NotifCardTheme.RED
                isLead -> NotifCardTheme.INDIGO
                isConfirmNag -> NotifCardTheme.BLUE
                isAppNightQuiet -> NotifCardTheme.GRAY
                else -> NotifCardTheme.BLUE
            }
            val headerKind = when {
                model.kind == PresentationKind.ALARM_RINGING -> "强提醒"
                isLead -> "截止预警"
                isConfirmNag -> "需确认"
                else -> "提醒"
            }
            val cardActions = model.actions.take(3).mapNotNull { act ->
                val pi = buildPendingIntentForAction(context, occurrence.id, task.timezone, act.kind)
                    ?: return@mapNotNull null
                val style = when {
                    act.isPrimary && cardTheme == NotifCardTheme.RED -> NotifButtonStyle.PRIMARY_RED
                    act.isPrimary -> NotifButtonStyle.PRIMARY_BLUE
                    else -> NotifButtonStyle.SECONDARY
                }
                NotifCardAction(
                    label = act.label.replace(" ", ""),
                    pendingIntent = pi,
                    style = style,
                )
            }
            val cards = NotificationCardRenderer.buildReminderCard(
                context = context,
                theme = cardTheme,
                iconRes = smallIconResFor(model.icon, model.kind),
                headerText = "$headerKind · $clock",
                badgeText = subText,
                title = model.title,
                body = body,
                actions = cardActions,
            )

            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(smallIconResFor(model.icon, model.kind))
                .setColor(accentColorInt(model.indicatorAccent))
                .setContentTitle(model.title)
                .setContentText(model.subtitle)
                .setWhen(firedAtMs)
                .setShowWhen(true)
                .setNumber(attentionBadgeCount.coerceAtLeast(1))
                .setCategory(category)
                .setPriority(
                    if (isAppNightQuiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH,
                )
                .setAutoCancel(!isConfirmNag)
                .setOngoing(isConfirmNag)
                .setSilent(suppressSound)
                .setOnlyAlertOnce(onlyAlertOnce)
                .setSortKey("a")
                .setGroup(NotificationIds.GROUP_ATTENTION)
                .setContentIntent(buildDeepLinkOccurrenceIntent(context, occurrence.id))
                .setDeleteIntent(buildDismissedPendingIntent(context, occurrence.id, task.timezone))
            NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = !suppressSound)
            if (subText != null) {
                builder.setSubText(subText)
            }

            applyPrivacy(
                context = context,
                builder = builder,
                privacyMode = privacyMode,
                kind = model.kind,
                timeEpochMs = occurrence.scheduledAtMs ?: firedAtMs,
                isTimer = false,
                chronoBaseMs = null,
                channelId = channelId,
                smallIconRes = smallIconResFor(model.icon, model.kind),
            )
            return builder
        }

        fun applyPrivacy(
            context: Context,
            builder: NotificationCompat.Builder,
            privacyMode: String,
            kind: PresentationKind? = null,
            timeEpochMs: Long? = null,
            count: Int = 1,
            isTimer: Boolean,
            chronoBaseMs: Long?,
            chronoCountDown: Boolean = true,
            channelId: String? = null,
            smallIconRes: Int? = null,
            largeIconBitmap: Bitmap? = null,
        ) {
            builder.setVisibility(LockscreenPrivacy.notificationVisibility(privacyMode))
            if (privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE) {
                val redacted = LockscreenPrivacy.redactedForKind(
                    kind = kind ?: if (isTimer) PresentationKind.TIMER_RUNNING else PresentationKind.DELIVERED,
                    timeEpochMs = chronoBaseMs ?: timeEpochMs,
                    count = count,
                )
                val pubChannel = channelId ?: if (isTimer) {
                    NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
                } else {
                    NotificationChannelRegistry.CHANNEL_REMINDER_V2
                }
                val pubIcon = smallIconRes ?: when {
                    isTimer -> R.drawable.ic_stat_timer
                    kind == PresentationKind.ALARM_RINGING -> R.drawable.ic_stat_alarm
                    kind == PresentationKind.NAGGING || kind == PresentationKind.MISSED -> R.drawable.ic_stat_confirm
                    else -> R.drawable.ic_stat_reminder
                }
                val pub = NotificationCompat.Builder(context, pubChannel)
                    .setSmallIcon(pubIcon)
                    .setContentTitle(redacted.title)
                    .setContentText(redacted.text)
                    .apply {
                        if (largeIconBitmap != null) {
                            setLargeIcon(largeIconBitmap)
                        }
                        if (isTimer && chronoBaseMs != null) {
                            setUsesChronometer(true)
                            setChronometerCountDown(chronoCountDown)
                            setWhen(chronoBaseMs)
                            setShowWhen(true)
                        }
                    }
                    .build()
                builder.setPublicVersion(pub)
            } else {
                builder.setPublicVersion(null)
            }
        }

        fun applyPlatformPrivacy(
            context: Context,
            builder: Notification.Builder,
            privacyMode: String,
            kind: PresentationKind? = null,
            timeEpochMs: Long? = null,
            count: Int = 1,
            isTimer: Boolean,
            chronoBaseMs: Long?,
            chronoCountDown: Boolean = true,
            channelId: String? = null,
            smallIconRes: Int? = null,
            largeIcon: Icon? = null,
        ) {
            builder.setVisibility(LockscreenPrivacy.platformVisibility(privacyMode))
            if (privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE) {
                val redacted = LockscreenPrivacy.redactedForKind(
                    kind = kind ?: if (isTimer) PresentationKind.TIMER_RUNNING else PresentationKind.DELIVERED,
                    timeEpochMs = chronoBaseMs ?: timeEpochMs,
                    count = count,
                )
                val pubChannel = channelId ?: if (isTimer) {
                    NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2
                } else {
                    NotificationChannelRegistry.CHANNEL_REMINDER_V2
                }
                val pubIcon = smallIconRes ?: when {
                    isTimer -> R.drawable.ic_stat_timer
                    kind == PresentationKind.ALARM_RINGING -> R.drawable.ic_stat_alarm
                    kind == PresentationKind.NAGGING || kind == PresentationKind.MISSED -> R.drawable.ic_stat_confirm
                    else -> R.drawable.ic_stat_reminder
                }
                val pub = Notification.Builder(context, pubChannel)
                    .setSmallIcon(pubIcon)
                    .setContentTitle(redacted.title)
                    .setContentText(redacted.text)
                    .apply {
                        if (largeIcon != null) {
                            setLargeIcon(largeIcon)
                        }
                        if (isTimer && chronoBaseMs != null) {
                            setUsesChronometer(true)
                            setChronometerCountDown(chronoCountDown)
                            setWhen(chronoBaseMs)
                            setShowWhen(true)
                        }
                    }
                    .build()
                builder.setPublicVersion(pub)
            } else {
                builder.setPublicVersion(null)
            }
        }

        /**
         * Requests Android 16+ Live Update promotion safely across API 36.0, 36.1, and 37+.
         * Sets `"android.requestPromotedOngoing"` in extras for API 36.0 compatibility and also
         * invokes `setRequestPromotedOngoing(true)` on API 36.1+.
         */
        fun applyPromotedOngoingRequest(
            builder: Notification.Builder,
            extras: Bundle,
        ) {
            extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING_KEY, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
            ) {
                builder.setRequestPromotedOngoing(true)
            }
        }

        private const val EXTRA_REQUEST_PROMOTED_ONGOING_KEY = "android.requestPromotedOngoing"

        /**
         * Styles action button labels on Android 16+ Promoted Live Update cards with bold typography
         * and semantic accent tint (blue/red for primary CTA; system-adaptive bold for secondary).
         */
        fun stylePromotedActionLabel(
            context: Context,
            label: String,
            style: NotifButtonStyle,
        ): CharSequence {
            if (label.isEmpty()) return label
            return SpannableString(label).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val colorRes = when (style) {
                    NotifButtonStyle.PRIMARY_BLUE -> R.color.notif_accent_blue
                    NotifButtonStyle.PRIMARY_RED -> R.color.notif_accent_red
                    NotifButtonStyle.SECONDARY -> null
                }
                if (colorRes != null) {
                    setSpan(
                        ForegroundColorSpan(ContextCompat.getColor(context, colorRes)),
                        0,
                        length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }

        fun addActions(
            context: Context,
            builder: NotificationCompat.Builder,
            occurrence: Occurrence,
            task: Task,
            actions: List<PresentationAction>,
            privacyMode: String = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
        ) {
            actions.take(3).forEach { action ->
                val pi = buildPendingIntentForAction(context, occurrence.id, task.timezone, action.kind)
                if (pi != null) {
                    val authRequired = LockscreenPrivacy.requiresAuthentication(privacyMode, action.kind)
                    builder.addAction(
                        NotificationCompat.Action.Builder(0, action.label, pi)
                            .setAuthenticationRequired(authRequired)
                            .build(),
                    )
                }
            }
        }

        fun buildPendingIntentForAction(
            context: Context,
            occurrenceId: String,
            timezone: String,
            kind: PresentationActionKind,
        ): PendingIntent? = when (kind) {
            PresentationActionKind.DONE -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_DONE, timezone, 2_300_000,
            )
            PresentationActionKind.SNOOZE_10M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_10M, timezone, 2_600_000,
            )
            PresentationActionKind.SNOOZE_1H -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_1H, timezone, 2_900_000,
            )
            PresentationActionKind.SNOOZE_TONIGHT -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_SNOOZE_TONIGHT, timezone, 3_500_000,
            )
            PresentationActionKind.EXTEND_5M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_TIMER_EXTEND_5M, timezone, 3_800_000,
            )
            PresentationActionKind.EXTEND_10M -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_TIMER_EXTEND_10M, timezone, 4_100_000,
            )
            PresentationActionKind.ACKNOWLEDGE -> buildActionBroadcast(
                context, occurrenceId, AlarmConstants.ACTION_OCCURRENCE_ACKNOWLEDGE, timezone, 4_400_000,
            )
            PresentationActionKind.OPEN, PresentationActionKind.RESCHEDULE, PresentationActionKind.REOPEN ->
                buildDeepLinkOccurrenceIntent(context, occurrenceId)
        }

        fun buildActionBroadcast(
            context: Context,
            occurrenceId: String,
            action: String,
            timezone: String,
            codeBase: Int,
        ): PendingIntent {
            val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
                this.action = action
                data = Uri.parse("todoassistant://occ-action/$action/${Uri.encode(occurrenceId)}")
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
                putExtra(AlarmConstants.EXTRA_TIMEZONE, timezone)
            }
            return PendingIntent.getBroadcast(
                context,
                codeBase + (NotificationIds.stableHashPositive("$action:$occurrenceId") % 250_000),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun buildBroadcastAction(
            context: Context,
            action: String,
            requestCode: Int,
        ): PendingIntent {
            val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
                this.action = action
                data = Uri.parse("todoassistant://occ-action/$action")
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun buildDismissedPendingIntent(
            context: Context,
            occurrenceId: String,
            timezone: String,
        ): PendingIntent = buildActionBroadcast(
            context = context,
            occurrenceId = occurrenceId,
            action = AlarmConstants.ACTION_OCCURRENCE_DISMISSED,
            timezone = timezone,
            codeBase = 4_700_000,
        )

        fun buildOpenTodayPendingIntent(
            context: Context,
            requestCode: Int,
            clearDigest: String? = null,
        ): PendingIntent {
            val uri = if (clearDigest.isNullOrBlank()) {
                "todoassistant://tab/today"
            } else {
                "todoassistant://tab/today?clear=${Uri.encode(clearDigest)}"
            }
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(uri),
                context,
                MainActivity::class.java,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun buildDeepLinkOccurrenceIntent(
            context: Context,
            occurrenceId: String,
            clearDigest: String? = null,
        ): PendingIntent {
            val suffix = if (clearDigest.isNullOrBlank()) "" else "?clear=${Uri.encode(clearDigest)}"
            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("todoassistant://occurrence/${Uri.encode(occurrenceId)}$suffix"),
                context,
                MainActivity::class.java,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
            }
            val codeKey = if (clearDigest.isNullOrBlank()) "open:$occurrenceId" else "open:$occurrenceId:$clearDigest"
            return PendingIntent.getActivity(
                context,
                2_000_000 + (NotificationIds.stableHashPositive(codeKey) % 250_000),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Scheme A: Launches the top-anchored translucent colorful floating card overlay directly
         * from HyperOS Super Island / Live Update notification clicks without jumping into MainActivity.
         */
        fun buildIslandOverlayIntent(
            context: Context,
            occurrenceId: String,
        ): PendingIntent {
            val intent = Intent(
                context,
                com.todoassistant.ui.island.IslandOverlayActivity::class.java,
            ).apply {
                data = Uri.parse("todoassistant://island-overlay/${Uri.encode(occurrenceId)}")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
            }
            return PendingIntent.getActivity(
                context,
                5_100_000 + (NotificationIds.stableHashPositive("island:$occurrenceId") % 250_000),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        fun smallIconResFor(icon: PresentationIcon, kind: PresentationKind): Int = when (icon) {
            PresentationIcon.ALARM -> R.drawable.ic_stat_alarm
            PresentationIcon.TIMER -> R.drawable.ic_stat_timer
            PresentationIcon.CONFIRM -> R.drawable.ic_stat_confirm
            PresentationIcon.REMINDER, PresentationIcon.DEADLINE -> R.drawable.ic_stat_reminder
            else -> when (kind) {
                PresentationKind.ALARM_RINGING -> R.drawable.ic_stat_alarm
                PresentationKind.TIMER_RUNNING, PresentationKind.TIMER_OVERTIME -> R.drawable.ic_stat_timer
                PresentationKind.NAGGING, PresentationKind.MISSED -> R.drawable.ic_stat_confirm
                else -> R.drawable.ic_stat_reminder
            }
        }

        fun accentColorInt(accent: PresentationAccent): Int = when (accent) {
            PresentationAccent.DANGER -> 0xFFFF3B30.toInt()
            PresentationAccent.WARNING -> 0xFFFF9500.toInt()
            PresentationAccent.ACCENT -> 0xFF007AFF.toInt()
            PresentationAccent.AI -> 0xFF5856D6.toInt()
            PresentationAccent.SUCCESS -> 0xFF34C759.toInt()
            PresentationAccent.NEUTRAL -> 0xFF636366.toInt()
        }
    }
}
