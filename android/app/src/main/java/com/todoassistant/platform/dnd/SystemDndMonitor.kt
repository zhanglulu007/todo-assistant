package com.todoassistant.platform.dnd

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Snapshot of Android system DND (Zen mode), ringer mode, alarm volume, and in-place channel bypass status.
 * Pure value class so [com.todoassistant.reminder.delivery.DeliveryPlanner] can be tested directly on JVM.
 */
data class DndSnapshot(
    val filter: Int = FILTER_ALL,
    val active: Boolean = false,
    val alarmsAllowed: Boolean = true,
    val remindersAllowed: Boolean = true,
    val eventsAllowed: Boolean = true,
    val suppressedEffects: Int = 0,
    val ringerMode: Int = RINGER_NORMAL,
    val alarmStreamVolume: Int = 10,
    val alarmStreamMaxVolume: Int = 15,
    val bypassChannels: Set<String> = emptySet(),
    val policyAccessGranted: Boolean = false,
    val readAtMs: Long = 0L,
) {
    /**
     * Whether a strong alarm (`USAGE_ALARM` + `alarm_v2`) can actually ring audibly right now.
     */
    val canStrongAlarmAudiblyRing: Boolean
        get() = alarmStreamVolume > 0 && (
            !active ||
                alarmsAllowed ||
                (NotificationChannelRegistry.CHANNEL_ALARM_V2 in bypassChannels && filter == FILTER_PRIORITY)
            )

    val isAlarmStreamMuted: Boolean
        get() = alarmStreamVolume <= 0

    val filterLabelZh: String
        get() = when (filter) {
            FILTER_PRIORITY -> "优先模式"
            FILTER_ALARMS -> "仅闹钟"
            FILTER_NONE -> "完全静音"
            else -> "已关闭"
        }

    val ringerLabelZh: String
        get() = when (ringerMode) {
            RINGER_SILENT -> "静音"
            RINGER_VIBRATE -> "振动"
            else -> "响铃"
        }

    companion object {
        // Mirror NotificationManager / AudioManager integer constants for pure JVM unit tests.
        const val FILTER_UNKNOWN = 0
        const val FILTER_ALL = 1
        const val FILTER_PRIORITY = 2
        const val FILTER_NONE = 3
        const val FILTER_ALARMS = 4

        const val RINGER_SILENT = 0
        const val RINGER_VIBRATE = 1
        const val RINGER_NORMAL = 2
    }
}

/**
 * T-B2 / 02 §4.1: Monitors Android system DND (`InterruptionFilter`, `NotificationPolicy`)
 * and `AudioManager.ringerMode` + `STREAM_ALARM` volume in real time.
 */
@Singleton
class SystemDndMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesRepository: DevicePreferencesRepository,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val started = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<DndSnapshot> = _snapshot.asStateFlow()

    /** Emits once whenever system DND transitions from active -> inactive (triggers N13 DND Digest). */
    private val _dndEndedFlow = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    val dndEndedFlow: SharedFlow<Long> = _dndEndedFlow.asSharedFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            refreshSnapshot(reason = intent?.action ?: "broadcast")
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        }
        runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }.onFailure { err ->
            Log.w(AlarmConstants.PROD_LOG_TAG, "DND_MONITOR_REGISTER_FAILED err=${err.message}")
        }
        refreshSnapshot(reason = "startup")
    }

    fun readSnapshot(nowMs: Long = System.currentTimeMillis()): DndSnapshot {
        val filter = runCatching { notificationManager.currentInterruptionFilter }
            .getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL)
        val active = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN

        val policy = runCatching { notificationManager.notificationPolicy }.getOrNull()
        val priorityCats = policy?.priorityCategories ?: 0
        val alarmsAllowed = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
            -> true

            NotificationManager.INTERRUPTION_FILTER_NONE -> false

            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> {
                if (policy == null) true
                else (priorityCats and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) != 0
            }

            else -> true
        }
        val remindersAllowed = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            -> true

            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> {
                if (policy == null) false
                else (priorityCats and NotificationManager.Policy.PRIORITY_CATEGORY_REMINDERS) != 0
            }

            else -> false
        }
        val eventsAllowed = when (filter) {
            NotificationManager.INTERRUPTION_FILTER_ALL,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            -> true

            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> {
                if (policy == null) false
                else (priorityCats and NotificationManager.Policy.PRIORITY_CATEGORY_EVENTS) != 0
            }

            else -> false
        }
        val suppressedEffects = policy?.suppressedVisualEffects ?: 0

        val ringerMode = readActualRingerMode(context, audioManager)
        val rawAlarmVol = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) }
            .getOrDefault(10)
        val alarmMuted = runCatching {
            audioManager.isStreamMute(AudioManager.STREAM_ALARM) ||
                Settings.System.getInt(context.contentResolver, "volume_alarm_mute", 0) == 1
        }.getOrDefault(false)
        val alarmVol = if (alarmMuted) 0 else rawAlarmVol
        val alarmMaxVol = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM) }
            .getOrDefault(15)
            .coerceAtLeast(1)

        val bypassChannels = runCatching {
            listOf(
                NotificationChannelRegistry.CHANNEL_ALARM_V2,
                NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
                NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2,
                NotificationChannelRegistry.CHANNEL_REMINDER_V2,
            ).filter { id ->
                notificationManager.getNotificationChannel(id)?.canBypassDnd() == true
            }.toSet()
        }.getOrDefault(emptySet())

        val policyAccessGranted = runCatching { notificationManager.isNotificationPolicyAccessGranted }
            .getOrDefault(false)

        return DndSnapshot(
            filter = filter,
            active = active,
            alarmsAllowed = alarmsAllowed,
            remindersAllowed = remindersAllowed,
            eventsAllowed = eventsAllowed,
            suppressedEffects = suppressedEffects,
            ringerMode = ringerMode,
            alarmStreamVolume = alarmVol,
            alarmStreamMaxVolume = alarmMaxVol,
            bypassChannels = bypassChannels,
            policyAccessGranted = policyAccessGranted,
            readAtMs = nowMs,
        )
    }

    fun refreshSnapshot(reason: String = "manual"): DndSnapshot {
        val prev = _snapshot.value
        val next = readSnapshot()
        _snapshot.value = next

        if (prev.active && !next.active) {
            _dndEndedFlow.tryEmit(next.readAtMs)
            Log.i(AlarmConstants.PROD_LOG_TAG, "SYSTEM_DND_ENDED reason=$reason")
        }

        // Track continuous DND start time for 20-hour night-quiet suggestion (02 §5.5).
        appScope.launch {
            runCatching {
                val storedStart = preferencesRepository.getDndContinuousStartMs()
                if (next.active && storedStart <= 0L) {
                    preferencesRepository.setDndContinuousStartMs(next.readAtMs)
                } else if (!next.active && storedStart > 0L) {
                    preferencesRepository.setDndContinuousStartMs(0L)
                }
            }
        }
        return next
    }

    /**
     * T-B3 / SP-2: Opens the single-app DND policy access toggle page (`ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS`)
     * directly on Android 14+ / HyperOS 4.0, falling back to the list page if unresolved.
     */
    fun createPolicyAccessIntent(): Intent {
        val detail = Intent(
            "android.settings.NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS",
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (detail.resolveActivity(context.packageManager) != null) {
            return detail
        }
        return Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Opens system sound/volume settings so the user can raise STREAM_ALARM when volume == 0. */
    fun createSoundSettingsIntent(): Intent =
        Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Opens system DND / Zen Mode priority settings when DND blocks alarms even with policy access granted. */
    fun createZenModeSettingsIntent(): Intent {
        val zen = Intent("android.settings.ZEN_MODE_PRIORITY_SETTINGS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (zen.resolveActivity(context.packageManager) != null) {
            return zen
        }
        return createSoundSettingsIntent()
    }

    companion object {
        /**
         * Reads the device's true user-selected ringer mode (`NORMAL` / `VIBRATE` / `SILENT`).
         * On HyperOS 4.0 / Android 17 with Zen mode active (`zen_mode=1`), `AudioManager.ringerMode`
         * returns the Zen-masked external value (`RINGER_MODE_SILENT`) even when the user's actual
         * Control Center Mute toggle is OFF (`Settings.Global["mode_ringer"] == 2`).
         */
        fun readActualRingerMode(context: Context, audioManager: AudioManager?): Int {
            val fallback = runCatching { audioManager?.ringerMode }.getOrNull()
                ?: AudioManager.RINGER_MODE_NORMAL
            val raw = runCatching {
                Settings.Global.getInt(context.contentResolver, "mode_ringer", fallback)
            }.getOrDefault(fallback)
            return when (raw) {
                AudioManager.RINGER_MODE_SILENT,
                AudioManager.RINGER_MODE_VIBRATE,
                AudioManager.RINGER_MODE_NORMAL,
                -> raw
                else -> fallback
            }
        }
    }
}
