package com.todoassistant.tile

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.AttentionCounter
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.LockscreenPrivacy
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * v1.2 Quick Settings Tile for Quick Add (`T-C3` / W2-05 / W2-13 / D17):
 * - Always `STATE_INACTIVE`; subtitle powered by unified [AttentionCounter].
 * - Redacts subtitle when locked according to 3-tier [LockscreenPrivacy].
 * - Uses `unlockAndRun` when invoked on the lockscreen before launching [QuickAddActivity].
 */
@AndroidEntryPoint
class QuickAddTileService : TileService() {

    @Inject
    lateinit var attentionCounter: AttentionCounter

    @Inject
    lateinit var preferencesRepository: DevicePreferencesRepository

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
                val counts = attentionCounter.countNow()
                val rawLabel = when {
                    counts.needsAttention > 0 -> "待处理 ${counts.needsAttention} · 今日 ${counts.todayActionableTotal}"
                    counts.todayActionableTotal > 0 -> "今日 ${counts.todayActionableTotal} 项待办"
                    else -> "快速记录"
                }
                val safeSubtitle = LockscreenPrivacy.redactTileSubtitle(
                    privacyMode = preferencesRepository.cachedLockscreenPrivacyMode,
                    isLocked = isLocked,
                    fullSubtitle = rawLabel,
                    redactedSubtitle = "快速记录",
                )
                withContext(Dispatchers.Main) {
                    qsTile?.apply {
                        state = Tile.STATE_INACTIVE
                        subtitle = safeSubtitle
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
