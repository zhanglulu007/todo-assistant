package com.todoassistant.reminder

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
import androidx.compose.material.icons.rounded.Snooze
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.todoassistant.data.ApplicationScope
import com.todoassistant.ui.theme.TodoAssistantTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@AndroidEntryPoint
class FullScreenAlarmActivity : ComponentActivity() {

    @Inject
    lateinit var scheduler: SpikeAlarmScheduler

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private var activeRingtone: Ringtone? = null
    private var vibratorManager: VibratorManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()

        val alarmId = intent.getLongExtra(AlarmConstants.EXTRA_ALARM_ID, -1L)
        val label = intent.getStringExtra(AlarmConstants.EXTRA_LABEL).orEmpty().ifBlank { "强提醒测试" }
        val scheduledAt = intent.getLongExtra(AlarmConstants.EXTRA_SCHEDULED_AT, System.currentTimeMillis())
        val firedAt = intent.getLongExtra(AlarmConstants.EXTRA_FIRED_AT, System.currentTimeMillis())
        val delayMs = intent.getLongExtra(AlarmConstants.EXTRA_DELAY_MS, 0L)
        val wasColdStart = intent.getBooleanExtra(AlarmConstants.EXTRA_WAS_COLD_START, false)

        Log.i(AlarmConstants.LOG_TAG, "FULLSCREEN_SHOWN id=$alarmId label=\"$label\" delayMs=$delayMs coldStart=$wasColdStart")
        startAlertFeedback()

        setContent {
            TodoAssistantTheme {
                FullScreenAlarmContent(
                    label = label,
                    scheduledAt = scheduledAt,
                    firedAt = firedAt,
                    delayMs = delayMs,
                    wasColdStart = wasColdStart,
                    onDone = {
                        stopAlertFeedback()
                        if (alarmId > 0L) {
                            appScope.launch { scheduler.markDone(alarmId) }
                        }
                        finish()
                    },
                    onSnooze = {
                        stopAlertFeedback()
                        if (alarmId > 0L) {
                            appScope.launch { scheduler.snooze(alarmId) }
                        }
                        finish()
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        stopAlertFeedback()
        super.onDestroy()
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

        // Safety auto-silence after 20 seconds so unattended verification tests don't ring forever.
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
}

private val fullScreenTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    .withZone(ZoneId.systemDefault())

@Composable
private fun FullScreenAlarmContent(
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
