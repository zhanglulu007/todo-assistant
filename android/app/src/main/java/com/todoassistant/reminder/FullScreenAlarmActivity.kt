package com.todoassistant.reminder

import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.AlarmOn
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlin.math.roundToInt

private data class SpikeAlarmPayload(
    val alarmId: Long,
    val label: String,
    val scheduledAt: Long,
    val firedAt: Long,
    val delayMs: Long,
    val wasColdStart: Boolean,
)

/**
 * T-B2 / 01 §7.3: Redesigned lockscreen full-screen strong reminder Activity.
 *
 * - Pure black OLED dark UI (no flash, maximum lockscreen legibility).
 * - Never plays audio directly; observes [AlarmRingerService.state] as single source of truth (N-01).
 * - Validates DB state on `onCreate` and `onNewIntent`; auto-finishes if already terminal (N-02).
 * - Right-swipe-to-complete slider prevents pocket accidental dismissal.
 * - Volume keys mute audio without changing task state; Back key snoozes 10 minutes with Toast.
 * - "查看详情" requests keyguard unlock via `KeyguardManager.requestDismissKeyguard` before opening MainActivity.
 */
@AndroidEntryPoint
class FullScreenAlarmActivity : ComponentActivity() {

    @Inject
    lateinit var spikeScheduler: SpikeAlarmScheduler

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var timerNotifier: TimerNotifier

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    lateinit var systemDndMonitor: SystemDndMonitor

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private var directOccurrenceItem by mutableStateOf<AlarmRingItem?>(null)
    private var spikePayload by mutableStateOf<SpikeAlarmPayload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        handleIntent(intent)

        // N-02: Auto-finish if the active occurrence is resolved externally (PC sync / notification / widget).
        lifecycleScope.launch {
            todoRepository.occurrenceResolvedFlow.collect { resolvedId ->
                if (directOccurrenceItem?.occurrenceId == resolvedId) {
                    directOccurrenceItem = null
                    if (AlarmRingerService.state.value.queue.isEmpty()) {
                        finishCleanly()
                    }
                }
            }
        }

        setContent {
            TodoAssistantTheme(darkTheme = true) {
                val ringerState by AlarmRingerService.state.collectAsStateWithLifecycle()
                val dndSnapshot by systemDndMonitor.snapshot.collectAsStateWithLifecycle()
                val privacyMode by preferencesRepository.lockscreenPrivacyModeFlow.collectAsStateWithLifecycle(
                    initialValue = preferencesRepository.cachedLockscreenPrivacyMode,
                )
                val activeItem = ringerState.activeItem ?: directOccurrenceItem
                val showMutedWarningBanner = !dndSnapshot.canStrongAlarmAudiblyRing || activeItem?.silentOnly == true
                val hidePrivateDetails = privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE ||
                    privacyMode == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET

                // Close when service queue empties after initial load (and not a spike test).
                LaunchedEffect(ringerState.queue, directOccurrenceItem, spikePayload) {
                    if (spikePayload == null && ringerState.queue.isEmpty() && directOccurrenceItem == null) {
                        delay(250L)
                        if (AlarmRingerService.state.value.queue.isEmpty() && directOccurrenceItem == null) {
                            finishCleanly()
                        }
                    }
                }

                when {
                    activeItem != null -> {
                        val queuedExtra = (ringerState.queue.size - 1).coerceAtLeast(0)
                        BackHandler {
                            performSnooze(activeItem, minutes = 10, showBackToast = true)
                        }
                        LockscreenAlarmContent(
                            item = activeItem,
                            queuedExtraCount = queuedExtra,
                            isMuted = ringerState.isMuted,
                            showMutedWarningBanner = showMutedWarningBanner,
                            hidePrivateDetails = hidePrivateDetails,
                            onComplete = { performComplete(activeItem) },
                            onMute = { AlarmRingerService.muteCurrent(this) },
                            onSnooze10m = { performSnooze(activeItem, minutes = 10, showBackToast = false) },
                            onSnooze1h = { performSnooze(activeItem, minutes = 60, showBackToast = false) },
                            onSnoozeTonight = { performSnoozeTonight(activeItem) },
                            onExtendTimer = { mins -> performExtendTimer(activeItem, mins) },
                            onOpenDetail = { openDetailAfterUnlock(activeItem.occurrenceId) },
                            onOpenDndSettings = { openDndSettingsAfterUnlock() },
                        )
                    }

                    spikePayload != null -> {
                        val sp = spikePayload!!
                        SpikeAlarmOverlayContent(
                            payload = sp,
                            onDone = {
                                if (sp.alarmId > 0L) appScope.launch { spikeScheduler.markDone(sp.alarmId) }
                                finishCleanly()
                            },
                            onSnooze = {
                                if (sp.alarmId > 0L) appScope.launch { spikeScheduler.snooze(sp.alarmId) }
                                finishCleanly()
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_POWER
        ) {
            AlarmRingerService.muteCurrent(this)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) {
            finishCleanly()
            return
        }
        val occId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
        if (occId.isNotBlank()) {
            spikePayload = null
            val firedAt = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
            lifecycleScope.launch {
                val data = todoRepository.getOccurrenceWithTask(occId)
                if (data == null || data.occurrence.deleted || data.task.deleted || data.occurrence.state.isTerminal) {
                    Log.i(AlarmConstants.PROD_LOG_TAG, "FULLSCREEN_SKIP_TERMINAL occId=$occId")
                    AlarmRingerService.dismissOccurrence(this@FullScreenAlarmActivity, occId)
                    if (AlarmRingerService.state.value.queue.isEmpty()) {
                        finishCleanly()
                    }
                    return@launch
                }
                val zone = ZoneId.systemDefault()
                val model = ReminderPresentation.of(data.occurrence, data.task, firedAt, zone)
                directOccurrenceItem = AlarmRingItem(
                    occurrenceId = data.occurrence.id,
                    taskId = data.task.id,
                    title = data.task.title,
                    subtitle = model.subtitle,
                    notes = data.task.notes,
                    subtasksDone = data.task.subtasks.count { it.done },
                    subtasksTotal = data.task.subtasks.size,
                    scheduledAtMs = data.occurrence.scheduledAtMs ?: firedAt,
                    firedAtMs = firedAt,
                    timezone = data.task.timezone,
                    isTimer = data.task.triggerType == com.todoassistant.domain.TriggerType.TIMER,
                    nagIntervalMinutes = data.task.nagPolicy.safeIntervalMinutes,
                    ringTimeoutSeconds = 60,
                )
            }
            return
        }

        val alarmId = intent.getLongExtra(AlarmConstants.EXTRA_ALARM_ID, -1L)
        if (alarmId > 0L) {
            directOccurrenceItem = null
            spikePayload = SpikeAlarmPayload(
                alarmId = alarmId,
                label = intent.getStringExtra(AlarmConstants.EXTRA_LABEL).orEmpty().ifBlank { "强提醒测试" },
                scheduledAt = intent.getLongExtra(AlarmConstants.EXTRA_SCHEDULED_AT, System.currentTimeMillis()),
                firedAt = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis()),
                delayMs = intent.getLongExtra(AlarmConstants.EXTRA_DELAY_MS, 0L),
                wasColdStart = intent.getBooleanExtra(AlarmConstants.EXTRA_WAS_COLD_START, false),
            )
        } else if (AlarmRingerService.state.value.queue.isEmpty()) {
            finishCleanly()
        }
    }

    private fun performComplete(item: AlarmRingItem) {
        AlarmRingerService.dismissOccurrence(this, item.occurrenceId)
        appScope.launch {
            todoRepository.markDone(item.occurrenceId)
            timerNotifier.sync()
            widgetUpdater.updateAllWidgets()
            syncAfterAction()
        }
        advanceOrFinish(item.occurrenceId)
    }

    private fun performSnooze(item: AlarmRingItem, minutes: Int, showBackToast: Boolean) {
        AlarmRingerService.dismissOccurrence(this, item.occurrenceId)
        if (showBackToast) {
            Toast.makeText(applicationContext, "已推迟 $minutes 分钟后再次提醒", Toast.LENGTH_SHORT).show()
        }
        appScope.launch {
            todoRepository.snoozeMinutes(item.occurrenceId, minutes)
            timerNotifier.sync()
            widgetUpdater.updateAllWidgets()
            syncAfterAction()
        }
        advanceOrFinish(item.occurrenceId)
    }

    private fun performSnoozeTonight(item: AlarmRingItem) {
        AlarmRingerService.dismissOccurrence(this, item.occurrenceId)
        appScope.launch {
            todoRepository.snoozeTonight(item.occurrenceId, timezone = item.timezone)
            timerNotifier.sync()
            widgetUpdater.updateAllWidgets()
            syncAfterAction()
        }
        advanceOrFinish(item.occurrenceId)
    }

    private fun performExtendTimer(item: AlarmRingItem, minutes: Int) {
        AlarmRingerService.dismissOccurrence(this, item.occurrenceId)
        appScope.launch {
            todoRepository.extendMinutes(item.occurrenceId, minutes)
            timerNotifier.sync()
            widgetUpdater.updateAllWidgets()
            syncAfterAction()
        }
        advanceOrFinish(item.occurrenceId)
    }

    private fun openDetailAfterUnlock(occurrenceId: String) {
        AlarmRingerService.muteCurrent(this)
        val launchDetail = {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("todoassistant://occurrence/${Uri.encode(occurrenceId)}"),
                    this,
                    MainActivity::class.java,
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
            )
            finishCleanly()
        }

        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        launchDetail()
                    }
                },
            )
        } else {
            launchDetail()
        }
    }

    private fun openDndSettingsAfterUnlock() {
        AlarmRingerService.muteCurrent(this)
        val launchDnd = {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("todoassistant://settings/dnd"),
                    this,
                    MainActivity::class.java,
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
            )
            finishCleanly()
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        launchDnd()
                    }
                },
            )
        } else {
            launchDnd()
        }
    }

    private fun advanceOrFinish(handledOccId: String) {
        if (directOccurrenceItem?.occurrenceId == handledOccId) {
            directOccurrenceItem = null
        }
        val remaining = AlarmRingerService.state.value.queue.filterNot { it.occurrenceId == handledOccId }
        if (remaining.isEmpty()) {
            finishCleanly()
        }
    }

    private fun finishCleanly() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        finish()
    }

    private suspend fun syncAfterAction() {
        if (syncEngine.isPaired()) {
            withTimeoutOrNull(4_000L) {
                syncEngine.syncNow("fullscreen_alarm_action")
            }
        }
    }
}

@Composable
private fun LockscreenAlarmContent(
    item: AlarmRingItem,
    queuedExtraCount: Int,
    isMuted: Boolean,
    showMutedWarningBanner: Boolean,
    hidePrivateDetails: Boolean,
    onComplete: () -> Unit,
    onMute: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnooze1h: () -> Unit,
    onSnoozeTonight: () -> Unit,
    onExtendTimer: (Int) -> Unit,
    onOpenDetail: () -> Unit,
    onOpenDndSettings: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var notesExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(15_000L)
        }
    }

    val colors = TodoTheme.colors
    val zone = ZoneId.systemDefault()
    val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
    val timeText = nowZdt.format(DateTimeFormatter.ofPattern("HH:mm"))
    val dateHeader = TodoFormatting.formatSolarHeader(nowZdt.toLocalDate())
    val tonightLabel = ReminderStateMachine.tonightSnoozeLabel(nowMs, zone.id)

    val alarmRed = colors.danger
    val cardDark = colors.groupedSurface
    val buttonDark = colors.elevatedSurface
    val okGreen = colors.success
    val onDark = colors.onAccent

    val transition = rememberInfiniteTransition(label = "lockscreen_pulse")
    val pulseScale by transition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 800, easing = TodoMotion.EaseOutQuart),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_scale",
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.canvas,
        contentColor = onDark,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 1. Current Time + Date + Mute pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$timeText · $dateHeader",
                    style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                    color = onDark.copy(alpha = 0.72f),
                )
                TextButton(onClick = onMute, enabled = !isMuted) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeOff,
                        contentDescription = "静音",
                        tint = onDark.copy(alpha = if (isMuted) 0.35f else 0.78f),
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isMuted) "已静音" else "静音",
                        style = MaterialTheme.typography.labelMedium,
                        color = onDark.copy(alpha = if (isMuted) 0.35f else 0.78f),
                    )
                }
            }

            // 2-5. Pulsing Emblem + Title + Subtitle + Notes & Subtask progress
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(88.dp)
                        .scale(pulseScale)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(alarmRed, alarmRed.copy(alpha = 0.25f)),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AlarmOn,
                        contentDescription = null,
                        tint = onDark,
                        modifier = Modifier.size(40.dp),
                    )
                }

                if (showMutedWarningBanner) {
                    Surface(
                        onClick = onOpenDndSettings,
                        shape = RoundedCornerShape(12.dp),
                        color = alarmRed.copy(alpha = 0.24f),
                        border = BorderStroke(1.dp, alarmRed.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "⚠ 系统静音/勿扰已阻止铃声 · 点按查看设置",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onDangerContainer,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                if (queuedExtraCount > 0) {
                    IosBadgePill(
                        text = "还有 $queuedExtraCount 个强提醒待处理",
                        containerColor = alarmRed.copy(alpha = 0.22f),
                        contentColor = colors.onDangerContainer,
                    )
                }

                Text(
                    text = item.title,
                    fontSize = 22.sp,
                    lineHeight = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = onDark,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                    color = onDark.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                )

                if (item.notes.isNotBlank() || item.subtasksTotal > 0) {
                    if (hidePrivateDetails) {
                        Surface(
                            onClick = onOpenDetail,
                            shape = RoundedCornerShape(14.dp),
                            color = cardDark,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "备注与子任务已隐藏 · 解锁后查看详情",
                                style = MaterialTheme.typography.bodySmall,
                                color = onDark.copy(alpha = 0.65f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = cardDark,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { notesExpanded = !notesExpanded },
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (item.notes.isNotBlank()) {
                                    Text(
                                        text = item.notes,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = onDark.copy(alpha = 0.88f),
                                        maxLines = if (notesExpanded) 12 else 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (item.subtasksTotal > 0) {
                                    Text(
                                        text = "子任务进度：${item.subtasksDone}/${item.subtasksTotal}",
                                        style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
                                        color = onDark.copy(alpha = 0.65f),
                                    )
                                }
                            }
                        }
                    }
                }

                TextButton(onClick = onOpenDetail) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        tint = onDark.copy(alpha = 0.65f),
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "解锁查看详情",
                        style = MaterialTheme.typography.labelMedium,
                        color = onDark.copy(alpha = 0.65f),
                    )
                }
            }

            // 6-7. Swipe-to-Complete Slider + Secondary Actions
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SlideToCompleteBar(
                    resetKey = item.occurrenceId,
                    trackColor = cardDark,
                    knobColor = okGreen,
                    onCompleted = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        onComplete()
                    },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (item.isTimer) {
                        AlarmSecondaryPill(
                            label = "+5 分钟",
                            containerColor = buttonDark,
                            modifier = Modifier.weight(1f),
                            onClick = { onExtendTimer(5) },
                        )
                        AlarmSecondaryPill(
                            label = "+10 分钟",
                            containerColor = buttonDark,
                            modifier = Modifier.weight(1f),
                            onClick = { onExtendTimer(10) },
                        )
                    } else {
                        AlarmSecondaryPill(
                            label = "10 分钟",
                            containerColor = buttonDark,
                            modifier = Modifier.weight(1f),
                            onClick = onSnooze10m,
                        )
                        AlarmSecondaryPill(
                            label = "1 小时",
                            containerColor = buttonDark,
                            modifier = Modifier.weight(1f),
                            onClick = onSnooze1h,
                        )
                        AlarmSecondaryPill(
                            label = tonightLabel.substringBefore(" "),
                            containerColor = buttonDark,
                            modifier = Modifier.weight(1f),
                            onClick = onSnoozeTonight,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SlideToCompleteBar(
    resetKey: String,
    trackColor: Color,
    knobColor: Color,
    onCompleted: () -> Unit,
) {
    val density = LocalDensity.current
    val knobSizeDp = 44.dp
    val paddingDp = 4.dp
    var dragOffsetPx by remember(resetKey) { mutableFloatStateOf(0f) }
    var triggered by remember(resetKey) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(trackColor)
            .padding(paddingDp),
    ) {
        val maxDragPx = with(density) { (maxWidth - knobSizeDp).toPx().coerceAtLeast(1f) }
        val progress = (dragOffsetPx / maxDragPx).coerceIn(0f, 1f)

        val onDark = TodoTheme.colors.onAccent
        Text(
            text = "右滑完成 ›››",
            style = MaterialTheme.typography.titleSmall,
            color = onDark.copy(alpha = (0.78f * (1f - progress)).coerceIn(0.1f, 0.78f)),
            modifier = Modifier.align(Alignment.Center),
        )

        Box(
            modifier = Modifier
                .offset { IntOffset(dragOffsetPx.roundToInt(), 0) }
                .size(knobSizeDp)
                .clip(CircleShape)
                .background(knobColor)
                .draggable(
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta ->
                        if (!triggered) {
                            dragOffsetPx = (dragOffsetPx + delta).coerceIn(0f, maxDragPx)
                        }
                    },
                    onDragStopped = {
                        if (!triggered && dragOffsetPx >= maxDragPx * 0.72f) {
                            triggered = true
                            dragOffsetPx = maxDragPx
                            onCompleted()
                        } else if (!triggered) {
                            dragOffsetPx = 0f
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "右滑完成",
                tint = onDark,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun AlarmSecondaryPill(
    label: String,
    containerColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        contentColor = TodoTheme.colors.onAccent,
        modifier = modifier.height(48.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SpikeAlarmOverlayContent(
    payload: SpikeAlarmPayload,
    onDone: () -> Unit,
    onSnooze: () -> Unit,
) {
    val colors = TodoTheme.colors
    val onDark = colors.onAccent
    val zone = ZoneId.systemDefault()
    val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(zone)
    Surface(modifier = Modifier.fillMaxSize(), color = colors.canvas, contentColor = onDark) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(modifier = Modifier.height(16.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IosBadgePill(
                    text = "开发者强提醒测试",
                    containerColor = colors.accentContainer,
                    contentColor = colors.onAccentContainer,
                )
                Text(
                    text = payload.label,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "偏差 ${if (payload.delayMs >= 0) "+" else ""}${payload.delayMs} ms · ${if (payload.wasColdStart) "冷启动" else "热进程"}\n" +
                        "计划 ${fmt.format(Instant.ofEpochMilli(payload.scheduledAt))}\n" +
                        "触发 ${fmt.format(Instant.ofEpochMilli(payload.firedAt))}",
                    style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                    color = onDark.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                )
            }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onDone,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.success, contentColor = colors.onSuccess),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("完成测试")
                }
                OutlinedButton(
                    onClick = onSnooze,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, onDark.copy(alpha = 0.3f)),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("10 分钟后", color = onDark)
                }
            }
        }
    }
}
