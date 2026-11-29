package com.todoassistant.ui.quickadd

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddTask
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.QuickAddTextParser
import com.todoassistant.domain.TriggerType
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject

private enum class QuickTimePreset(val label: String) {
    IN_10_MIN("10分钟后"),
    IN_1_HOUR("1小时后"),
    TONIGHT_20("今晚20:00"),
    TOMORROW_09("明天09:00"),
    INBOX("收件箱"),
}

@AndroidEntryPoint
class QuickAddActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var calendarSyncManager: CalendarSyncManager

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val parsedInputState = mutableStateOf(QuickAddTextParser.parse(null, null))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        parsedInputState.value = extractInitialText(intent)

        setContent {
            TodoAssistantTheme {
                var defaultSettings by remember { mutableStateOf(DefaultReminderSettings()) }
                var settingsLoaded by remember { mutableStateOf(false) }
                val parsed = parsedInputState.value

                LaunchedEffect(Unit) {
                    defaultSettings = preferencesRepository.getDefaultReminderSettings()
                    settingsLoaded = true
                }

                QuickAddSheetContent(
                    initialTitle = parsed.title,
                    initialNotes = parsed.notes,
                    defaultAckMode = defaultSettings.defaultAckMode,
                    settingsLoaded = settingsLoaded,
                    onDismiss = { finish() },
                    onSave = { title, notes, preset, ackMode ->
                        saveTaskAndFinish(
                            title = title,
                            notes = notes,
                            preset = preset,
                            ackMode = ackMode,
                            defaults = defaultSettings,
                        )
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parsedInputState.value = extractInitialText(intent)
    }

    private fun extractInitialText(intent: Intent?): com.todoassistant.domain.ParsedQuickAddText {
        if (intent == null) return QuickAddTextParser.parse(null, null)
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                QuickAddTextParser.parse(rawText = text, subject = subject)
            }

            Intent.ACTION_PROCESS_TEXT -> {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                QuickAddTextParser.parse(rawText = selected, subject = null)
            }

            else -> {
                val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
                QuickAddTextParser.parse(rawText = extraText, subject = null)
            }
        }
    }

    private fun saveTaskAndFinish(
        title: String,
        notes: String,
        preset: QuickTimePreset,
        ackMode: AckMode,
        defaults: DefaultReminderSettings,
    ) {
        val trimmedTitle = title.trim()
        if (trimmedTitle.isEmpty()) return

        val nowMs = System.currentTimeMillis()
        val zoneId = ZoneId.systemDefault()
        val (triggerType, dueAtMs) = resolvePreset(preset, nowMs, zoneId)

        val draft = TaskDraft(
            title = trimmedTitle,
            notes = notes.trim(),
            triggerType = triggerType,
            dueAtMs = dueAtMs,
            timezone = zoneId.id,
            ackMode = ackMode,
            nagPolicy = defaults.toNagPolicy(),
            calendarMode = defaults.defaultCalendarMode,
        )

        appScope.launch {
            runCatching {
                todoRepository.createTask(draft, nowMs)
                widgetUpdater.updateAllWidgets()
                calendarSyncManager.syncAllToCalendar(nowMs)
                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        syncEngine.syncNow("quick_add")
                    }
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        applicationContext,
                        "已添加待办：$trimmedTitle",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        applicationContext,
                        "保存失败：${err.message ?: "未知错误"}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        finish()
    }

    private fun resolvePreset(
        preset: QuickTimePreset,
        nowMs: Long,
        zoneId: ZoneId,
    ): Pair<TriggerType, Long?> {
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        return when (preset) {
            QuickTimePreset.IN_10_MIN -> TriggerType.ONCE to (nowMs + 10L * 60_000L)
            QuickTimePreset.IN_1_HOUR -> TriggerType.ONCE to (nowMs + 60L * 60_000L)
            QuickTimePreset.TONIGHT_20 -> {
                val tonight = ZonedDateTime.of(today, LocalTime.of(20, 0), zoneId)
                val target = if (nowZdt.isBefore(tonight)) {
                    tonight
                } else {
                    ZonedDateTime.of(today.plusDays(1), LocalTime.of(20, 0), zoneId)
                }
                TriggerType.ONCE to target.toInstant().toEpochMilli()
            }

            QuickTimePreset.TOMORROW_09 -> {
                val target = ZonedDateTime.of(today.plusDays(1), LocalTime.of(9, 0), zoneId)
                TriggerType.ONCE to target.toInstant().toEpochMilli()
            }

            QuickTimePreset.INBOX -> TriggerType.INBOX to null
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickAddSheetContent(
    initialTitle: String,
    initialNotes: String,
    defaultAckMode: AckMode,
    settingsLoaded: Boolean,
    onDismiss: () -> Unit,
    onSave: (title: String, notes: String, preset: QuickTimePreset, ackMode: AckMode) -> Unit,
) {
    var title by remember { mutableStateOf(initialTitle) }
    var notes by remember { mutableStateOf(initialNotes) }
    var selectedPreset by remember { mutableStateOf(QuickTimePreset.IN_1_HOUR) }
    var selectedAckMode by remember { mutableStateOf(defaultAckMode) }
    var ackModeInitialized by remember { mutableStateOf(false) }

    LaunchedEffect(initialTitle, initialNotes) {
        title = initialTitle
        notes = initialNotes
    }

    LaunchedEffect(settingsLoaded, defaultAckMode) {
        if (settingsLoaded && !ackModeInitialized) {
            selectedAckMode = defaultAckMode
            ackModeInitialized = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.42f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AddTask,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "快速添加待办",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                        )
                    }
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("待办标题") },
                    placeholder = { Text("输入需要提醒的事情…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("备注 / 分享原文（可选）") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "提醒时间",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        QuickTimePreset.entries.forEach { preset ->
                            FilterChip(
                                selected = selectedPreset == preset,
                                onClick = { selectedPreset = preset },
                                label = { Text(preset.label) },
                            )
                        }
                    }
                }

                if (selectedPreset != QuickTimePreset.INBOX) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "提醒强度",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            AckMode.entries.forEachIndexed { idx, mode ->
                                SegmentedButton(
                                    selected = selectedAckMode == mode,
                                    onClick = { selectedAckMode = mode },
                                    shape = SegmentedButtonDefaults.itemShape(idx, AckMode.entries.size),
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }
                    }
                }

                Button(
                    onClick = { onSave(title, notes, selectedPreset, selectedAckMode) },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("保存")
                }
            }
        }
    }
}
