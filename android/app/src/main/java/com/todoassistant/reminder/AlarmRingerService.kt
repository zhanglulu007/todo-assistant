package com.todoassistant.reminder

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Occurrence
import com.todoassistant.domain.Task
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationModel
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.LockscreenPrivacy
import com.todoassistant.platform.hyperos.HyperIslandActionSpec
import com.todoassistant.platform.hyperos.HyperIslandParamBuilder
import com.todoassistant.platform.hyperos.HyperIslandScene
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.shizuku.XmsfBlockStrategy
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.reminder.notify.NotificationIconCache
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
    val silentOnly: Boolean = false,
    val vibrateWhenSilent: Boolean = false,
    val useFullScreen: Boolean = true,
    val subTextBadge: String? = null,
)

data class AlarmRingerState(
    val queue: List<AlarmRingItem> = emptyList(),
    val isMuted: Boolean = false,
) {
    val activeItem: AlarmRingItem?
        get() = queue.firstOrNull()
}

/**
 * T-B1 / SP-1 (Scheme A2, Decision D10):
 * Sole audio & vibration producer for `ackMode == ALARM` reminders.
 *
 * - Reuses existing `alarm_v2` channel in-place (NEVER deletes/recreates `alarm_v3`).
 * - REMOVES `.setSilent(true)` (which caused HyperOS 4.0 to bury & collapse the card at rank 3+ with airtimeCount=0).
 * - Requests Android 16+ `Notification.EXTRA_REQUEST_PROMOTED_ONGOING = true` + `setShortCriticalText("强提醒")`
 *   + 72dp red circular alarm `largeIcon` so the strong alarm pins to rank #1 with expanded action pills,
 *   appears on status bar Super Island `[强提醒]`, AOD, and lockscreen focus slot.
 * - Acquires `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` on `USAGE_ALARM` BEFORE `startForeground()`, and delays
 *   MediaPlayer ramp by 600ms when `ringerMode == RINGER_MODE_NORMAL` to prevent overlapping system channel chime.
 * - Uses in-app selected alarm ringtone URI (`S2-02`) before falling back to system `TYPE_ALARM`.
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
    lateinit var xmsfFirewallController: XmsfFirewallController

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
    private var foregroundStarted = false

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
                cancelAlarmCapsuleCompanion()
                releaseXmsfIfNeededAsync()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RING -> {
                val occId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
                val firedAtMs = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
                val silentOnly = intent.getBooleanExtra(AlarmConstants.EXTRA_SILENT_ONLY, false)
                val vibrateWhenSilent = intent.getBooleanExtra(AlarmConstants.EXTRA_VIBRATE_WHEN_SILENT, false)
                val useFullScreen = intent.getBooleanExtra(AlarmConstants.EXTRA_USE_FULL_SCREEN, true)
                val subTextBadge = intent.getStringExtra(AlarmConstants.EXTRA_SUBTEXT_BADGE)?.ifBlank { null }
                if (occId.isBlank()) {
                    if (synchronized(queueLock) { queue.isEmpty() }) stopSelf()
                    return START_NOT_STICKY
                }
                // SP-1 / T-B1: Acquire exclusive alarm audio focus BEFORE posting foreground notification
                // so any existing alarm_v2 system sound is suppressed cleanly without calling setSilent(true).
                if (!silentOnly) {
                    requestExclusiveAlarmAudioFocus()
                }
                if (!foregroundStarted) {
                    val quickTitle = intent.getStringExtra(AlarmConstants.EXTRA_TITLE).orEmpty().ifBlank { "强提醒" }
                    val quickSub = intent.getStringExtra(AlarmConstants.EXTRA_SUBTITLE).orEmpty().ifBlank { "强提醒到点" }
                    val placeholder = buildMinimalForegroundNotification(
                        occurrenceId = occId,
                        title = quickTitle,
                        subtitle = quickSub,
                        firedAtMs = firedAtMs,
                        onlyAlertOnce = silentOnly,
                        useFullScreen = useFullScreen,
                    )
                    startForegroundCompat(placeholder)
                    foregroundStarted = true
                }

                appScope.launch {
                    enqueueFromRepository(occId, firedAtMs, silentOnly, vibrateWhenSilent, useFullScreen, subTextBadge)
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
        cancelAlarmCapsuleCompanion()
        releaseXmsfIfNeededAsync()
        synchronized(queueLock) { queue.clear() }
        foregroundStarted = false
        publishState()
        super.onDestroy()
    }

    private suspend fun enqueueFromRepository(
        occurrenceId: String,
        firedAtMs: Long,
        silentOnly: Boolean,
        vibrateWhenSilent: Boolean = false,
        useFullScreen: Boolean = true,
        subTextBadge: String? = null,
    ) {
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
            silentOnly = silentOnly,
            vibrateWhenSilent = vibrateWhenSilent,
            useFullScreen = useFullScreen,
            subTextBadge = subTextBadge,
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
        // Always bind the foreground notification & actions to the active queue head (not a newly queued 2nd item).
        val headData = if (activeHead.occurrenceId == occurrenceId) {
            Triple(occ, task, model)
        } else {
            val headWithTask = todoRepository.getOccurrenceWithTask(activeHead.occurrenceId)
            if (headWithTask != null) {
                Triple(
                    headWithTask.occurrence,
                    headWithTask.task,
                    ReminderPresentation.of(headWithTask.occurrence, headWithTask.task, activeHead.firedAtMs, zone),
                )
            } else {
                Triple(occ, task, model)
            }
        }
        val notif = buildFullForegroundNotification(
            item = activeHead,
            extraCount = extraCount,
            occurrence = headData.first,
            task = headData.second,
            model = headData.third,
            // Placeholder already posted; always set onlyAlertOnce = true on updates/queue redraws!
            onlyAlertOnce = true,
        )
        postForegroundAlarmNotification(
            item = activeHead,
            extraCount = extraCount,
            occurrence = headData.first,
            task = headData.second,
            model = headData.third,
            fallbackNotification = notif,
        )

        if (isNewHead) {
            isMuted = activeHead.silentOnly
            publishState()
            when {
                !activeHead.silentOnly -> startRingingAndVibration()
                activeHead.vibrateWhenSilent -> startVibrationOnly()
                else -> stopAudioAndVibration()
            }
            armRingTimeout(activeHead)
        }
        Log.i(
            AlarmConstants.PROD_LOG_TAG,
            "ALARM_RINGER_ACTIVE occId=${activeHead.occurrenceId} queueSize=${extraCount + 1} " +
                "timeoutSec=${activeHead.ringTimeoutSeconds} silentOnly=${activeHead.silentOnly}",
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
            cancelAlarmCapsuleCompanion()
            releaseXmsfIfNeededAsync()
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelf()
            return
        }

        if (wasHead) {
            timeoutJob?.cancel()
            stopAudioAndVibration()
            isMuted = nextHead.silentOnly
            publishState()
            when {
                !nextHead.silentOnly -> startRingingAndVibration()
                nextHead.vibrateWhenSilent -> startVibrationOnly()
            }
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
                    val notif = buildFullForegroundNotification(
                        item = nextHead,
                        extraCount = extra,
                        occurrence = refreshed.occurrence,
                        task = refreshed.task,
                        model = model,
                        onlyAlertOnce = true,
                    )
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

    private fun requestExclusiveAlarmAudioFocus() {
        runCatching {
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            audioFocusRequest?.let { prev -> audioManager?.abandonAudioFocusRequest(prev) }
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(audioAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener {}
                .build()
            audioManager?.requestAudioFocus(focusReq)
            audioFocusRequest = focusReq
        }
    }

    private fun startVibrationOnly() {
        stopAudioAndVibration()
        runCatching {
            val effect = VibrationEffect.createWaveform(longArrayOf(0L, 450L, 350L, 450L), 0)
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibratorManager?.defaultVibrator?.vibrate(effect, attrs)
        }
    }

    private fun startRingingAndVibration() {
        stopAudioAndVibration()
        requestExclusiveAlarmAudioFocus()

        // Vibration loop with USAGE_ALARM
        runCatching {
            val effect = VibrationEffect.createWaveform(longArrayOf(0L, 450L, 350L, 450L), 0)
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vibratorManager?.defaultVibrator?.vibrate(effect, attrs)
        }

        val ringerMode = com.todoassistant.platform.dnd.SystemDndMonitor.readActualRingerMode(
            applicationContext,
            audioManager,
        )
        val startDelayMs = if (ringerMode == AudioManager.RINGER_MODE_NORMAL) NORMAL_RINGER_START_DELAY_MS else 0L

        rampJob?.cancel()
        rampJob = appScope.launch {
            if (startDelayMs > 0L) {
                delay(startDelayMs)
            }
            if (!isActive || isMuted) return@launch

            runCatching {
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val customUriStr = preferencesRepository.getAlarmRingtoneUri()
                val uri = customUriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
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
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                Log.e(AlarmConstants.PROD_LOG_TAG, "ALARM_MEDIA_PLAYER_ERROR err=${err.message}", err)
            }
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

    private fun releaseXmsfIfNeededAsync() {
        if (::appScope.isInitialized && ::xmsfFirewallController.isInitialized) {
            appScope.launch {
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
            }
        }
    }

    private suspend fun postForegroundAlarmNotification(
        item: AlarmRingItem,
        extraCount: Int,
        occurrence: Occurrence,
        task: Task,
        model: PresentationModel,
        fallbackNotification: Notification,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            startForegroundCompat(fallbackNotification)
            return
        }
        val liveMode = preferencesRepository.getLiveDisplayMode()
        val usesPromoted = liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE ||
            liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY
        val hyperEnabled = preferencesRepository.isHyperIslandEnabled()
        val canUsePathA = usesPromoted &&
            hyperEnabled &&
            HyperIslandSupport.inspect(this).isAvailable &&
            xmsfFirewallController.isAvailable()

        if (!canUsePathA) {
            startForegroundCompat(fallbackNotification)
            return
        }

        val strategy = XmsfBlockStrategy.fromWireName(preferencesRepository.getHyperIslandShizukuStrategy())
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val zone = ZoneId.systemDefault()
        val title = if (extraCount > 0) "${item.title}（+$extraCount）" else item.title
        val nagSummary = ReminderPresentation.formatNagCountSummary(occurrence, task)
        val badge = item.subTextBadge ?: if (item.silentOnly) "勿扰静默" else null
        val badgeText = if (badge != null) "$nagSummary · $badge" else nagSummary
        val scheduledPart = occurrence.scheduledAtMs?.let { "计划 ${ReminderPresentation.formatTime(it, zone)}" }
            ?: item.subtitle
        val fullScreenPi = buildFullScreenPendingIntent(item.occurrenceId, item.firedAtMs)

        xmsfFirewallController.postWithGuard(
            strategy = strategy,
            postWithParamV2 = {
                val n = buildPromotedFullAlarmNotification(
                    item = item,
                    occurrence = occurrence,
                    task = task,
                    model = model,
                    title = title,
                    scheduledPart = scheduledPart,
                    badgeText = badgeText,
                    notes = item.notes,
                    onlyAlertOnce = true,
                    privacyMode = privacyMode,
                    fullScreenPi = fullScreenPi,
                    attachHyperIslandParam = true,
                )
                startForegroundCompat(n)
            },
            postFallbackPathB = {
                startForegroundCompat(fallbackNotification)
            },
        )
    }

    private fun cancelAlarmCapsuleCompanion() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NotificationIds.ALARM_LIVE_CAPSULE)
        }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun postAlarmCapsuleCompanion(
        title: String,
        subtitle: String,
        firedAtMs: Long,
        privacyMode: String,
        fullScreenPi: PendingIntent,
    ) {
        val redMinimalIcon = NotificationIconCache.redAlarmCircleIcon(this)
        val extras = Bundle()
        // Silent high-importance channel keeps Super Island + AOD active without ever double-ringing.
        val builder = Notification.Builder(this, NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setLargeIcon(redMinimalIcon)
            .setColor(0xFFFF3B30.toInt())
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(Notification.BigTextStyle().bigText("强提醒 · $subtitle"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(false)
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setSortKey("0")
            .setCategory(Notification.CATEGORY_ALARM)
            .setShortCriticalText(ALARM_CAPSULE_TEXT)
            .setContentIntent(fullScreenPi)
        ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
        builder.addExtras(extras)
        ReminderNotifier.applyPlatformPrivacy(
            context = this,
            builder = builder,
            privacyMode = privacyMode,
            kind = com.todoassistant.domain.presentation.PresentationKind.ALARM_RINGING,
            timeEpochMs = firedAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_TIMER_LIVE_V2,
            smallIconRes = R.drawable.ic_stat_alarm,
            largeIcon = redMinimalIcon,
        )
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NotificationIds.ALARM_LIVE_CAPSULE, builder.build())
        }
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
        onlyAlertOnce: Boolean,
        useFullScreen: Boolean = true,
    ): Notification {
        val fullScreenPi = buildFullScreenPendingIntent(occurrenceId, firedAtMs)
        val privacyMode = preferencesRepository.cachedLockscreenPrivacyMode
        val donePi = ReminderNotifier.buildPendingIntentForAction(
            context = this,
            occurrenceId = occurrenceId,
            timezone = ZoneId.systemDefault().id,
            kind = com.todoassistant.domain.presentation.PresentationActionKind.DONE,
        )
        val snoozePi = ReminderNotifier.buildPendingIntentForAction(
            context = this,
            occurrenceId = occurrenceId,
            timezone = ZoneId.systemDefault().id,
            kind = com.todoassistant.domain.presentation.PresentationActionKind.SNOOZE_10M,
        )
        val liveMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            preferencesRepository.cachedLiveDisplayMode
        } else {
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            (liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE ||
                liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY)
        ) {
            cancelAlarmCapsuleCompanion()
            return buildPromotedMinimalAlarmNotification(
                title = title,
                subtitle = subtitle,
                firedAtMs = firedAtMs,
                onlyAlertOnce = onlyAlertOnce,
                useFullScreen = useFullScreen,
                privacyMode = privacyMode,
                fullScreenPi = fullScreenPi,
                snoozePi = snoozePi,
                donePi = donePi,
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST
        ) {
            postAlarmCapsuleCompanion(
                title = title,
                subtitle = subtitle,
                firedAtMs = firedAtMs,
                privacyMode = privacyMode,
                fullScreenPi = fullScreenPi,
            )
        } else {
            cancelAlarmCapsuleCompanion()
        }
        val actions = buildList {
            if (snoozePi != null) add(com.todoassistant.reminder.notify.NotifCardAction("+10分", snoozePi, com.todoassistant.reminder.notify.NotifButtonStyle.SECONDARY))
            if (donePi != null) add(com.todoassistant.reminder.notify.NotifCardAction("完成", donePi, com.todoassistant.reminder.notify.NotifButtonStyle.PRIMARY_RED))
        }
        val cards = com.todoassistant.reminder.notify.NotificationCardRenderer.buildReminderCard(
            context = this,
            theme = com.todoassistant.reminder.notify.NotifCardTheme.RED,
            iconRes = R.drawable.ic_stat_alarm,
            headerText = "强提醒",
            badgeText = "响铃中",
            title = title,
            body = subtitle,
            actions = actions,
        )
        // SP-1 / N2-01: NEVER call setSilent(true) on alarm_v2.
        val builder = NotificationCompat.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.DANGER))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText("强提醒")
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
        com.todoassistant.reminder.notify.NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = true)
        if (useFullScreen) {
            builder.setFullScreenIntent(fullScreenPi, true)
        }
        ReminderNotifier.applyPrivacy(
            context = this,
            builder = builder,
            privacyMode = privacyMode,
            kind = com.todoassistant.domain.presentation.PresentationKind.ALARM_RINGING,
            timeEpochMs = firedAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            smallIconRes = R.drawable.ic_stat_alarm,
            largeIconBitmap = null,
        )
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildPromotedMinimalAlarmNotification(
        title: String,
        subtitle: String,
        firedAtMs: Long,
        onlyAlertOnce: Boolean,
        useFullScreen: Boolean,
        privacyMode: String,
        fullScreenPi: PendingIntent,
        snoozePi: PendingIntent?,
        donePi: PendingIntent?,
    ): Notification {
        val redIcon = NotificationIconCache.redAlarmCircleIcon(this)
        val extras = Bundle()
        val builder = Notification.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setLargeIcon(redIcon)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.DANGER))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(Notification.BigTextStyle().bigText("强提醒 · $subtitle"))
            .setUsesChronometer(true)
            .setChronometerCountDown(false)
            .setWhen(firedAtMs)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setAutoCancel(false)
            .setShortCriticalText(ALARM_CAPSULE_TEXT)
            .setContentIntent(fullScreenPi)
        ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
        builder.addExtras(extras)
        if (useFullScreen) {
            builder.setFullScreenIntent(fullScreenPi, true)
        }
        if (snoozePi != null) {
            val label = ReminderNotifier.stylePromotedActionLabel(
                this,
                "+10 分钟",
                com.todoassistant.reminder.notify.NotifButtonStyle.SECONDARY,
            )
            builder.addAction(
                Notification.Action.Builder(null as Icon?, label, snoozePi)
                    .setAuthenticationRequired(
                        LockscreenPrivacy.requiresAuthentication(
                            privacyMode,
                            com.todoassistant.domain.presentation.PresentationActionKind.SNOOZE_10M,
                        ),
                    )
                    .build(),
            )
        }
        if (donePi != null) {
            val label = ReminderNotifier.stylePromotedActionLabel(
                this,
                "完成",
                com.todoassistant.reminder.notify.NotifButtonStyle.PRIMARY_RED,
            )
            builder.addAction(
                Notification.Action.Builder(null as Icon?, label, donePi)
                    .setAuthenticationRequired(
                        LockscreenPrivacy.requiresAuthentication(
                            privacyMode,
                            com.todoassistant.domain.presentation.PresentationActionKind.DONE,
                        ),
                    )
                    .build(),
            )
        }
        ReminderNotifier.applyPlatformPrivacy(
            context = this,
            builder = builder,
            privacyMode = privacyMode,
            kind = com.todoassistant.domain.presentation.PresentationKind.ALARM_RINGING,
            timeEpochMs = firedAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            smallIconRes = R.drawable.ic_stat_alarm,
            largeIcon = redIcon,
        )
        return builder.build()
    }

    private suspend fun buildFullForegroundNotification(
        item: AlarmRingItem,
        extraCount: Int,
        occurrence: Occurrence,
        task: Task,
        model: PresentationModel,
        onlyAlertOnce: Boolean,
    ): Notification {
        val privacyMode = preferencesRepository.getLockscreenPrivacyMode()
        val liveMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            preferencesRepository.getLiveDisplayMode()
        } else {
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
        }
        val zone = ZoneId.systemDefault()
        val title = if (extraCount > 0) "${item.title}（+$extraCount）" else item.title
        val nagSummary = ReminderPresentation.formatNagCountSummary(occurrence, task)
        val badge = item.subTextBadge ?: if (item.silentOnly) "勿扰静默" else null
        val badgeText = if (badge != null) "$nagSummary · $badge" else nagSummary
        val scheduledPart = occurrence.scheduledAtMs?.let { "计划 ${ReminderPresentation.formatTime(it, zone)}" }
            ?: item.subtitle
        val bodyText = if (item.notes.isNotBlank()) "强提醒 · $scheduledPart · ${item.notes}" else "强提醒 · $scheduledPart"
        val fullScreenPi = buildFullScreenPendingIntent(item.occurrenceId, item.firedAtMs)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            (liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE ||
                liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY)
        ) {
            cancelAlarmCapsuleCompanion()
            return buildPromotedFullAlarmNotification(
                item = item,
                occurrence = occurrence,
                task = task,
                model = model,
                title = title,
                scheduledPart = scheduledPart,
                badgeText = badgeText,
                notes = item.notes,
                onlyAlertOnce = onlyAlertOnce,
                privacyMode = privacyMode,
                fullScreenPi = fullScreenPi,
                attachHyperIslandParam = false,
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            liveMode == DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST
        ) {
            postAlarmCapsuleCompanion(
                title = title,
                subtitle = "$scheduledPart · $badgeText",
                firedAtMs = item.firedAtMs,
                privacyMode = privacyMode,
                fullScreenPi = fullScreenPi,
            )
        } else {
            cancelAlarmCapsuleCompanion()
        }

        val cardActions = model.actions.take(3).mapNotNull { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = this,
                occurrenceId = occurrence.id,
                timezone = task.timezone,
                kind = act.kind,
            ) ?: return@mapNotNull null
            com.todoassistant.reminder.notify.NotifCardAction(
                label = act.label.replace(" ", ""),
                pendingIntent = pi,
                style = if (act.isPrimary) {
                    com.todoassistant.reminder.notify.NotifButtonStyle.PRIMARY_RED
                } else {
                    com.todoassistant.reminder.notify.NotifButtonStyle.SECONDARY
                },
            )
        }
        val cards = com.todoassistant.reminder.notify.NotificationCardRenderer.buildReminderCard(
            context = this,
            theme = com.todoassistant.reminder.notify.NotifCardTheme.RED,
            iconRes = R.drawable.ic_stat_alarm,
            headerText = "强提醒",
            badgeText = badgeText,
            title = title,
            body = bodyText,
            actions = cardActions,
        )

        // Rich custom alarm shade & heads-up card (never setSilent(true) on alarm_v2).
        val builder = NotificationCompat.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.DANGER))
            .setContentTitle(title)
            .setContentText(scheduledPart)
            .setSubText("强提醒 · $badgeText")
            .setWhen(item.firedAtMs)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
        com.todoassistant.reminder.notify.NotificationCardRenderer.applyCustomCard(builder, cards, enableHeadsUp = true)

        if (item.useFullScreen) {
            builder.setFullScreenIntent(fullScreenPi, true)
        }

        ReminderNotifier.applyPrivacy(
            context = this,
            builder = builder,
            privacyMode = privacyMode,
            kind = model.kind,
            timeEpochMs = item.scheduledAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            smallIconRes = R.drawable.ic_stat_alarm,
            largeIconBitmap = null,
        )
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildPromotedFullAlarmNotification(
        item: AlarmRingItem,
        occurrence: Occurrence,
        task: Task,
        model: PresentationModel,
        title: String,
        scheduledPart: String,
        badgeText: String,
        notes: String,
        onlyAlertOnce: Boolean,
        privacyMode: String,
        fullScreenPi: PendingIntent,
        attachHyperIslandParam: Boolean = false,
    ): Notification {
        val redIcon = NotificationIconCache.redAlarmCircleIcon(this)
        val summaryLine = "$scheduledPart · $badgeText"
        val bigText = if (notes.isNotBlank()) "$summaryLine\n$notes" else summaryLine
        val extras = Bundle()
        val secondary = model.actions.filterNot { it.isPrimary }
        val primary = model.actions.filter { it.isPrimary }
        val ordered = (secondary + primary).take(2)
        val total = ordered.size

        val hyperParamAttached = if (attachHyperIslandParam) {
            val hyperActions = ordered.mapNotNull { act ->
                val pi = ReminderNotifier.buildPendingIntentForAction(
                    context = this,
                    occurrenceId = occurrence.id,
                    timezone = task.timezone,
                    kind = act.kind,
                ) ?: return@mapNotNull null
                HyperIslandActionSpec(
                    label = com.todoassistant.reminder.notify.NotificationCardRenderer.formatActionLabel(act.label, total),
                    isPrimary = act.isPrimary,
                    pendingIntent = pi,
                    iconRes = if (act.isPrimary) R.drawable.ic_action_check else R.drawable.ic_action_extend_clock,
                    authRequired = LockscreenPrivacy.requiresAuthentication(privacyMode, act.kind),
                )
            }
            HyperIslandParamBuilder.attachIfSupported(
                context = this,
                extras = extras,
                model = model,
                scene = HyperIslandScene.ALARM_RINGING,
                userEnabled = true,
                enableFloat = !item.silentOnly,
                contentOverride = summaryLine,
                nowMs = item.firedAtMs,
                privacyMode = privacyMode,
                actions = hyperActions,
            )
        } else {
            false
        }

        val builder = Notification.Builder(this, NotificationChannelRegistry.CHANNEL_ALARM_V2)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setLargeIcon(redIcon)
            .setColor(ReminderNotifier.accentColorInt(PresentationAccent.DANGER))
            .setContentTitle(title)
            .setContentText(summaryLine)
            .setGroup("todo_alarm_island")
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setUsesChronometer(true)
            .setChronometerCountDown(false)
            .setWhen(item.firedAtMs)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPi)
        if (!hyperParamAttached) {
            builder.setShortCriticalText(ALARM_CAPSULE_TEXT)
            ReminderNotifier.applyPromotedOngoingRequest(builder, extras)
        }
        builder.addExtras(extras)
        if (item.useFullScreen) {
            builder.setFullScreenIntent(fullScreenPi, true)
        }

        ordered.forEach { act ->
            val pi = ReminderNotifier.buildPendingIntentForAction(
                context = this,
                occurrenceId = occurrence.id,
                timezone = task.timezone,
                kind = act.kind,
            ) ?: return@forEach
            val style = if (act.isPrimary) {
                com.todoassistant.reminder.notify.NotifButtonStyle.PRIMARY_RED
            } else {
                com.todoassistant.reminder.notify.NotifButtonStyle.SECONDARY
            }
            val displayLabel = com.todoassistant.reminder.notify.NotificationCardRenderer.formatActionLabel(act.label, total)
            val styledLabel = ReminderNotifier.stylePromotedActionLabel(this, displayLabel, style)
            builder.addAction(
                Notification.Action.Builder(null as Icon?, styledLabel, pi)
                    .setAuthenticationRequired(LockscreenPrivacy.requiresAuthentication(privacyMode, act.kind))
                    .build(),
            )
        }

        ReminderNotifier.applyPlatformPrivacy(
            context = this,
            builder = builder,
            privacyMode = privacyMode,
            kind = model.kind,
            timeEpochMs = item.scheduledAtMs,
            isTimer = false,
            chronoBaseMs = null,
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            smallIconRes = R.drawable.ic_stat_alarm,
            largeIcon = redIcon,
        )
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
        const val ALARM_CAPSULE_TEXT = "强提醒"

        private const val RAMP_START_VOLUME = 0.30f
        private const val VOLUME_RAMP_MS = 15_000L
        private const val NORMAL_RINGER_START_DELAY_MS = 600L

        private val _state = MutableStateFlow(AlarmRingerState())
        val state: StateFlow<AlarmRingerState> = _state.asStateFlow()

        fun startRinging(
            context: Context,
            occurrenceId: String,
            title: String,
            subtitle: String,
            firedAtMs: Long,
            silentOnly: Boolean = false,
            vibrateWhenSilent: Boolean = false,
            useFullScreen: Boolean = true,
            subTextBadge: String? = null,
        ) {
            val intent = Intent(context, AlarmRingerService::class.java).apply {
                action = ACTION_RING
                putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
                putExtra(AlarmConstants.EXTRA_TITLE, title)
                putExtra(AlarmConstants.EXTRA_SUBTITLE, subtitle)
                putExtra(AlarmConstants.EXTRA_FIRED_AT, firedAtMs)
                putExtra(AlarmConstants.EXTRA_SILENT_ONLY, silentOnly)
                putExtra(AlarmConstants.EXTRA_VIBRATE_WHEN_SILENT, vibrateWhenSilent)
                putExtra(AlarmConstants.EXTRA_USE_FULL_SCREEN, useFullScreen)
                if (!subTextBadge.isNullOrBlank()) {
                    putExtra(AlarmConstants.EXTRA_SUBTEXT_BADGE, subTextBadge)
                }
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
