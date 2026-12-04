package com.todoassistant.reminder

import android.content.Context
import android.util.Log
import com.todoassistant.data.FireProcessingResult
import com.todoassistant.data.local.DndSilencedLogDao
import com.todoassistant.data.local.DndSilencedLogEntity
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.delivery.AlertLevel
import com.todoassistant.reminder.delivery.DeliveryPlanner
import com.todoassistant.reminder.delivery.DeliveryTriggerKind
import com.todoassistant.reminder.notify.ReminderHapticsPlayer
import com.todoassistant.reminder.notify.ReminderNotifier
import com.todoassistant.reminder.notify.TimerNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single deduplicated local alert dispatcher shared by [OccurrenceAlarmReceiver] and
 * peer-fired sync convergence ([com.todoassistant.platform.SystemIntegrationCoordinator]).
 *
 * v1.2 (T-B2): Routes every fire through [SystemDndMonitor] + [DeliveryPlanner], applying
 * system DND tiered routing, 30-minute vibration throttling via [ReminderHapticsPlayer],
 * and [DndSilencedLogDao] recording without ever mutating business `nextFireAtMs`.
 */
@Singleton
class LocalFireAlertDispatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
    private val systemDndMonitor: SystemDndMonitor,
    private val reminderHapticsPlayer: ReminderHapticsPlayer,
    private val dndSilencedLogDao: DndSilencedLogDao,
    private val reminderNotifier: ReminderNotifier,
    private val timerNotifier: TimerNotifier,
) {
    private val dedupLock = Any()
    private val memAlerted = ConcurrentHashMap<String, Long>()
    private val prefs by lazy {
        context.getSharedPreferences(DEDUP_PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun hasLocallyAlerted(
        occurrenceId: String,
        nagCount: Int,
        lastFiredAtMs: Long?,
        isLeadReminder: Boolean = false,
        firedLeadMinutes: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val key = buildDedupKey(occurrenceId, nagCount, lastFiredAtMs, isLeadReminder, firedLeadMinutes)
        synchronized(dedupLock) {
            pruneLocked(nowMs)
            val memAt = memAlerted[key]
            if (memAt != null && nowMs - memAt < DEDUP_TTL_MS) return true
            val diskAt = prefs.getLong(key, 0L)
            if (diskAt > 0L && nowMs - diskAt < DEDUP_TTL_MS) {
                memAlerted[key] = diskAt
                return true
            }
            return false
        }
    }

    private fun tryClaimAlert(
        occurrenceId: String,
        nagCount: Int,
        lastFiredAtMs: Long?,
        isLeadReminder: Boolean,
        firedLeadMinutes: Int?,
        nowMs: Long,
    ): Boolean {
        val key = buildDedupKey(occurrenceId, nagCount, lastFiredAtMs, isLeadReminder, firedLeadMinutes)
        synchronized(dedupLock) {
            pruneLocked(nowMs)
            val existingMem = memAlerted[key]
            if (existingMem != null && nowMs - existingMem < DEDUP_TTL_MS) return false
            val existingDisk = prefs.getLong(key, 0L)
            if (existingDisk > 0L && nowMs - existingDisk < DEDUP_TTL_MS) {
                memAlerted[key] = existingDisk
                return false
            }
            memAlerted[key] = nowMs
            prefs.edit().putLong(key, nowMs).apply()
            return true
        }
    }

    private fun pruneLocked(nowMs: Long) {
        if (memAlerted.size > 64) {
            val cutoff = nowMs - DEDUP_TTL_MS
            memAlerted.entries.removeIf { it.value < cutoff }
        }
        val allDisk = prefs.all
        if (allDisk.size > 64) {
            val cutoff = nowMs - DEDUP_TTL_MS
            val editor = prefs.edit()
            var removed = false
            allDisk.forEach { (k, v) ->
                if ((v as? Long ?: 0L) < cutoff) {
                    editor.remove(k)
                    removed = true
                }
            }
            if (removed) editor.apply()
        }
    }

    /**
     * Delivers local alert surfaces for a locally processed [FireProcessingResult.Handled].
     */
    suspend fun deliverLocalFireResult(
        result: FireProcessingResult.Handled,
        fireNowMs: Long,
    ): Boolean {
        return deliverInternal(
            occurrence = result.occurrence,
            task = result.task,
            firedAtMs = fireNowMs,
            shouldNotify = result.shouldNotify,
            isLeadReminder = result.isLeadReminder,
            firedLeadMinutes = result.firedLeadMinutes,
            suppressedByQuietHours = result.suppressedByQuietHours,
            transitionedToMissed = result.transitionedToMissed,
            autoCompleted = result.autoCompleted,
            source = "local_fire",
        )
    }

    /**
     * Delivers local alert surfaces when a peer device (e.g. Windows PC) fired first and synced
     * `FIRED` (or a new deadline lead) to this phone, without mutating Room state again.
     */
    suspend fun deliverPeerFired(
        occurrence: Occurrence,
        task: Task,
        nowMs: Long = System.currentTimeMillis(),
        isLeadReminder: Boolean = false,
        firedLeadMinutes: Int? = null,
        source: String = "peer_sync",
    ): Boolean {
        val quietPolicy = preferencesRepository.getQuietHoursPolicy()
        val localTz = ZoneId.systemDefault().id
        val suppressed = QuietHoursEngine.shouldSuppressNotification(
            nowMs = nowMs,
            timezone = localTz,
            ackMode = task.ackMode,
            isLeadReminder = isLeadReminder,
            policy = quietPolicy,
        )
        return deliverInternal(
            occurrence = occurrence,
            task = task,
            firedAtMs = nowMs,
            shouldNotify = true,
            isLeadReminder = isLeadReminder,
            firedLeadMinutes = firedLeadMinutes,
            suppressedByQuietHours = suppressed,
            transitionedToMissed = false,
            autoCompleted = false,
            source = source,
        )
    }

    private suspend fun deliverInternal(
        occurrence: Occurrence,
        task: Task,
        firedAtMs: Long,
        shouldNotify: Boolean,
        isLeadReminder: Boolean,
        firedLeadMinutes: Int?,
        suppressedByQuietHours: Boolean,
        transitionedToMissed: Boolean,
        autoCompleted: Boolean,
        source: String,
    ): Boolean {
        val effectiveLastFired = occurrence.lastFiredAtMs ?: firedAtMs
        if (!transitionedToMissed && !autoCompleted) {
            val claimed = tryClaimAlert(
                occurrenceId = occurrence.id,
                nagCount = occurrence.nagCount,
                lastFiredAtMs = effectiveLastFired,
                isLeadReminder = isLeadReminder,
                firedLeadMinutes = firedLeadMinutes,
                nowMs = firedAtMs,
            )
            if (!claimed) {
                Log.i(
                    AlarmConstants.PROD_LOG_TAG,
                    "OCC_ALERT_DEDUP_SKIP occId=${occurrence.id} source=$source nag=${occurrence.nagCount} lead=$firedLeadMinutes",
                )
                return false
            }
        }

        when {
            transitionedToMissed -> {
                AlarmRingerService.dismissOccurrence(context.applicationContext, occurrence.id)
                reminderHapticsPlayer.clearOccurrence(occurrence.id)
                if (task.triggerType == TriggerType.TIMER) {
                    timerNotifier.sync(firedAtMs)
                } else {
                    reminderNotifier.showMissedNotification(
                        occurrence = occurrence,
                        task = task,
                        missedAtMs = firedAtMs,
                    )
                }
            }

            autoCompleted -> {
                val dnd = systemDndMonitor.readSnapshot(firedAtMs)
                val dndSettings = preferencesRepository.getDndStrategySettings()
                val plan = DeliveryPlanner.plan(
                    kind = DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY,
                    ackMode = task.ackMode,
                    appQuietHoursSuppressed = suppressedByQuietHours,
                    dnd = dnd,
                    settings = dndSettings,
                    nowMs = firedAtMs,
                )
                logDeliveryPlan(occurrence.id, source, task.ackMode, DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY, dnd, plan)
                if (plan.countInDndDigest) {
                    runCatching {
                        dndSilencedLogDao.upsert(
                            DndSilencedLogEntity(
                                occurrenceId = occurrence.id,
                                taskId = task.id,
                                title = "${task.title} · 已结束",
                                ackMode = task.ackMode.wireName,
                                silencedAtMs = firedAtMs,
                                needsConfirmation = false,
                            ),
                        )
                    }
                }
                timerNotifier.showTimerAutoCompleted(
                    occurrence = occurrence,
                    task = task,
                    completedAtMs = firedAtMs,
                    silentQuietDelivery = suppressedByQuietHours || plan.alertLevel == AlertLevel.SILENT,
                    mergeIntoNotifiedDigest = plan.mergeIntoNotifiedDigest,
                )
                timerNotifier.sync(firedAtMs)
            }

            shouldNotify -> {
                val triggerKind = resolveTriggerKind(
                    task = task,
                    isLeadReminder = isLeadReminder,
                    nagCount = occurrence.nagCount,
                )
                val dnd = systemDndMonitor.readSnapshot(firedAtMs)
                val dndSettings = preferencesRepository.getDndStrategySettings()
                val lastDndAlertAt = reminderHapticsPlayer.getLastDndAlertAtMs(occurrence.id)
                val plan = DeliveryPlanner.plan(
                    kind = triggerKind,
                    ackMode = task.ackMode,
                    appQuietHoursSuppressed = suppressedByQuietHours,
                    dnd = dnd,
                    settings = dndSettings,
                    nowMs = firedAtMs,
                    nagCount = occurrence.nagCount.coerceAtLeast(1),
                    nagMaxCount = task.nagPolicy.maxCount,
                    lastDndVibrateAtMs = lastDndAlertAt,
                )
                logDeliveryPlan(occurrence.id, source, task.ackMode, triggerKind, dnd, plan)

                if (plan.countInDndDigest) {
                    runCatching {
                        dndSilencedLogDao.upsert(
                            DndSilencedLogEntity(
                                occurrenceId = occurrence.id,
                                taskId = task.id,
                                title = task.title,
                                ackMode = task.ackMode.wireName,
                                silencedAtMs = firedAtMs,
                                needsConfirmation = task.ackMode == AckMode.CONFIRM || task.ackMode == AckMode.ALARM,
                            ),
                        )
                    }
                }

                when {
                    plan.useRingerService -> {
                        val model = ReminderPresentation.of(
                            occurrence = occurrence,
                            task = task,
                            nowMs = firedAtMs,
                            zone = ZoneId.systemDefault(),
                        )
                        AlarmRingerService.startRinging(
                            context = context.applicationContext,
                            occurrenceId = occurrence.id,
                            title = task.title,
                            subtitle = model.subtitle,
                            firedAtMs = firedAtMs,
                            silentOnly = plan.alertLevel == AlertLevel.SILENT,
                            vibrateWhenSilent = plan.alertLevel == AlertLevel.SILENT && !plan.suppressChannelSound,
                            useFullScreen = plan.useFullScreen,
                            subTextBadge = plan.subTextBadge,
                        )
                        if (task.triggerType == TriggerType.TIMER) {
                            timerNotifier.sync(firedAtMs, alertOccurrenceId = null)
                        }
                    }

                    task.triggerType == TriggerType.TIMER -> {
                        val suppressSound = plan.alertLevel != AlertLevel.SOUND_AND_VIBRATE
                        timerNotifier.sync(
                            nowMs = firedAtMs,
                            alertOccurrenceId = if (suppressSound) null else occurrence.id,
                            suppressAlertSound = suppressSound,
                            overtimeDeliveryPlan = plan,
                        )
                        if (plan.alertLevel == AlertLevel.VIBRATE_PULSE_ONLY) {
                            if (reminderHapticsPlayer.playGentleConfirmPulse()) {
                                reminderHapticsPlayer.recordDndAlert(occurrence.id, firedAtMs)
                            }
                        }
                    }

                    else -> {
                        reminderNotifier.showReminder(
                            occurrence = occurrence,
                            task = task,
                            firedAtMs = firedAtMs,
                            isLeadReminder = isLeadReminder,
                            firedLeadMinutes = firedLeadMinutes,
                            silentQuietDelivery = suppressedByQuietHours,
                            deliveryPlan = plan,
                        )
                        if (plan.alertLevel == AlertLevel.VIBRATE_PULSE_ONLY) {
                            if (reminderHapticsPlayer.playGentleConfirmPulse()) {
                                reminderHapticsPlayer.recordDndAlert(occurrence.id, firedAtMs)
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    private fun resolveTriggerKind(
        task: Task,
        isLeadReminder: Boolean,
        nagCount: Int,
    ): DeliveryTriggerKind = when {
        isLeadReminder -> DeliveryTriggerKind.DEADLINE_LEAD
        task.triggerType == TriggerType.TIMER -> {
            if (task.ackMode == AckMode.ALARM) {
                DeliveryTriggerKind.TIMER_DONE_ALARM
            } else {
                DeliveryTriggerKind.TIMER_DONE_CONFIRM
            }
        }
        task.ackMode == AckMode.ALARM -> DeliveryTriggerKind.ALARM_MAIN
        task.ackMode == AckMode.CONFIRM -> {
            if (nagCount <= 1) DeliveryTriggerKind.CONFIRM_MAIN else DeliveryTriggerKind.CONFIRM_NAG
        }
        else -> DeliveryTriggerKind.NORMAL_NOTIFY
    }

    private fun logDeliveryPlan(
        occurrenceId: String,
        source: String,
        ackMode: AckMode,
        kind: DeliveryTriggerKind,
        dnd: com.todoassistant.platform.dnd.DndSnapshot,
        plan: com.todoassistant.reminder.delivery.DeliveryPlan,
    ) {
        Log.i(
            AlarmConstants.PROD_LOG_TAG,
            "OCC_DELIVERY_PLAN occId=$occurrenceId source=$source ack=${ackMode.wireName} kind=$kind " +
                "dnd=${dnd.active}/${dnd.filter} ringer=${dnd.ringerMode} alarmVol=${dnd.alarmStreamVolume} " +
                "level=${plan.alertLevel} ch=${plan.channelId} digest=${plan.mergeIntoNotifiedDigest} " +
                "ringerSvc=${plan.useRingerService} dndLog=${plan.countInDndDigest} reason=${plan.reason}",
        )
    }

    companion object {
        private const val DEDUP_PREFS_NAME = "todo_local_fire_dedup"
        private const val DEDUP_TTL_MS = 10L * 60_000L
        const val PEER_FIRE_PAST_WINDOW_MS = 180_000L
        const val PEER_FIRE_FUTURE_SKEW_MS = 60_000L

        fun isRecentPeerFired(lastFiredAtMs: Long?, nowMs: Long): Boolean {
            val fired = lastFiredAtMs ?: return false
            val delta = nowMs - fired
            return delta in -PEER_FIRE_FUTURE_SKEW_MS..PEER_FIRE_PAST_WINDOW_MS
        }

        internal fun buildDedupKey(
            occurrenceId: String,
            nagCount: Int,
            lastFiredAtMs: Long?,
            isLeadReminder: Boolean,
            firedLeadMinutes: Int?,
        ): String {
            val firedStamp = lastFiredAtMs ?: 0L
            return if (isLeadReminder) {
                "lead|$occurrenceId|m=${firedLeadMinutes ?: -1}|t=$firedStamp"
            } else {
                "fire|$occurrenceId|n=$nagCount|t=$firedStamp"
            }
        }
    }
}
