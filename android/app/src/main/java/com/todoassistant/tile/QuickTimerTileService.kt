package com.todoassistant.tile

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import com.todoassistant.MainActivity
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncEngine
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.math.ceil

@AndroidEntryPoint
class QuickTimerTileService : TileService() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    lateinit var timerLiveUpdateController: TimerLiveUpdateController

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
                val templates = todoRepository.getTimerTemplatesSnapshot()
                if (templates.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        val openIntent = Intent(this@QuickTimerTileService, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_TIMER)
                        }
                        val pendingIntent = PendingIntent.getActivity(
                            this@QuickTimerTileService,
                            REQUEST_CODE,
                            openIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        startActivityAndCollapse(pendingIntent)
                    }
                    return@launch
                }

                val primaryTemplate = templates.first()
                val minutes = primaryTemplate.timerMinutes ?: 1
                val started = todoRepository.startTimer(primaryTemplate.id)
                if (started != null) {
                    timerLiveUpdateController.syncLiveTimerState()
                    widgetUpdater.updateAllWidgets()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            applicationContext,
                            "已启动计时：${primaryTemplate.title} (${minutes}分钟)",
                            Toast.LENGTH_SHORT,
                        ).show()
                        qsTile?.apply {
                            state = Tile.STATE_ACTIVE
                            subtitle = "${primaryTemplate.title} 剩${minutes}分"
                            updateTile()
                        }
                    }
                    if (syncEngine.isPaired()) {
                        withTimeoutOrNull(4_000L) {
                            syncEngine.syncNow("qs_tile_start_timer")
                        }
                    }
                }
            }.onFailure { err ->
                Log.e(TAG, "QS_TIMER_CLICK_ERROR err=${err.message}", err)
            }
        }
    }

    private fun refreshTileState() {
        appScope.launch {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val activeTimers = todoRepository.getActiveTimersSnapshot()
                val templates = todoRepository.getTimerTemplatesSnapshot()

                val (tileState, tileSubtitle) = when {
                    activeTimers.isNotEmpty() -> {
                        val primary = activeTimers.first()
                        val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
                        val remMs = (dueMs - nowMs).coerceAtLeast(0L)
                        val label = if (remMs > 0L) {
                            val remMin = ceil(remMs / 60_000.0).toLong().coerceAtLeast(1L)
                            "${primary.task.title} 剩${remMin}分"
                        } else {
                            "${primary.task.title} 已到点"
                        }
                        Tile.STATE_ACTIVE to label
                    }

                    templates.isNotEmpty() -> {
                        val first = templates.first()
                        Tile.STATE_INACTIVE to "${first.title} ${first.timerMinutes ?: 1}分"
                    }

                    else -> Tile.STATE_INACTIVE to "添加计时模板"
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

    companion object {
        private const val TAG = "TodoQuickTile"
        private const val REQUEST_CODE = 900_202
    }
}
