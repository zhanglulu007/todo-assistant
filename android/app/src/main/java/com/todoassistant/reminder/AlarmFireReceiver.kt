package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.local.SpikeAlarmLogDao
import com.todoassistant.data.local.SpikeAlarmLogEntity
import com.todoassistant.domain.SpikeAlarmStatus
import com.todoassistant.platform.ProcessStartTracker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class AlarmFireReceiver : BroadcastReceiver() {

    @Inject
    lateinit var dao: SpikeAlarmLogDao

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val firedAt = System.currentTimeMillis()
        val alarmId = intent?.getLongExtra(AlarmConstants.EXTRA_ALARM_ID, -1L) ?: -1L
        val extraLabel = intent?.getStringExtra(AlarmConstants.EXTRA_LABEL).orEmpty()
        val extraScheduledAt = intent?.getLongExtra(AlarmConstants.EXTRA_SCHEDULED_AT, firedAt) ?: firedAt
        val extraStrong = intent?.getBooleanExtra(AlarmConstants.EXTRA_STRONG_REMINDER, false) ?: false

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:AlarmFire#$alarmId",
        ).apply {
            setReferenceCounted(false)
            acquire(10_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                val existing = if (alarmId > 0L) dao.getById(alarmId) else null
                val scheduledAt = existing?.scheduledAt ?: extraScheduledAt
                val label = existing?.label?.ifBlank { null } ?: extraLabel.ifBlank { "测试闹钟 #$alarmId" }
                val strong = existing?.strongReminder ?: extraStrong
                val delayMs = firedAt - scheduledAt
                val coldStart = ProcessStartTracker.evaluateColdStart(alarmId, existing?.createdAt)

                val resolvedId = if (existing != null) {
                    dao.markFired(
                        id = existing.id,
                        firedAt = firedAt,
                        delayMs = delayMs,
                        status = SpikeAlarmStatus.FIRED,
                        wasColdStart = coldStart.isColdStart,
                        processAgeAtFireMs = coldStart.processAgeMs,
                        updatedAt = firedAt,
                    )
                    existing.id
                } else {
                    dao.insert(
                        SpikeAlarmLogEntity(
                            label = label,
                            createdAt = scheduledAt,
                            scheduledAt = scheduledAt,
                            firedAt = firedAt,
                            delayMs = delayMs,
                            status = SpikeAlarmStatus.FIRED,
                            strongReminder = strong,
                            wasColdStart = coldStart.isColdStart,
                            processAgeAtFireMs = coldStart.processAgeMs,
                            updatedAt = firedAt,
                        ),
                    )
                }

                Log.i(
                    AlarmConstants.LOG_TAG,
                    "FIRE id=$resolvedId label=\"$label\" scheduledAt=$scheduledAt firedAt=$firedAt delayMs=$delayMs strong=$strong coldStart=${coldStart.isColdStart} processAgeMs=${coldStart.processAgeMs}",
                )

                ReminderNotificationHelper.showReminderNotification(
                    context = context.applicationContext,
                    alarmId = resolvedId,
                    label = label,
                    scheduledAt = scheduledAt,
                    firedAt = firedAt,
                    delayMs = delayMs,
                    strongReminder = strong,
                    wasColdStart = coldStart.isColdStart,
                )
            } catch (t: Throwable) {
                Log.e(AlarmConstants.LOG_TAG, "FIRE_ERROR id=$alarmId error=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }
}
