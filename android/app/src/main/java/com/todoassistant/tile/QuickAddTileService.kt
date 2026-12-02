package com.todoassistant.tile

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import javax.inject.Inject

/**
 * v1.1 Quick Settings Tile for Quick Add (`01-系统集成界面设计.md` §9).
 * - Always `STATE_INACTIVE`; subtitle shows today's pending count ("今日 N 项待办").
 * - Uses `unlockAndRun` when invoked on the lockscreen before launching [QuickAddActivity].
 */
@AndroidEntryPoint
class QuickAddTileService : TileService() {

    @Inject
    lateinit var todoRepository: TodoRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            if (subtitle.isNullOrBlank()) {
                subtitle = "快速记录"
            }
            updateTile()
        }
        appScope.launch {
            runCatching {
                val snap = todoRepository.getTodayWidgetSnapshot(
                    nowMs = System.currentTimeMillis(),
                    zoneId = ZoneId.systemDefault(),
                )
                val count = snap.overdueCount + snap.todayPendingCount
                val label = if (count > 0) "今日 $count 项待办" else "快速记录"
                withContext(Dispatchers.Main) {
                    qsTile?.apply {
                        state = Tile.STATE_INACTIVE
                        subtitle = label
                        updateTile()
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "QS_ADD_REFRESH_ERROR err=${err.message}")
            }
        }
    }

    override fun onClick() {
        super.onClick()
        val launch = {
            val intent = Intent(this, QuickAddActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        }
        if (isLocked) {
            unlockAndRun(launch)
        } else {
            launch()
        }
    }

    companion object {
        private const val TAG = "TodoQuickTile"
        private const val REQUEST_CODE = 900_201
    }
}
