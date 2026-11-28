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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlarmOn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.theme.TodoAssistantTheme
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
            TodoAssistantTheme {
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
private fun ProductionFullScreenAlarmContent(
    payload: AlarmScreenPayload.ProductionOccurrence,
    onDone: () -> Unit,
    onSnooze10m: () -> Unit,
    onSnooze1h: () -> Unit,
    onSnoozeTonight: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(12.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AlarmOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(76.dp),
                )
                Text(
                    text = "强提醒到点",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = payload.title,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (payload.subtitle.isNotBlank()) {
                    AssistChip(
                        onClick = {},
                        label = { Text(payload.subtitle) },
                    )
                }
                if (payload.notes.isNotBlank()) {
                    Text(
                        text = payload.notes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "计划 ${prodTimeFormatter.format(Instant.ofEpochMilli(payload.scheduledAt))} · 触发 ${prodTimeFormatter.format(Instant.ofEpochMilli(payload.firedAt))}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = onDone,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text("完成", style = MaterialTheme.typography.titleMedium)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = onSnooze10m,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Snooze,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("10分钟后")
                    }
                    FilledTonalButton(
                        onClick = onSnooze1h,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("1小时后")
                    }
                }

                OutlinedButton(
                    onClick = onSnoozeTonight,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NightsStay,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text("今晚", style = MaterialTheme.typography.titleSmall)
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
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 48.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AlarmOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(72.dp),
                )
                Text(
                    text = "强提醒到点",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val sign = if (delayMs >= 0) "+" else ""
                    AssistChip(
                        onClick = {},
                        label = { Text("偏差 ${sign}${delayMs} ms") },
                    )
                    AssistChip(
                        onClick = {},
                        label = { Text(if (wasColdStart) "冷启动" else "热进程") },
                    )
                }
                Text(
                    text = "计划 ${fullScreenTimeFormatter.format(Instant.ofEpochMilli(scheduledAt))}\n" +
                        "触发 ${fullScreenTimeFormatter.format(Instant.ofEpochMilli(firedAt))}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = onDone,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text("完成", style = MaterialTheme.typography.titleMedium)
                }
                OutlinedButton(
                    onClick = onSnooze,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Snooze,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text("10分钟后", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
