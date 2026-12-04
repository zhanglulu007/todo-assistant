package com.todoassistant.tile

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TimerWidgetSnapshot
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.quickadd.QuickAddActivity
import com.todoassistant.ui.theme.TodoAssistantTheme
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.resolveDarkTheme
import com.todoassistant.ui.theme.tnumTextStyle
import com.todoassistant.widget.TimerWidget
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import javax.inject.Inject
import kotlin.math.abs

/**
 * T-C3 / SP-4 / W2-19: Translucent Compose sheet launched by [QuickTimerTileService]
 * via `startActivityAndCollapse(PendingIntent)` so active timer actions (`+10/+5`, `完成`, `取消计时`)
 * and idle template/quick-duration launch work reliably on HyperOS 4.0 (where `AlertDialog.setItems`
 * + `setMessage` swallows action lists).
 */
@AndroidEntryPoint
class TilePanelActivity : ComponentActivity() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

    @Inject
    lateinit var timerNotifier: TimerNotifier

    @Inject
    lateinit var dailyMaintenanceScheduler: DailyMaintenanceScheduler

    @Inject
    lateinit var widgetUpdater: WidgetUpdater

    @Inject
    lateinit var syncEngine: SyncEngine

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    private val initialShowPickerState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        initialShowPickerState.value = intent?.getBooleanExtra(EXTRA_SHOW_PICKER, false) == true

        setContent {
            val themeMode by preferencesRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = preferencesRepository.cachedThemeMode,
            )
            val snapshot by todoRepository.observeTimerWidgetSnapshot().collectAsStateWithLifecycle(
                initialValue = null,
            )

            TodoAssistantTheme(
                darkTheme = resolveDarkTheme(themeMode),
                lightStatusBarIcons = true,
            ) {
                if (snapshot != null) {
                    TilePanelOverlay(
                        snapshot = snapshot!!,
                        initialShowPicker = initialShowPickerState.value,
                        onDismiss = ::finishCleanly,
                        onExtend = { occId, mins ->
                            runTimerAction("已延长 $mins 分钟") {
                                todoRepository.extendMinutes(occId, mins)
                            }
                        },
                        onComplete = { occId ->
                            runTimerAction("已完成计时") {
                                todoRepository.markDone(occId)
                            }
                        },
                        onCancelTimer = { occId ->
                            runTimerAction("已取消计时") {
                                todoRepository.markSkipped(occId)
                            }
                        },
                        onStartTemplate = { task ->
                            runTimerAction("已开始：${task.title}") {
                                todoRepository.startTimer(task.id, allowDuplicate = false)
                            }
                        },
                        onStartQuickMinutes = { mins ->
                            runTimerAction("已开始 ${mins} 分钟倒计时") {
                                todoRepository.startAdhocTimer(
                                    title = "${mins} 分钟倒计时",
                                    minutes = mins,
                                    ackMode = preferencesRepository.cachedTimerDefaultAckMode,
                                )
                            }
                        },
                        onOpenCustom = {
                            val intent = Intent(this, QuickAddActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                putExtra(QuickAddActivity.EXTRA_INITIAL_MODE, QuickAddActivity.MODE_TIMER)
                            }
                            runCatching { startActivity(intent) }
                            finishCleanly()
                        },
                        onOpenTimerTab = {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("todoassistant://tab/timer"),
                                this,
                                MainActivity::class.java,
                            ).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            }
                            runCatching { startActivity(intent) }
                            finishCleanly()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        initialShowPickerState.value = intent.getBooleanExtra(EXTRA_SHOW_PICKER, false)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            finishCleanly()
        }
    }

    private fun finishCleanly() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }

    private fun runTimerAction(toastMsg: String, block: suspend () -> Any?) {
        appScope.launch {
            runCatching {
                block()
                timerNotifier.sync()
                dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
                widgetUpdater.updateAllWidgets()
                runCatching {
                    TileService.requestListeningState(
                        applicationContext,
                        ComponentName(applicationContext, QuickTimerTileService::class.java),
                    )
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                }
                if (syncEngine.isPaired()) {
                    withTimeoutOrNull(4_000L) {
                        syncEngine.syncNow("qs_tile_panel")
                    }
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, "操作失败，请打开应用查看", Toast.LENGTH_SHORT).show()
                }
            }
        }
        finishCleanly()
    }

    companion object {
        const val EXTRA_SHOW_PICKER = "extra_show_picker"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TilePanelOverlay(
    snapshot: TimerWidgetSnapshot,
    initialShowPicker: Boolean,
    onDismiss: () -> Unit,
    onExtend: (String, Int) -> Unit,
    onComplete: (String) -> Unit,
    onCancelTimer: (String) -> Unit,
    onStartTemplate: (Task) -> Unit,
    onStartQuickMinutes: (Int) -> Unit,
    onOpenCustom: () -> Unit,
    onOpenTimerTab: () -> Unit,
) {
    val colors = TodoTheme.colors
    var showPicker by remember(initialShowPicker, snapshot.activeTimers.isEmpty()) {
        mutableStateOf(initialShowPicker || snapshot.activeTimers.isEmpty())
    }
    var selectedOccId by remember { mutableStateOf<String?>(null) }
    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val activeTimers = snapshot.activeTimers
    val activeItem: OccurrenceWithTask? = activeTimers.firstOrNull { it.occurrence.id == selectedOccId }
        ?: activeTimers.firstOrNull()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.45f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            color = colors.canvas,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 12.dp)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (!showPicker && activeItem != null) "计时控制" else "一键计时",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeTimers.isNotEmpty()) {
                        TextButton(onClick = { showPicker = !showPicker }) {
                            Text(if (showPicker) "返回计时中" else "＋ 再开一个")
                        }
                    }
                    IconButton(onClick = onOpenTimerTab) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = "打开计时页", tint = colors.accent)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = colors.textSecondary)
                    }
                }

                if (!showPicker && activeItem != null) {
                    // Multi-timer switcher when >= 2 timers are running
                    if (activeTimers.size > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            activeTimers.forEach { item ->
                                val selected = item.occurrence.id == activeItem.occurrence.id
                                val emoji = TimerEmojiGuesser.guess(
                                    item.task.title,
                                    snapshot.templateMeta[item.task.id]?.emoji,
                                )
                                Surface(
                                    onClick = { selectedOccId = item.occurrence.id },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) colors.accentContainer else colors.groupedSurface,
                                    border = BorderStroke(1.dp, if (selected) colors.accent else colors.hairline),
                                ) {
                                    Text(
                                        text = "$emoji ${item.task.title}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) colors.accent else colors.textPrimary,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }

                    val dueMs = activeItem.occurrence.snoozeUntilMs ?: activeItem.occurrence.scheduledAtMs ?: nowMs
                    val isOvertime = dueMs <= nowMs
                    val diffMs = abs(dueMs - nowMs)
                    val emoji = TimerEmojiGuesser.guess(
                        activeItem.task.title,
                        snapshot.templateMeta[activeItem.task.id]?.emoji,
                    )
                    val endTimeStr = TodoFormatting.formatEpochTime(dueMs, ZoneId.systemDefault())

                    val startedAtMs = snapshot.timerStartedAtMap[activeItem.occurrence.id]
                    val nominalTotalMs = ((activeItem.task.timerMinutes ?: 1).coerceAtLeast(1) * 60_000L)
                    val spanMs = if (startedAtMs != null && dueMs > startedAtMs) {
                        (dueMs - startedAtMs).coerceAtLeast(nominalTotalMs)
                    } else {
                        nominalTotalMs
                    }
                    val progress = if (isOvertime) {
                        1f
                    } else {
                        (1f - ((dueMs - nowMs).coerceAtLeast(0L).toFloat() / spanMs.toFloat())).coerceIn(0.02f, 1f)
                    }

                    Surface(
                        color = if (isOvertime) colors.dangerContainer else colors.groupedSurface,
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(
                            1.dp,
                            if (isOvertime) colors.danger.copy(alpha = 0.4f) else colors.hairline,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "$emoji ${activeItem.task.title}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                            )
                            Text(
                                text = if (isOvertime) {
                                    "已超时 ${TodoFormatting.formatCountdown(diffMs)}"
                                } else {
                                    TodoFormatting.formatCountdown(diffMs)
                                },
                                style = MaterialTheme.typography.displaySmall.tnumTextStyle(),
                                fontWeight = FontWeight.Bold,
                                color = if (isOvertime) colors.danger else colors.warning,
                            )
                            LinearProgressIndicator(
                                progress = { progress },
                                color = if (isOvertime) colors.danger else colors.warning,
                                trackColor = colors.inputFill,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp),
                            )
                            Text(
                                text = if (isOvertime) "已到点 · 请确认完成或继续延时" else "将于 $endTimeStr 结束",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isOvertime) {
                            FilledTonalButton(
                                onClick = { onExtend(activeItem.occurrence.id, 5) },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Text("+5 分钟", fontWeight = FontWeight.SemiBold)
                            }
                            FilledTonalButton(
                                onClick = { onExtend(activeItem.occurrence.id, 10) },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Text("+10 分钟", fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            FilledTonalButton(
                                onClick = { onExtend(activeItem.occurrence.id, 10) },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                            ) {
                                Text("+10 分钟", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Button(
                            onClick = { onComplete(activeItem.occurrence.id) },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isOvertime) colors.danger else colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            modifier = Modifier
                                .weight(1.1f)
                                .height(48.dp),
                        ) {
                            Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("完成", fontWeight = FontWeight.Bold)
                        }
                    }

                    if (!isOvertime) {
                        OutlinedButton(
                            onClick = { onCancelTimer(activeItem.occurrence.id) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("取消本次计时", color = colors.textSecondary)
                        }
                    }
                } else {
                    // Idle / Start New Timer picker
                    val templates = snapshot.templates.sortedWith(
                        compareByDescending<Task> { snapshot.templateMeta[it.id]?.lastUsedAtMs ?: 0L }
                            .thenBy { snapshot.templateMeta[it.id]?.sortOrder ?: Int.MAX_VALUE }
                            .thenBy { it.title },
                    ).take(6)

                    if (templates.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            maxItemsInEachRow = 2,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            templates.forEach { tpl ->
                                val emoji = TimerEmojiGuesser.guess(
                                    tpl.title,
                                    snapshot.templateMeta[tpl.id]?.emoji,
                                )
                                Surface(
                                    onClick = { onStartTemplate(tpl) },
                                    shape = RoundedCornerShape(14.dp),
                                    color = colors.groupedSurface,
                                    border = BorderStroke(1.dp, colors.hairline),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(emoji, style = MaterialTheme.typography.titleMedium)
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = tpl.title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = TimerWidget.formatDurationLabel(tpl.timerMinutes),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.accent,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Quick 5 / 15 / 25 + Custom row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(5, 15, 25).forEach { mins ->
                            FilledTonalButton(
                                onClick = { onStartQuickMinutes(mins) },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(vertical = 10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("${mins}分", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Button(
                            onClick = onOpenCustom,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(vertical = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            modifier = Modifier.weight(1.2f),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(2.dp))
                            Text("自定义", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
            }
        }
    }
}
