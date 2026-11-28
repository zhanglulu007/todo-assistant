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
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val syncEngine: SyncEngine,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!syncEngine.isPaired()) {
            return Result.success()
        }
        val reason = inputData.getString(KEY_REASON) ?: "periodic_work"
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
        // periodic 15-min schedule + network/foreground triggers will sync once PC is reachable.
        return Result.success()
    }

    companion object {
        private const val TAG = "TodoSyncWorker"
        const val UNIQUE_PERIODIC_WORK = "todo_assistant_periodic_sync"
        const val UNIQUE_ONETIME_WORK = "todo_assistant_onetime_sync"
        const val KEY_REASON = "sync_reason"
    }
}

@Singleton
class SyncWorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val connectedConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun schedulePeriodicSync() {
        runCatching {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(connectedConstraints)
                .setInputData(workDataOf(SyncWorker.KEY_REASON to "periodic_15m"))
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                SyncWorker.UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
            Log.i(TAG, "Scheduled periodic 15-minute WorkManager sync")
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
