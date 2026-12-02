package com.todoassistant.reminder

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Bundle
import android.os.IBinder
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.hyperos.HyperIslandParamBuilder
import com.todoassistant.platform.hyperos.HyperIslandScene
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.NotificationIds
import com.todoassistant.reminder.notify.ReminderNotifier
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject

data class AlarmRingItem(
    val occurrenceId: String,
    val taskId: String,
    val title: String,
    val subtitle: String,
    val notes: String,
    val subtasksDone: Int,
    val subtasksTotal: Int,
    val scheduledAtMs: Long,
    val firedAtMs: Long,
    val timezone: String,
    val isTimer: Boolean,
    val nagIntervalMinutes: Int,
    val ringTimeoutSeconds: Int,
)

data class AlarmRingerState(
    val queue: List<AlarmRingItem> = emptyList(),
    val isMuted: Boolean = false,
) {
    val activeItem: AlarmRingItem?
        get() = queue.firstOrNull()
}

/**
 * T-B2 / 01 §3.3: Sole audio & vibration producer for `ackMode == ALARM` reminders.
 *
 * - Runs as `specialUse` foreground service (`alarm_ringing`) with silent `alarm_v2` channel
 *   and `fullScreenIntent` -> [FullScreenAlarmActivity] (eliminating sound overlap N-01).
 * - MediaPlayer looping with `USAGE_ALARM`, AudioFocus, 15s volume ramp (30% -> 100%), looping vibration.
 * - Maintains a queue when multiple alarms ring simultaneously (N-03).
 * - Stops ringing & advances/exits immediately upon `todoRepository.occurrenceResolvedFlow` (N-02).
 * - Auto-snoozes by `nagIntervalMinutes` after `ringTimeoutSeconds` (default 60s) so the nag chain continues.
 */
@AndroidEntryPoint
class AlarmRingerService : Service() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private var mediaPlayer: MediaPlayer? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private var vibratorManager: VibratorManager? = null
    private var rampJob: Job? = null
    private var timeoutJob: Job? = null
    private var resolvedCollectorJob: Job? = null

    private val queueLock = Any()
    private val queue = ArrayList<AlarmRingItem>()
    private var isMuted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        vibratorManager = getSystemService(VibratorManager::class.java)
        NotificationChannelRegistry.ensureChannels(this)

        resolvedCollectorJob = appScope.launch {
            todoRepository.occurrenceResolvedFlow.collect { resolvedId ->
                removeOccurrence(resolvedId, reason = "resolved_flow")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> {
                muteAudioAndVibration()
                return START_NOT_STICKY
            }

            ACTION_DISMISS_OCCURRENCE -> {
                val occId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
                if (occId.isNotBlank()) {
                    removeOccurrence(occId, reason = "explicit_dismiss")
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_ALL -> {
                synchronized(queueLock) { queue.clear() }
                publishState()
                stopAudioAndVibration()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RING -> {
                val occId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
                val firedAtMs = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
                if (occId.isBlank()) {
                    if (synchronized(queueLock) { queue.isEmpty() }) stopSelf()
                    return START_NOT_STICKY
                }
                // Immediately satisfy startForeground contract with a placeholder if not yet started,
                // then hydrate full item from DB.
                val quickTitle = intent.getStringExtra(AlarmConstants.EXTRA_TITLE).orEmpty().ifBlank { "强提醒" }
                val quickSub = intent.getStringExtra(AlarmConstants.EXTRA_SUBTITLE).orEmpty().ifBlank { "强提醒到点" }
                val placeholder = buildMinimalForegroundNotification(occId, quickTitle, quickSub, firedAtMs)
                startForegroundCompat(placeholder)

                appScope.launch {
                    enqueueFromRepository(occId, firedAtMs)
                }
                return START_NOT_STICKY
            }

            else -> {
                if (synchronized(queueLock) { queue.isEmpty() }) stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        resolvedCollectorJob?.cancel()
        timeoutJob?.cancel()
        rampJob?.cancel()
        stopAudioAndVibration()
        synchronized(queueLock) { queue.clear() }
        publishState()
        super.onDestroy()
    }

    private suspend fun enqueueFromRepository(occurrenceId: String, firedAtMs: Long) {
        val itemWithTask = todoRepository.getOccurrenceWithTask(occurrenceId)
        if (itemWithTask == null ||
            itemWithTask.occurrence.deleted ||
            itemWithTask.task.deleted ||
            itemWithTask.task.archived ||
            itemWithTask.occurrence.state.isTerminal
        ) {
            removeOccurrence(occurrenceId, reason = "invalid_or_terminal")
            return
        }

        val occ = itemWithTask.occurrence
        val task = itemWithTask.task
        val timeoutSec = preferencesRepository.getAlarmRingTimeoutSeconds()
        val zone = ZoneId.systemDefault()
        val model = ReminderPresentation.of(occ, task, firedAtMs, zone)

        val ringItem = AlarmRingItem(
            occurrenceId = occ.id,
            taskId = task.id,
            title = task.title,
            subtitle = model.subtitle,
            notes = task.notes,
            subtasksDone = task.subtasks.count { it.done },
            subtasksTotal = task.subtasks.size,
            scheduledAtMs = occ.scheduledAtMs ?: firedAtMs,
            firedAtMs = firedAtMs,
            timezone = task.timezone,
            isTimer = task.triggerType == TriggerType.TIMER,
            nagIntervalMinutes = task.nagPolicy.safeIntervalMinutes,
            ringTimeoutSeconds = timeoutSec,
        )

        val isNewHead: Boolean
        synchronized(queueLock) {
            val existingIdx = queue.indexOfFirst { it.occurrenceId == occurrenceId }
            if (existingIdx >= 0) {
                queue[existingIdx] = ringItem
                isNewHead = existingIdx == 0
            } else {
                queue.add(ringItem)
                isNewHead = queue.size == 1
            }
        }
        publishState()

        val activeHead = synchronized(queueLock) { queue.firstOrNull() } ?: run {
            stopSelf()
            return
        }
        val extraCount = synchronized(queueLock) { (queue.size - 1).coerceAtLeast(0) }
        val notif = buildFullForegroundNotification(
            item = activeHead,
            extraCount = extraCount,
            occurrence = occ,
            task = task,
            model = model,
        )
        startForegroundCompat(notif)

        if (isNewHead) {
            isMuted = false
            publishState()
            startRingingAndVibration()
            armRingTimeout(activeHead)
        }
        Log.i(
            AlarmConstants.PROD_LOG_TAG,
            "ALARM_RINGER_ACTIVE occId=${activeHead.occurrenceId} queueSize=${extraCount + 1} timeoutSec=${activeHead.ringTimeoutSeconds}",
        )
    }

    private fun removeOccurrence(occurrenceId: String, reason: String) {
        val wasHead: Boolean
        val nextHead: AlarmRingItem?
        val remainingSize: Int
        synchronized(queueLock) {
            val idx = queue.indexOfFirst { it.occurrenceId == occurrenceId }
            if (idx < 0) {
                if (queue.isEmpty()) stopSelf()
                return
            }
            wasHead = idx == 0
            queue.removeAt(idx)
            nextHead = queue.firstOrNull()
            remainingSize = queue.size
        }
        publishState()
        Log.i(AlarmConstants.PROD_LOG_TAG, "ALARM_RINGER_REMOVED occId=$occurrenceId reason=$reason remaining=$remainingSize")

        if (nextHead == null) {
            timeoutJob?.cancel()
            stopAudioAndVibration()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        if (wasHead) {
            timeoutJob?.cancel()
            stopAudioAndVibration()
            isMuted = false
            publishState()
            startRingingAndVibration()
            armRingTimeout(nextHead)
            appScope.launch {
                val refreshed = todoRepository.getOccurrenceWithTask(nextHead.occurrenceId)
                if (refreshed != null) {
                    val model = ReminderPresentation.of(
                        refreshed.occurrence,
                        refreshed.task,
                        System.currentTimeMillis(),
                        ZoneId.systemDefault(),
                    )
                    val extra = synchronized(queueLock) { (queue.size - 1).coerceAtLeast(0) }
                    val notif = buildFullForegroundNotification(nextHead, extra, refreshed.occurrence, refreshed.task, model)
                    startForegroundCompat(notif)
                }
            }
        }
    }

    private fun armRingTimeout(item: AlarmRingItem) {
        timeoutJob?.cancel()
        timeoutJob = appScope.launch {
            delay(item.ringTimeoutSeconds.coerceIn(30, 180) * 1_000L)
            Log.i(
                AlarmConstants.PROD_LOG_TAG,
                "ALARM_RING_TIMEOUT occId=${item.occurrenceId} autoSnoozeMin=${item.nagIntervalMinutes}",
            )
            // 01 §3.3: Auto-snooze by nag interval so the nag chain continues unbroken.
            runCatching {
                todoRepository.snoozeMinutes(item.occurrenceId, item.nagIntervalMinutes)
                widgetUpdater.updateAllWidgets()
            }
            removeOccurrence(item.occurrenceId, reason = "timeout_auto_snooze")
        }
    }

    private fun muteAudioAndVibration() {
        isMuted = true
        publishState()
        stopAudioAndVibration()
        Log.i(AlarmConstants.PROD_LOG_TAG, "ALARM_RINGER_MUTED")
    }

    private fun startRingingAndVibration() {
        stopAudioAndVibration()

        // Vibration loop with USAGE_ALARM
        runCatching {
            val effect = VibrationEffect.createWaveform(longArrayOf(0L, 450L, 350L, 450L), 0)
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibratorManager?.defaultVibrator?.vibrate(effect, attrs)
        }

        // Request AudioFocus and start looping MediaPlayer with 15s volume ramp (30% -> 100%)
        runCatching {
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(audioAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener {}
                .build()
            audioManager?.requestAudioFocus(focusReq)
            audioFocusRequest = focusReq

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (uri != null) {
                val player = MediaPlayer().apply {
                    setAudioAttributes(audioAttrs)
                    setDataSource(applicationContext, uri)
                    isLooping = true
                    prepare()
                    setVolume(RAMP_START_VOLUME, RAMP_START_VOLUME)
                    start()
                }
                mediaPlayer = player

                rampJob?.cancel()
                rampJob = appScope.launch {
                    val steps = 30
                    val stepDelayMs = VOLUME_RAMP_MS / steps
                    for (step in 1..steps) {
                        if (!isActive || isMuted) break
                        delay(stepDelayMs)
                        val vol = (RAMP_START_VOLUME + (1f - RAMP_START_VOLUME) * (step.toFloat() / steps))
                            .coerceIn(RAMP_START_VOLUME, 1f)
                        runCatching { mediaPlayer?.setVolume(vol, vol) }
                    }
                }
            }
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "ALARM_MEDIA_PLAYER_ERROR err=${err.message}", err)
        }
    }

    private fun stopAudioAndVibration() {
        rampJob?.cancel()
        rampJob = null
        runCatching {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.reset()
                mp.release()
            }
        }
        mediaPlayer = null
        runCatching {
            audioFocusRequest?.let { req -> audioManager?.abandonAudioFocusRequest(req) }
        }
        audioFocusRequest = null
        runCatching { vibratorManager?.defaultVibrator?.cancel() }
    }

    private fun startForegroundCompat(notification: Notification) {
        runCatching {
            startForeground(
                NotificationIds.ALARM_RINGER_FGS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }.onFailure { err ->
            Log.e(AlarmConstants.PROD_LOG_TAG, "ALARM_START_FGS_FAILED err=${err.message}", err)
        }
    }

    private fun buildMinimalForegroundNotification(
        occurrenceId: String,
        title: String,
        subtitle: String,
        firedAtMs: Long,
    ): Notification {
        val fullScreenPi = buildFullScreenPendingIntent(occurrenceId, firedAtMs)
        return NotificationCompat.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(ReminderNotifier.accentColorInt(com.todoassistant.domain.presentation.PresentationAccent.DANGER))
            .setContentTitle("强提醒：$title")
            .setContentText(subtitle)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setSilent(true) // P1-1: AlarmRingerService plays audio/vibration itself; prevent HyperOS alarm_v2 double sound!
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .build()
    }

    private suspend fun buildFullForegroundNotification(
        item: AlarmRingItem,
        extraCount: Int,
        occurrence: Occurrence,
        task: Task,
        model: PresentationModel,
    ): Notification {
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val hyperIslandEnabled = preferencesRepository.isHyperIslandEnabled()
        val title = if (extraCount > 0) {
            "强提醒：${item.title}（还有 $extraCount 个）"
        } else {
            "强提醒：${item.title}"
        }
        val fullScreenPi = buildFullScreenPendingIntent(item.occurrenceId, item.firedAtMs)

        val extras = Bundle()
        HyperIslandParamBuilder.attachIfSupported(
            context = this,
            extras = extras,
            model = model,
            scene = HyperIslandScene.ALARM_RINGING,
            userEnabled = hyperIslandEnabled,
            enableFloat = true,
        )

        val builder = NotificationCompat.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(ReminderNotifier.accentColorInt(com.todoassistant.domain.presentation.PresentationAccent.DANGER))
            .setContentTitle(title)
            .setContentText(item.subtitle)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (item.notes.isNotBlank()) "${item.subtitle}\n${item.notes}" else item.subtitle,
                ),
            )
            .setWhen(item.firedAtMs)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setSilent(true) // P1-1: Suppress system channel sound/vibration so MediaPlayer + Vibrator never overlap on HyperOS 4.0.
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPi, true)
            .setContentIntent(fullScreenPi)
            .addExtras(extras)

        ReminderNotifier.applyPrivacy(this, builder, privacyMode, isTimer = false, chronoBaseMs = null)
        ReminderNotifier.addActions(this, builder, occurrence, task, model.actions)
        return builder.build()
    }

    private fun buildFullScreenPendingIntent(occurrenceId: String, firedAtMs: Long): PendingIntent {
        val intent = Intent(this, FullScreenAlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
            putExtra(AlarmConstants.EXTRA_FIRED_AT, firedAtMs)
        }
        return PendingIntent.getActivity(
            this,
            3_200_000 + (NotificationIds.stableHashPositive("fs:$occurrenceId") % 250_000),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun publishState() {
        val snapshot = synchronized(queueLock) { queue.toList() }
        _state.value = AlarmRingerState(queue = snapshot, isMuted = isMuted)
    }

    companion object {
        const val ACTION_RING = "com.todoassistant.action.ALARM_RINGER_RING"
        const val ACTION_MUTE = "com.todoassistant.action.ALARM_RINGER_MUTE"
        const val ACTION_DISMISS_OCCURRENCE = "com.todoassistant.action.ALARM_RINGER_DISMISS_OCC"
        const val ACTION_STOP_ALL = "com.todoassistant.action.ALARM_RINGER_STOP_ALL"

        private const val RAMP_START_VOLUME = 0.30f
        private const val VOLUME_RAMP_MS = 15_000L

        private val _state = MutableStateFlow(AlarmRingerState())
        val state: StateFlow<AlarmRingerState> = _state.asStateFlow()

        fun startRinging(
            context: Context,
            occurrenceId: String,
            title: String,
            subtitle: String,
            firedAtMs: Long,
        ) {
            val intent = Intent(context, AlarmRingerService::class.java).apply {
                action = ACTION_RING
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
                putExtra(AlarmConstants.EXTRA_TITLE, title)
                putExtra(AlarmConstants.EXTRA_SUBTITLE, subtitle)
                putExtra(AlarmConstants.EXTRA_FIRED_AT, firedAtMs)
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                Log.e(AlarmConstants.PROD_LOG_TAG, "ALARM_START_SERVICE_FAILED occId=$occurrenceId err=${err.message}", err)
            }
        }

        fun muteCurrent(context: Context) {
            if (_state.value.queue.isEmpty()) return
            runCatching {
                context.startService(
                    Intent(context, AlarmRingerService::class.java).apply { action = ACTION_MUTE },
                )
            }
        }

        fun dismissOccurrence(context: Context, occurrenceId: String) {
            if (_state.value.queue.none { it.occurrenceId == occurrenceId }) return
            runCatching {
                context.startService(
                    Intent(context, AlarmRingerService::class.java).apply {
                        action = ACTION_DISMISS_OCCURRENCE
                        putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
                    },
                )
            }
        }
    }
}
