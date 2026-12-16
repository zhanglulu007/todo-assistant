package com.todoassistant.sync

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.QuietHoursEngine
import com.todoassistant.platform.ScreenStateTracker
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val syncEngine: SyncEngine,
    private val preferencesRepository: DevicePreferencesRepository,
    private val screenStateTracker: ScreenStateTracker,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!syncEngine.isPaired()) {
            return Result.success()
        }
        val reason = inputData.getString(KEY_REASON) ?: "periodic_work"
        val nowMs = System.currentTimeMillis()
        val isInQuietHours = runCatching {
            val policy = preferencesRepository.getQuietHoursPolicy()
            QuietHoursEngine.isInQuietHours(nowMs, ZoneId.systemDefault().id, policy)
        }.getOrDefault(false)
        val isInteractive = screenStateTracker.isInteractive
        val screenOffDurationMs = screenStateTracker.screenOffDurationMs()

        val skipCause = evaluatePeriodicSkipCause(
            reason = reason,
            isInQuietHours = isInQuietHours,
            isScreenInteractive = isInteractive,
            screenOffDurationMs = screenOffDurationMs,
        )
        if (skipCause != null) {
            Log.i(TAG, "SYNC_WORKER_SKIP reason=$reason cause=$skipCause screenOffMs=$screenOffDurationMs")
            return Result.success()
        }

        Log.i(TAG, "SYNC_WORKER_START reason=$reason")
        when (val outcome = syncEngine.syncNow(reason)) {
            is SyncResult.Success -> {
                Log.i(
                    TAG,
                    "SYNC_WORKER_OK reason=$reason pulled=${outcome.pulledApplied} pushed=${outcome.pushedApplied}",
                )
            }
            SyncResult.NotPaired -> Unit
            is SyncResult.Failure -> {
                Log.w(TAG, "SYNC_WORKER_SKIP_ERROR reason=$reason err=${outcome.message}")
            }
        }
        // Return success even if PC is temporarily offline so WorkManager does not storm retries;
        // periodic 60-min schedule + network/foreground/pre-fire triggers will sync once PC is reachable.
        return Result.success()
    }

    companion object {
        private const val TAG = "TodoSyncWorker"
        const val UNIQUE_PERIODIC_WORK = "todo_assistant_periodic_sync"
        const val UNIQUE_ONETIME_WORK = "todo_assistant_onetime_sync"
        const val KEY_REASON = "sync_reason"
        const val PERIODIC_INTERVAL_MINUTES = 60L
        const val SCREEN_OFF_IDLE_SKIP_MS = 30L * 60_000L

        internal fun evaluatePeriodicSkipCause(
            reason: String,
            isInQuietHours: Boolean,
            isScreenInteractive: Boolean,
            screenOffDurationMs: Long,
        ): String? {
            if (!reason.startsWith("periodic_")) return null
            if (isInQuietHours) return "quiet_hours"
            if (!isScreenInteractive && screenOffDurationMs >= SCREEN_OFF_IDLE_SKIP_MS) {
                return "screen_off_idle"
            }
            return null
        }
    }
}

@Singleton
class SyncWorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val connectedConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    private val unmeteredConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .build()

    /**
     * Schedules the 60-minute periodic background sync using [ExistingPeriodicWorkPolicy.UPDATE]
     * so existing 15-minute installs migrate seamlessly. Defaults to [NetworkType.UNMETERED] (Wi-Fi)
     * unless [allowMetered] is true (user configured a manual/Tailscale endpoint).
     */
    fun schedulePeriodicSync(allowMetered: Boolean = false) {
        runCatching {
            val constraints = if (allowMetered) connectedConstraints else unmeteredConstraints
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                SyncWorker.PERIODIC_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints)
                .setInputData(workDataOf(SyncWorker.KEY_REASON to "periodic_60m"))
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                SyncWorker.UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
            Log.i(TAG, "Scheduled periodic 60-minute WorkManager sync (allowMetered=$allowMetered)")
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule periodic sync: ${err.message}")
        }
    }

    fun cancelPeriodicSync() {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(SyncWorker.UNIQUE_PERIODIC_WORK)
            Log.i(TAG, "Cancelled periodic WorkManager sync")
        }.onFailure { err ->
            Log.w(TAG, "Failed to cancel periodic sync: ${err.message}")
        }
    }

    fun enqueueOneTimeSync(reason: String) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(connectedConstraints)
                .setInputData(workDataOf(SyncWorker.KEY_REASON to reason))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                SyncWorker.UNIQUE_ONETIME_WORK,
                ExistingWorkPolicy.REPLACE,
                request,
            )
            Log.i(TAG, "Enqueued one-time sync worker reason=$reason")
        }.onFailure { err ->
            Log.w(TAG, "Failed to enqueue one-time sync: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoSyncWorker"
    }
}
