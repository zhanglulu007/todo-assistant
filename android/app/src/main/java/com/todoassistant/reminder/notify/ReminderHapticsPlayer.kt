package com.todoassistant.reminder.notify

import android.content.Context
import android.media.AudioManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * T-B2 / 02 §4.2: Plays a restrained double short pulse vibration `[0, 180, 120, 180]` for
 * DND-throttled `CONFIRM` reminders without creating a new `confirm_dnd_v3` channel
 * (which HyperOS 4.0 would strip of floating/lockscreen permissions per SP-1).
 */
@Singleton
class ReminderHapticsPlayer @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val vibratorManager = context.getSystemService(VibratorManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val lastAlertMap = ConcurrentHashMap<String, Long>()
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getLastDndAlertAtMs(occurrenceId: String): Long? {
        val mem = lastAlertMap[occurrenceId]
        if (mem != null && mem > 0L) return mem
        val disk = prefs.getLong(occurrenceId, 0L)
        return if (disk > 0L) {
            lastAlertMap[occurrenceId] = disk
            disk
        } else {
            null
        }
    }

    fun recordDndAlert(occurrenceId: String, nowMs: Long) {
        lastAlertMap[occurrenceId] = nowMs
        prefs.edit().putLong(occurrenceId, nowMs).apply()
    }

    fun clearOccurrence(occurrenceId: String) {
        lastAlertMap.remove(occurrenceId)
        prefs.edit().remove(occurrenceId).apply()
    }

    /**
     * Emits a restrained double short pulse unless the device is in `RINGER_MODE_SILENT` with
     * system "vibrate in silent mode" disabled.
     */
    fun playGentleConfirmPulse(): Boolean {
        val masterVibrateOn = runCatching {
            Settings.System.getInt(context.contentResolver, "vibrate_on", 1)
        }.getOrDefault(1)
        if (masterVibrateOn == 0) {
            Log.d(AlarmConstants.PROD_LOG_TAG, "DND_PULSE_SKIPPED_MASTER_VIBRATE_OFF")
            return false
        }
        val ringer = SystemDndMonitor.readActualRingerMode(context, audioManager)
        if (ringer == AudioManager.RINGER_MODE_SILENT) {
            val vibrateInSilent = runCatching {
                Settings.System.getInt(context.contentResolver, "vibrate_in_silent", 0)
            }.getOrDefault(0)
            if (vibrateInSilent == 0) {
                Log.d(AlarmConstants.PROD_LOG_TAG, "DND_PULSE_SKIPPED_SILENT_NO_VIBRATE")
                return false
            }
        }
        return runCatching {
            val effect = VibrationEffect.createWaveform(
                longArrayOf(0L, 180L, 120L, 180L),
                intArrayOf(0, 180, 0, 210),
                -1,
            )
            // Use USAGE_ALARM for the restrained double-pulse so Android 17 / HyperOS 4.0
            // VibratorManagerService does not drop it with `ignored_app_ops` while zen_mode=1.
            // User's master vibrate switch & Control Center mute are already respected above.
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibratorManager?.defaultVibrator?.vibrate(effect, attrs)
            Log.i(AlarmConstants.PROD_LOG_TAG, "DND_PULSE_PLAYED ringer=$ringer")
            true
        }.onFailure { err ->
            Log.w(AlarmConstants.PROD_LOG_TAG, "DND_PULSE_ERROR err=${err.message}")
        }.getOrDefault(false)
    }

    companion object {
        private const val PREFS_NAME = "todo_dnd_alert_throttle"
    }
}
