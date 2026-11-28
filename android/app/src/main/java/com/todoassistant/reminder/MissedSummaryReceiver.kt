package com.todoassistant.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.todoassistant.data.ApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MissedSummaryReceiver : BroadcastReceiver() {

    @Inject
    lateinit var missedSummaryScheduler: MissedSummaryScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != AlarmConstants.ACTION_MISSED_SUMMARY_FIRE) return
        val force = intent.getBooleanExtra(AlarmConstants.EXTRA_FORCE_TEST, false)

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TodoAssistant:MissedSummary",
        ).apply {
            setReferenceCounted(false)
            acquire(10_000L)
        }

        val pendingResult = goAsync()
        appScope.launch {
            try {
                val result = missedSummaryScheduler.triggerDigestNow(force = force)
                Log.i(
                    AlarmConstants.SUMMARY_LOG_TAG,
                    "MISSED_SUMMARY_RECEIVER posted=${result.posted} count=${result.itemCount} reason=${result.reason}",
                )
            } catch (t: Throwable) {
                Log.e(AlarmConstants.SUMMARY_LOG_TAG, "MISSED_SUMMARY_RECEIVER_ERROR err=${t.message}", t)
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }
}
