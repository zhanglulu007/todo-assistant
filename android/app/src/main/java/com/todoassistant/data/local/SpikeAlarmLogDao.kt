package com.todoassistant.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SpikeAlarmLogDao {

    @Query("SELECT * FROM spike_alarm_log ORDER BY id DESC")
    fun observeAll(): Flow<List<SpikeAlarmLogEntity>>

    @Query("SELECT * FROM spike_alarm_log WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): SpikeAlarmLogEntity?

    @Query("SELECT * FROM spike_alarm_log WHERE status = 'scheduled' ORDER BY scheduled_at ASC")
    suspend fun getPendingScheduled(): List<SpikeAlarmLogEntity>

    @Query("SELECT * FROM spike_alarm_log")
    suspend fun getAll(): List<SpikeAlarmLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: SpikeAlarmLogEntity): Long

    @Query(
        """
        UPDATE spike_alarm_log
        SET fired_at = :firedAt,
            delay_ms = :delayMs,
            status = :status,
            was_cold_start = :wasColdStart,
            process_age_at_fire_ms = :processAgeAtFireMs,
            updated_at = :updatedAt
        WHERE id = :id
        """,
    )
    suspend fun markFired(
        id: Long,
        firedAt: Long,
        delayMs: Long,
        status: String,
        wasColdStart: Boolean,
        processAgeAtFireMs: Long,
        updatedAt: Long,
    ): Int

    @Query("UPDATE spike_alarm_log SET status = :status, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String, updatedAt: Long): Int

    @Query("DELETE FROM spike_alarm_log")
    suspend fun deleteAll()
}
