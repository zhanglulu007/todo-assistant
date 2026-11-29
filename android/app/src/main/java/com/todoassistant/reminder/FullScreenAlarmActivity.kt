package com.todoassistant.reminder

import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Bundle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlarmOn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.ui.theme.tnumTextStyle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

private sealed interface AlarmScreenPayload {
    data class ProductionOccurrence(
        val occurrenceId: String,
        val title: String,
        val subtitle: String,
        val notes: String,
        val scheduledAt: Long,
        val firedAt: Long,
        val timezone: String,
    ) : AlarmScreenPayload

    data class SpikeTest(
        val alarmId: Long,
        val label: String,
        val scheduledAt: Long,
        val firedAt: Long,
        val delayMs: Long,
        val wasColdStart: Boolean,
    ) : AlarmScreenPayload
}

@AndroidEntryPoint
class FullScreenAlarmActivity : ComponentActivity() {

    @Inject
    lateinit var spikeScheduler: SpikeAlarmScheduler

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private var activeRingtone: Ringtone? = null
    private var vibratorManager: VibratorManager? = null
    private var payload by mutableStateOf<AlarmScreenPayload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()

        applyIntent(intent)
        startAlertFeedback()

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = DevicePreferencesRepository.THEME_MODE_SYSTEM,
            )
            TodoAssistantTheme(darkTheme = resolveDarkTheme(themeMode)) {
                when (val current = payload) {
                    is AlarmScreenPayload.ProductionOccurrence -> {
                        ProductionFullScreenAlarmContent(
                            payload = current,
                            onDone = {
                                stopAlertFeedback()
                                appScope.launch {
                                    todoRepository.markDone(current.occurrenceId)
                                    syncImmediatelyAfterAction()
                                }
                                finish()
                            },
                            onSnooze10m = {
                                stopAlertFeedback()
                                appScope.launch {
                                    todoRepository.snoozeMinutes(current.occurrenceId, 10)
                                    syncImmediatelyAfterAction()
                                }
                                finish()
                            },
                            onSnooze1h = {
                                stopAlertFeedback()
                                appScope.launch {
                                    todoRepository.snoozeMinutes(current.occurrenceId, 60)
                                    syncImmediatelyAfterAction()
                                }
                                finish()
                            },
                            onSnoozeTonight = {
                                stopAlertFeedback()
                                appScope.launch {
                                    todoRepository.snoozeTonight(
                                        occurrenceId = current.occurrenceId,
                                        timezone = current.timezone,
                                    )
                                    syncImmediatelyAfterAction()
                                }
                                finish()
                            },
                        )
                    }

                    is AlarmScreenPayload.SpikeTest -> {
                        SpikeFullScreenAlarmContent(
                            label = current.label,
                            scheduledAt = current.scheduledAt,
                            firedAt = current.firedAt,
                            delayMs = current.delayMs,
                            wasColdStart = current.wasColdStart,
                            onDone = {
                                stopAlertFeedback()
                                if (current.alarmId > 0L) {
                                    appScope.launch { spikeScheduler.markDone(current.alarmId) }
                                }
                                finish()
                            },
                            onSnooze = {
                                stopAlertFeedback()
                                if (current.alarmId > 0L) {
                                    appScope.launch { spikeScheduler.snooze(current.alarmId) }
                                }
                                finish()
                            },
                        )
                    }

                    null -> Unit
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    override fun onDestroy() {
        stopAlertFeedback()
        super.onDestroy()
    }

    private fun applyIntent(intent: Intent) {
        val occId = intent.getStringExtra(AlarmConstants.EXTRA_OCCURRENCE_ID).orEmpty()
        if (occId.isNotBlank()) {
            val title = intent.getStringExtra(AlarmConstants.EXTRA_TITLE).orEmpty().ifBlank { "强提醒" }
            val subtitle = intent.getStringExtra(AlarmConstants.EXTRA_SUBTITLE).orEmpty()
            val notes = intent.getStringExtra(AlarmConstants.EXTRA_NOTES).orEmpty()
            val scheduledAt = intent.getLongExtra(AlarmConstants.EXTRA_SCHEDULED_AT, System.currentTimeMillis())
            val firedAt = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
            val timezone = intent.getStringExtra(AlarmConstants.EXTRA_TIMEZONE)
                ?.ifBlank { null }
                ?: ZoneId.systemDefault().id

            Log.i(AlarmConstants.PROD_LOG_TAG, "FULLSCREEN_SHOWN occId=$occId title=\"$title\"")
            payload = AlarmScreenPayload.ProductionOccurrence(
                occurrenceId = occId,
                title = title,
                subtitle = subtitle,
                notes = notes,
                scheduledAt = scheduledAt,
                firedAt = firedAt,
                timezone = timezone,
            )
            return
        }

        val alarmId = intent.getLongExtra(AlarmConstants.EXTRA_ALARM_ID, -1L)
        val label = intent.getStringExtra(AlarmConstants.EXTRA_LABEL).orEmpty().ifBlank { "强提醒测试" }
        val scheduledAt = intent.getLongExtra(AlarmConstants.EXTRA_SCHEDULED_AT, System.currentTimeMillis())
        val firedAt = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
        val delayMs = intent.getLongExtra(AlarmConstants.EXTRA_DELAY_MS, 0L)
        val wasColdStart = intent.getBooleanExtra(AlarmConstants.EXTRA_WAS_COLD_START, false)

        Log.i(AlarmConstants.LOG_TAG, "FULLSCREEN_SHOWN id=$alarmId label=\"$label\" delayMs=$delayMs coldStart=$wasColdStart")
        payload = AlarmScreenPayload.SpikeTest(
            alarmId = alarmId,
            label = label,
            scheduledAt = scheduledAt,
            firedAt = firedAt,
            delayMs = delayMs,
            wasColdStart = wasColdStart,
        )
    }

    private fun startAlertFeedback() {
        runCatching {
            val vm = getSystemService(VibratorManager::class.java)
            vibratorManager = vm
            val effect = VibrationEffect.createWaveform(longArrayOf(0L, 450L, 350L, 450L), 0)
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vm.defaultVibrator.vibrate(effect, attrs)
        }

        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(applicationContext, uri)
            ringtone?.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone?.play()
            activeRingtone = ringtone
        }

        // Safety auto-silence after 20 seconds so unattended alarms don't ring indefinitely.
        lifecycleScope.launch {
            delay(20_000L)
            stopAlertFeedback()
        }
    }

    private fun stopAlertFeedback() {
        runCatching { activeRingtone?.stop() }
        activeRingtone = null
        runCatching { vibratorManager?.defaultVibrator?.cancel() }
    }

    private suspend fun syncImmediatelyAfterAction() {
        if (syncEngine.isPaired()) {
            withTimeoutOrNull(4_000L) {
                syncEngine.syncNow("fullscreen_alarm_action")
            }
        }
    }
}

private val fullScreenTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    .withZone(ZoneId.systemDefault())

private val prodTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    .withZone(ZoneId.systemDefault())

@Composable
private fun PulsingAlarmEmblem(
    accentColor: Color,
    containerColor: Color,
) {
    val transition = rememberInfiniteTransition(label = "alarm_emblem")
    val outerScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.42f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_200, easing = TodoMotion.EaseOutQuart),
            repeatMode = RepeatMode.Restart,
        ),
        label = "alarm_ring_scale",
    )
    val outerAlpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_200, easing = TodoMotion.EaseOutQuart),
            repeatMode = RepeatMode.Restart,
        ),
        label = "alarm_ring_alpha",
    )
    val bellAngle by transition.animateFloat(
        initialValue = -10f,
        targetValue = 10f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 280),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "alarm_bell_swing",
    )

    Box(
        modifier = Modifier.size(120.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .scale(outerScale)
                .alpha(outerAlpha)
                .clip(CircleShape)
                .background(accentColor),
        )
        Box(
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.AlarmOn,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier
                    .size(44.dp)
                    .rotate(bellAngle),
            )
        }
    }
}

@Composable
private fun ProductionFullScreenAlarmContent(
    payload: AlarmScreenPayload.ProductionOccurrence,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnooze1h: () -> Unit,
    onSnoozeTonight: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.canvas,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            val minHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = minHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(modifier = Modifier.height(12.dp))

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PulsingAlarmEmblem(
                        accentColor = colors.danger,
                        containerColor = colors.dangerContainer,
                    )
                    Text(
                        text = prodTimeFormatter.format(Instant.ofEpochMilli(payload.firedAt)),
                        style = MaterialTheme.typography.displaySmall.tnumTextStyle(),
                        color = colors.textPrimary,
                    )
                    IosBadgePill(
                        text = "强提醒到点",
                        containerColor = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                    )
                    Text(
                        text = payload.title,
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    if (payload.subtitle.isNotBlank()) {
                        IosBadgePill(
                            text = payload.subtitle,
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }
                    if (payload.notes.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.groupedSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = payload.notes,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textSecondary,
                                textAlign = TextAlign.Center,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }
                    Text(
                        text = "计划 ${prodTimeFormatter.format(Instant.ofEpochMilli(payload.scheduledAt))} · 触发 ${prodTimeFormatter.format(Instant.ofEpochMilli(payload.firedAt))}",
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = colors.textTertiary,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        onClick = onDone,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("完成", style = MaterialTheme.typography.titleMedium)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FilledTonalButton(
                            onClick = onSnooze10m,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.groupedSurface,
                                contentColor = colors.textPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                        ) {
                            Icon(Icons.Rounded.Snooze, contentDescription = null, tint = colors.warning, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("10 分钟后")
                        }
                        FilledTonalButton(
                            onClick = onSnooze1h,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.groupedSurface,
                                contentColor = colors.textPrimary,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                        ) {
                            Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("1 小时后")
                        }
                    }

                    OutlinedButton(
                        onClick = onSnoozeTonight,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(0.5.dp, colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Icon(Icons.Rounded.NightsStay, contentDescription = null, tint = colors.aiAccent, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("推迟至今晚", color = colors.textPrimary)
                    }
                }
            }
        }
    }
}

@Composable
private fun SpikeFullScreenAlarmContent(
    label: String,
    scheduledAt: Long,
    firedAt: Long,
    delayMs: Long,
    wasColdStart: Boolean,
    onDone: () -> Unit,
    onSnooze: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.canvas,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            val minHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = minHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(modifier = Modifier.height(12.dp))

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PulsingAlarmEmblem(
                        accentColor = colors.accent,
                        containerColor = colors.accentContainer,
                    )
                    IosBadgePill(
                        text = "强提醒到点测试",
                        containerColor = colors.accentContainer,
                        contentColor = colors.onAccentContainer,
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val sign = if (delayMs >= 0) "+" else ""
                        IosBadgePill(
                            text = "偏差 ${sign}${delayMs} ms",
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        )
                        IosBadgePill(
                            text = if (wasColdStart) "冷启动" else "热进程",
                            containerColor = colors.inputFill,
                            contentColor = colors.textSecondary,
                        )
                    }
                    Text(
                        text = "计划 ${fullScreenTimeFormatter.format(Instant.ofEpochMilli(scheduledAt))}\n" +
                            "触发 ${fullScreenTimeFormatter.format(Instant.ofEpochMilli(firedAt))}",
                        style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        onClick = onDone,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                    ) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("完成", style = MaterialTheme.typography.titleMedium)
                    }
                    OutlinedButton(
                        onClick = onSnooze,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(0.5.dp, colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                    ) {
                        Icon(Icons.Rounded.Snooze, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("10 分钟后", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}
