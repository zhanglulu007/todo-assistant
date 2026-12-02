package com.todoassistant.reminder

import android.content.Context
import android.util.Log
import com.todoassistant.data.FireProcessingResult
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.ReminderPresentation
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
 * Ensures that:
 * 1. When Windows PC fires slightly ahead due to LAN clock skew and syncs `FIRED` to Android,
 *    the phone STILL alerts locally (notification / strong alarm / timer overtime) instead of
 *    silently suppressing the reminder.
 * 2. Local primary alarm, +30s backup alarm, and WebSocket/quick-check sync never double-alert
 *    for the same `(occurrenceId, nagCount, lastFiredAtMs, leadMinutes)` firing event.
 */
@Singleton
class LocalFireAlertDispatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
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
                timerNotifier.showTimerAutoCompleted(
                    occurrence = occurrence,
                    task = task,
                    completedAtMs = firedAtMs,
                    silentQuietDelivery = suppressedByQuietHours,
                )
                timerNotifier.sync(firedAtMs)
            }

            shouldNotify -> {
                val isStrongAlarm = task.ackMode == AckMode.ALARM && !isLeadReminder
                Log.i(
                    AlarmConstants.PROD_LOG_TAG,
                    "OCC_ALERT_DELIVER occId=${occurrence.id} source=$source ack=${task.ackMode.wireName} " +
                        "quiet=$suppressedByQuietHours strong=$isStrongAlarm nag=${occurrence.nagCount} lead=$firedLeadMinutes",
                )
                when {
                    suppressedByQuietHours -> {
                        if (task.triggerType == TriggerType.TIMER) {
                            timerNotifier.sync(firedAtMs, alertOccurrenceId = null)
                        }
                        reminderNotifier.showReminder(
                            occurrence = occurrence,
                            task = task,
                            firedAtMs = firedAtMs,
                            isLeadReminder = isLeadReminder,
                            firedLeadMinutes = firedLeadMinutes,
                            silentQuietDelivery = true,
                        )
                    }

                    isStrongAlarm -> {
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
                        )
                        if (task.triggerType == TriggerType.TIMER) {
                            timerNotifier.sync(firedAtMs, alertOccurrenceId = null)
                        }
                    }

                    task.triggerType == TriggerType.TIMER -> {
                        timerNotifier.sync(firedAtMs, alertOccurrenceId = occurrence.id)
                    }

                    else -> {
                        reminderNotifier.showReminder(
                            occurrence = occurrence,
                            task = task,
                            firedAtMs = firedAtMs,
                            isLeadReminder = isLeadReminder,
                            firedLeadMinutes = firedLeadMinutes,
                            silentQuietDelivery = false,
                        )
                    }
                }
            }
        }
        return true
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
