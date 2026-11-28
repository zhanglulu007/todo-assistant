package com.todoassistant.platform

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

data class ColdStartEvaluation(
    val isColdStart: Boolean,
    val processAgeMs: Long,
    val processStartEpochMs: Long,
)

/**
 * Tracks when the current Android OS process started so BroadcastReceivers can determine
 * whether the alarm woke a freshly cold-started process vs. an already warm process.
 */
object ProcessStartTracker {
    @Volatile
    var processStartElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()
        private set

    @Volatile
    var processStartEpochMs: Long = System.currentTimeMillis()
        private set

    private val scheduledAlarmIdsInThisProcess = ConcurrentHashMap.newKeySet<Long>()

    private const val COLD_START_WINDOW_MS = 5_000L

    fun markApplicationCreated() {
        processStartElapsedRealtimeMs = SystemClock.elapsedRealtime()
        processStartEpochMs = System.currentTimeMillis()
    }

    fun recordScheduledInThisProcess(alarmId: Long) {
        if (alarmId > 0L) {
            scheduledAlarmIdsInThisProcess.add(alarmId)
        }
    }

    fun currentProcessAgeMs(): Long =
        (SystemClock.elapsedRealtime() - processStartElapsedRealtimeMs).coerceAtLeast(0L)

    fun evaluateColdStart(alarmId: Long, createdAtEpochMs: Long?): ColdStartEvaluation {
        val processAgeMs = currentProcessAgeMs()
        val scheduledInSameProcess = alarmId > 0L && scheduledAlarmIdsInThisProcess.contains(alarmId)
        val startedAfterSchedule = createdAtEpochMs != null && processStartEpochMs > createdAtEpochMs
        val isColdStart = !scheduledInSameProcess && (processAgeMs <= COLD_START_WINDOW_MS || startedAfterSchedule)
        return ColdStartEvaluation(
            isColdStart = isColdStart,
            processAgeMs = processAgeMs,
            processStartEpochMs = processStartEpochMs,
        )
    }
}
