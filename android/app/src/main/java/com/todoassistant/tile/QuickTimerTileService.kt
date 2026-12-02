package com.todoassistant.tile

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.reminder.DailyMaintenanceScheduler
import com.todoassistant.reminder.notify.TimerNotifier
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import javax.inject.Inject

/**
 * v1.1 Quick Settings Tile for One-Tap Timer (`01-系统集成界面设计.md` §9).
 * - Idle: starts user-configured default template (or most recently used), displays absolute subtitle.
 * - Running / Overtime: does NOT spawn a duplicate timer; opens a native control dialog via `showDialog`
 *   offering `+10 分钟 / 完成 / 取消 / 打开` (or `完成 / +5 分钟 / 打开` when overtime).
 * - Subtitle shows absolute end time `"至 HH:mm"` so no per-minute wakeups are needed.
 */
@AndroidEntryPoint
class QuickTimerTileService : TileService() {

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

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        appScope.launch {
            runCatching {
                val activeTimers = todoRepository.getActiveTimersSnapshot()
                if (activeTimers.isNotEmpty()) {
                    val primary = activeTimers.first()
                    withContext(Dispatchers.Main) {
                        showActiveTimerControlDialog(primary, extraCount = activeTimers.size - 1)
                    }
                    return@launch
                }

                val defaultTemplate = resolveDefaultTemplate()
                if (defaultTemplate == null) {
                    withContext(Dispatchers.Main) {
                        openTimerTab()
                    }
                    return@launch
                }

                val minutes = defaultTemplate.timerMinutes ?: 1
                val started = todoRepository.startTimer(defaultTemplate.id, allowDuplicate = false)
                if (started != null) {
                    timerNotifier.sync()
                    dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
                    widgetUpdater.updateAllWidgets()
                    val dueMs = started.snoozeUntilMs ?: started.scheduledAtMs ?: (System.currentTimeMillis() + minutes * 60_000L)
                    val endText = TodoFormatting.formatEpochTime(dueMs, ZoneId.systemDefault())
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            applicationContext,
                            "已开始：${defaultTemplate.title} ${minutes} 分钟",
                            Toast.LENGTH_SHORT,
                        ).show()
                        qsTile?.apply {
                            state = Tile.STATE_ACTIVE
                            subtitle = "${defaultTemplate.title} · 至 $endText"
                            updateTile()
                        }
                    }
                    syncSilently("qs_tile_start_timer")
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(applicationContext, "启动失败，请打开应用查看", Toast.LENGTH_SHORT).show()
                    }
                }
            }.onFailure { err ->
                Log.e(TAG, "QS_TIMER_CLICK_ERROR err=${err.message}", err)
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, "启动失败，请打开应用查看", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showActiveTimerControlDialog(primary: OccurrenceWithTask, extraCount: Int) {
        val nowMs = System.currentTimeMillis()
        val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
        val isOvertime = dueMs <= nowMs
        val diffMs = kotlin.math.abs(dueMs - nowMs)
        val statusLine = if (isOvertime) {
            "已到点（超时 ${TodoFormatting.formatCountdown(diffMs)}）"
        } else {
            val endTime = TodoFormatting.formatEpochTime(dueMs, ZoneId.systemDefault())
            "剩余 ${TodoFormatting.formatCountdown(diffMs)}（至 $endTime）"
        }
        val extraHint = if (extraCount > 0) "\n另有 $extraCount 个计时正在运行" else ""

        val items = if (isOvertime) {
            arrayOf("完成", "+5 分钟", "打开计时页")
        } else {
            arrayOf("+10 分钟", "完成", "取消计时", "打开计时页")
        }

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(primary.task.title)
            .setItems(items) { d, which ->
                d.dismiss()
                if (isOvertime) {
                    when (which) {
                        0 -> performActionAndRefresh("完成") { todoRepository.markDone(primary.occurrence.id) }
                        1 -> performActionAndRefresh("已延长 5 分钟") { todoRepository.snoozeMinutes(primary.occurrence.id, 5) }
                        2 -> openTimerTab()
                    }
                } else {
                    when (which) {
                        0 -> performActionAndRefresh("已延长 10 分钟") { todoRepository.extendMinutes(primary.occurrence.id, 10) }
                        1 -> performActionAndRefresh("已完成") { todoRepository.markDone(primary.occurrence.id) }
                        2 -> performActionAndRefresh("已取消计时") { todoRepository.markSkipped(primary.occurrence.id) }
                        3 -> openTimerTab()
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .create()
        dialog.setMessage(statusLine + extraHint)

        runCatching {
            showDialog(dialog)
        }.onFailure { err ->
            Log.w(TAG, "QS_TIMER_SHOW_DIALOG_FALLBACK err=${err.message}")
            openTimerTab()
        }
    }

    private fun performActionAndRefresh(toastMsg: String, block: suspend () -> Any?) {
        appScope.launch {
            runCatching {
                block()
                timerNotifier.sync()
                dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
                widgetUpdater.updateAllWidgets()
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                }
                refreshTileState()
                syncSilently("qs_tile_action")
            }.onFailure { err ->
                Log.e(TAG, "QS_TIMER_DIALOG_ACTION_ERROR err=${err.message}", err)
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, "操作失败，请打开应用查看", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun openTimerTab() {
        val openIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://tab/timer"),
            this,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        startActivityAndCollapse(pendingIntent)
    }

    private suspend fun resolveDefaultTemplate(): Task? {
        val snap = todoRepository.observeTimerWidgetSnapshot().first()
        if (snap.templates.isEmpty()) return null
        val configuredId = preferencesRepository.tileDefaultTimerTemplateIdFlow.first()
        if (!configuredId.isNullOrBlank()) {
            snap.templates.firstOrNull { it.id == configuredId }?.let { return it }
        }
        return snap.templates.sortedWith(
            compareByDescending<Task> { snap.templateMeta[it.id]?.lastUsedAtMs ?: 0L }
                .thenBy { snap.templateMeta[it.id]?.sortOrder ?: Int.MAX_VALUE }
                .thenBy { it.title },
        ).firstOrNull()
    }

    private fun refreshTileState() {
        appScope.launch {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val zone = ZoneId.systemDefault()
                val activeTimers = todoRepository.getActiveTimersSnapshot()

                val (tileState, tileSubtitle) = if (activeTimers.isNotEmpty()) {
                    val primary = activeTimers.first()
                    val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
                    val label = if (dueMs > nowMs) {
                        "${primary.task.title} · 至 ${TodoFormatting.formatEpochTime(dueMs, zone)}"
                    } else {
                        "${primary.task.title} · 已到点"
                    }
                    Tile.STATE_ACTIVE to label
                } else {
                    val defaultTemplate = resolveDefaultTemplate()
                    if (defaultTemplate != null) {
                        Tile.STATE_INACTIVE to "${defaultTemplate.title} · ${defaultTemplate.timerMinutes ?: 1}分"
                    } else {
                        Tile.STATE_INACTIVE to "添加计时模板"
                    }
                }

                withContext(Dispatchers.Main) {
                    qsTile?.apply {
                        state = tileState
                        subtitle = tileSubtitle
                        updateTile()
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "QS_TIMER_REFRESH_ERROR err=${err.message}")
            }
        }
    }

    private suspend fun syncSilently(reason: String) {
        if (syncEngine.isPaired()) {
            withTimeoutOrNull(4_000L) {
                syncEngine.syncNow(reason)
            }
        }
    }

    companion object {
        private const val TAG = "TodoQuickTile"
        private const val REQUEST_CODE = 900_202
    }
}
