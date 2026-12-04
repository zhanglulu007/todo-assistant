package com.todoassistant.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import com.todoassistant.R
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.Task
import com.todoassistant.platform.LockscreenPrivacy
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
 * v1.2 Quick Settings Tile for One-Tap Timer (`T-C3` / SP-4 / W2-05 / W2-19):
 * - Replaces broken `showDialog(AlertDialog)` with translucent [TilePanelActivity] launched via
 *   `startActivityAndCollapse(PendingIntent)` (wrapped in `unlockAndRun` when device is locked).
 * - Dynamically switches between active (`ic_tile_quick_timer_active`) and idle (`ic_tile_quick_timer`) icons.
 * - Redacts subtitle via [LockscreenPrivacy.redactTileSubtitle] when locked (D17).
 * - When idle with an explicit configured default template, starts it one-tap; otherwise opens [TilePanelActivity].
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
        val action = {
            appScope.launch {
                runCatching {
                    val activeTimers = todoRepository.getActiveTimersSnapshot()
                    if (activeTimers.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            launchTilePanel(showPicker = false)
                        }
                        return@launch
                    }

                    val explicitDefaultId = preferencesRepository.tileDefaultTimerTemplateIdFlow.first()
                    if (!explicitDefaultId.isNullOrBlank()) {
                        val snap = todoRepository.observeTimerWidgetSnapshot().first()
                        val explicitTemplate = snap.templates.firstOrNull { it.id == explicitDefaultId }
                        if (explicitTemplate != null) {
                            startTemplateOneTap(explicitTemplate)
                            return@launch
                        }
                    }

                    // Otherwise open translucent TilePanelActivity with templates + 5/15/25 quick chips
                    withContext(Dispatchers.Main) {
                        launchTilePanel(showPicker = true)
                    }
                }.onFailure { err ->
                    Log.e(TAG, "QS_TIMER_CLICK_ERROR err=${err.message}", err)
                    withContext(Dispatchers.Main) {
                        runCatching { launchTilePanel(showPicker = true) }
                    }
                }
            }
        }

        if (isLocked) {
            unlockAndRun { action() }
        } else {
            action()
        }
    }

    private suspend fun startTemplateOneTap(template: Task) {
        val minutes = template.timerMinutes?.takeIf { it > 0 }
        if (minutes == null) {
            withContext(Dispatchers.Main) {
                launchTilePanel(showPicker = true)
            }
            return
        }
        val started = todoRepository.startTimer(template.id, allowDuplicate = false)
        if (started != null) {
            timerNotifier.sync()
            dailyMaintenanceScheduler.scheduleNextWidgetBoundary()
            widgetUpdater.updateAllWidgets()
            val dueMs = started.snoozeUntilMs ?: started.scheduledAtMs ?: (System.currentTimeMillis() + minutes * 60_000L)
            val endText = TodoFormatting.formatEpochTime(dueMs, ZoneId.systemDefault())
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    applicationContext,
                    "已开始：${template.title} $minutes 分钟",
                    Toast.LENGTH_SHORT,
                ).show()
                qsTile?.apply {
                    state = Tile.STATE_ACTIVE
                    icon = Icon.createWithResource(applicationContext, R.drawable.ic_tile_quick_timer_active)
                    subtitle = "${template.title} · 至 $endText"
                    updateTile()
                }
            }
            syncSilently("qs_tile_start_timer")
        } else {
            withContext(Dispatchers.Main) {
                launchTilePanel(showPicker = true)
            }
        }
    }

    private fun launchTilePanel(showPicker: Boolean) {
        val panelIntent = Intent(this, TilePanelActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(TilePanelActivity.EXTRA_SHOW_PICKER, showPicker)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE,
            panelIntent,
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
                val privacyMode = preferencesRepository.cachedLockscreenPrivacyMode
                val locked = isLocked

                val (tileState, iconRes, rawSubtitle) = if (activeTimers.isNotEmpty()) {
                    val primary = activeTimers.first()
                    val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
                    val label = if (dueMs > nowMs) {
                        "${primary.task.title} · 至 ${TodoFormatting.formatEpochTime(dueMs, zone)}"
                    } else {
                        "${primary.task.title} · 已到点"
                    }
                    Triple(Tile.STATE_ACTIVE, R.drawable.ic_tile_quick_timer_active, label)
                } else {
                    val defaultTemplate = resolveDefaultTemplate()
                    if (defaultTemplate != null) {
                        val minsText = defaultTemplate.timerMinutes?.let { "${it}分" } ?: "未设置"
                        Triple(Tile.STATE_INACTIVE, R.drawable.ic_tile_quick_timer, "${defaultTemplate.title} · $minsText")
                    } else {
                        Triple(Tile.STATE_INACTIVE, R.drawable.ic_tile_quick_timer, "一键开始倒计时")
                    }
                }

                val redactedSub = if (activeTimers.isNotEmpty()) {
                    val primary = activeTimers.first()
                    val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
                    if (dueMs > nowMs) {
                        val ceilMins = ((dueMs - nowMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                        "剩 ${ceilMins} 分"
                    } else {
                        "计时已到点"
                    }
                } else {
                    "一键开始倒计时"
                }

                val safeSubtitle = LockscreenPrivacy.redactTileSubtitle(
                    privacyMode = privacyMode,
                    isLocked = locked,
                    fullSubtitle = rawSubtitle,
                    redactedSubtitle = redactedSub,
                )

                withContext(Dispatchers.Main) {
                    qsTile?.apply {
                        state = tileState
                        icon = Icon.createWithResource(applicationContext, iconRes)
                        subtitle = safeSubtitle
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
