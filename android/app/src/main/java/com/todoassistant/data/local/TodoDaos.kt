package com.todoassistant.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MetaDao {
    @Query("SELECT value FROM meta WHERE `key` = :key LIMIT 1")
    suspend fun getValue(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MetaEntity)
}

@Dao
interface TaskDao {
    @Query("SELECT * FROM tasks WHERE deleted = 0 ORDER BY archived ASC, updated_at_ms DESC")
    fun observeAllActive(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE deleted = 0 AND archived = 0 AND trigger_type = 'timer' ORDER BY created_at_ms ASC")
    fun observeTimerTemplates(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE deleted = 0 AND archived = 0 AND trigger_type = 'timer' ORDER BY created_at_ms ASC")
    suspend fun getTimerTemplates(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE deleted = 0 AND archived = 0")
    suspend fun getAllActiveUnarchived(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TaskEntity?

    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<TaskEntity?>

    @Query("SELECT * FROM tasks WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<TaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TaskEntity)

    @Query("SELECT MAX(hlc) FROM tasks WHERE hlc != ''")
    suspend fun getMaxHlc(): String?

    @Query("SELECT * FROM tasks ORDER BY id ASC")
    suspend fun getAllIncludingDeleted(): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE local_seq > :sinceSeq ORDER BY local_seq ASC")
    suspend fun getChangedSince(sinceSeq: Long): List<TaskEntity>
}

@Dao
interface OccurrenceDao {
    @Query("SELECT * FROM occurrences WHERE deleted = 0 ORDER BY CASE WHEN scheduled_at_ms IS NULL THEN 1 ELSE 0 END, scheduled_at_ms ASC")
    fun observeAllNonDeleted(): Flow<List<OccurrenceEntity>>

    @Query(
        """
        SELECT * FROM occurrences
        WHERE deleted = 0
          AND (
            state IN ('pending', 'fired', 'snoozed', 'missed')
            OR scheduled_at_ms IS NULL
            OR (scheduled_at_ms BETWEEN :windowStartMs AND :windowEndMs)
            OR (completed_at_ms BETWEEN :windowStartMs AND :windowEndMs)
            OR (snooze_until_ms BETWEEN :windowStartMs AND :windowEndMs)
          )
        ORDER BY CASE WHEN scheduled_at_ms IS NULL THEN 1 ELSE 0 END, scheduled_at_ms ASC
        """,
    )
    fun observeRelevantInWindow(windowStartMs: Long, windowEndMs: Long): Flow<List<OccurrenceEntity>>

    @Query("SELECT * FROM occurrences WHERE deleted = 0 ORDER BY CASE WHEN scheduled_at_ms IS NULL THEN 1 ELSE 0 END, scheduled_at_ms ASC")
    suspend fun getAllNonDeleted(): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): OccurrenceEntity?

    @Query("SELECT * FROM occurrences WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<OccurrenceEntity?>

    @Query("SELECT EXISTS(SELECT 1 FROM occurrences WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Query("SELECT COUNT(*) FROM occurrences WHERE task_id = :taskId")
    suspend fun countAllByTaskId(taskId: String): Int

    @Query("SELECT * FROM occurrences WHERE task_id = :taskId")
    suspend fun getAllByTaskId(taskId: String): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE task_id = :taskId AND deleted = 0 AND state = 'pending'")
    suspend fun getPendingByTaskId(taskId: String): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE task_id = :taskId AND deleted = 0 AND state IN ('pending', 'fired', 'snoozed')")
    suspend fun getActiveByTaskId(taskId: String): List<OccurrenceEntity>

    @Query(
        """
        SELECT o.* FROM occurrences o
        INNER JOIN tasks t ON o.task_id = t.id
        WHERE o.deleted = 0
          AND t.deleted = 0
          AND t.archived = 0
          AND o.next_fire_at_ms IS NOT NULL
          AND o.next_fire_at_ms <= :horizonMs
          AND o.state IN ('pending', 'fired', 'snoozed')
        ORDER BY o.next_fire_at_ms ASC
        """,
    )
    suspend fun getSchedulableUpTo(horizonMs: Long): List<OccurrenceEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: OccurrenceEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OccurrenceEntity)

    @Query("SELECT MAX(hlc) FROM occurrences WHERE hlc != ''")
    suspend fun getMaxHlc(): String?

    @Query("SELECT * FROM occurrences ORDER BY id ASC")
    suspend fun getAllIncludingDeleted(): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE local_seq > :sinceSeq ORDER BY local_seq ASC")
    suspend fun getChangedSince(sinceSeq: Long): List<OccurrenceEntity>
}

data class OccurrenceStartTimeRow(
    val occurrenceId: String,
    val startedAtMs: Long,
)

@Dao
interface ActionLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ActionLogEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: ActionLogEntity): Long

    @Query("SELECT EXISTS(SELECT 1 FROM action_logs WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Query("SELECT * FROM action_logs WHERE occurrence_id = :occurrenceId ORDER BY at_ms DESC")
    fun observeByOccurrenceId(occurrenceId: String): Flow<List<ActionLogEntity>>

    @Query("SELECT at_ms FROM action_logs WHERE occurrence_id = :occurrenceId AND action = 'start_timer' ORDER BY at_ms DESC LIMIT 1")
    suspend fun getLatestStartTimerAtMs(occurrenceId: String): Long?

    @Query(
        """
        SELECT occurrence_id AS occurrenceId, MAX(at_ms) AS startedAtMs
        FROM action_logs
        WHERE action = 'start_timer' AND occurrence_id IN (:occurrenceIds)
        GROUP BY occurrence_id
        """,
    )
    suspend fun getStartTimerAtMsForOccurrences(occurrenceIds: List<String>): List<OccurrenceStartTimeRow>

    @Query("SELECT * FROM action_logs ORDER BY at_ms DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<ActionLogEntity>

    @Query("SELECT * FROM action_logs ORDER BY id ASC")
    suspend fun getAll(): List<ActionLogEntity>

    @Query("SELECT * FROM action_logs WHERE local_seq > :sinceSeq ORDER BY local_seq ASC")
    suspend fun getChangedSince(sinceSeq: Long): List<ActionLogEntity>
}

@Dao
interface TagDao {
    @Query("SELECT * FROM tags WHERE deleted = 0 ORDER BY name COLLATE NOCASE ASC")
    fun observeActiveTags(): Flow<List<TagEntity>>

    @Query("SELECT * FROM task_tags WHERE deleted = 0")
    fun observeActiveTaskTags(): Flow<List<TaskTagEntity>>

    @Query("SELECT * FROM tags WHERE LOWER(name) = LOWER(:name) LIMIT 1")
    suspend fun getTagByNameIgnoreCase(name: String): TagEntity?

    @Query("SELECT * FROM tags WHERE id = :id LIMIT 1")
    suspend fun getTagById(id: String): TagEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTag(entity: TagEntity)

    @Query("SELECT * FROM task_tags WHERE task_id = :taskId")
    suspend fun getTaskTagsForTask(taskId: String): List<TaskTagEntity>

    @Query("SELECT * FROM task_tags WHERE tag_id = :tagId")
    suspend fun getTaskTagsForTag(tagId: String): List<TaskTagEntity>

    @Query("SELECT * FROM task_tags WHERE task_id = :taskId AND tag_id = :tagId LIMIT 1")
    suspend fun getTaskTag(taskId: String, tagId: String): TaskTagEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTaskTag(entity: TaskTagEntity)

    @Query("SELECT MAX(hlc) FROM tags WHERE hlc != ''")
    suspend fun getMaxTagHlc(): String?

    @Query("SELECT MAX(hlc) FROM task_tags WHERE hlc != ''")
    suspend fun getMaxTaskTagHlc(): String?

    @Query("SELECT * FROM tags ORDER BY id ASC")
    suspend fun getAllTagsIncludingDeleted(): List<TagEntity>

    @Query("SELECT * FROM tags WHERE local_seq > :sinceSeq ORDER BY local_seq ASC")
    suspend fun getTagsChangedSince(sinceSeq: Long): List<TagEntity>

    @Query("SELECT * FROM task_tags ORDER BY task_id ASC, tag_id ASC")
    suspend fun getAllTaskTagsIncludingDeleted(): List<TaskTagEntity>

    @Query("SELECT * FROM task_tags WHERE local_seq > :sinceSeq ORDER BY local_seq ASC")
    suspend fun getTaskTagsChangedSince(sinceSeq: Long): List<TaskTagEntity>
}

@Dao
interface SyncPeerDao {
    @Query("SELECT * FROM sync_peers ORDER BY paired_at_ms DESC LIMIT 1")
    fun observePrimaryPeer(): Flow<SyncPeerEntity?>

    @Query("SELECT * FROM sync_peers ORDER BY paired_at_ms DESC LIMIT 1")
    suspend fun getPrimaryPeer(): SyncPeerEntity?

    @Query("SELECT * FROM sync_peers WHERE server_device_id = :serverDeviceId LIMIT 1")
    suspend fun getByServerId(serverDeviceId: String): SyncPeerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncPeerEntity)

    @Query("DELETE FROM sync_peers")
    suspend fun deleteAll()

    @Query(
        """
        UPDATE sync_peers
        SET last_known_endpoint = :endpoint
        WHERE server_device_id = :serverDeviceId
        """,
    )
    suspend fun updateLastKnownEndpoint(serverDeviceId: String, endpoint: String?)

    @Query(
        """
        UPDATE sync_peers
        SET manual_endpoint = :manualEndpoint
        WHERE server_device_id = :serverDeviceId
        """,
    )
    suspend fun updateManualEndpoint(serverDeviceId: String, manualEndpoint: String?)

    @Query(
        """
        UPDATE sync_peers
        SET last_known_endpoint = :endpoint,
            last_pulled_server_seq = :lastPulledServerSeq,
            last_pushed_local_seq = :lastPushedLocalSeq,
            last_sync_at_ms = :lastSyncAtMs,
            last_sync_status = :status,
            last_sync_error = :error
        WHERE server_device_id = :serverDeviceId
        """,
    )
    suspend fun updateSyncSuccess(
        serverDeviceId: String,
        endpoint: String?,
        lastPulledServerSeq: Long,
        lastPushedLocalSeq: Long,
        lastSyncAtMs: Long,
        status: String,
        error: String?,
    )

    @Query(
        """
        UPDATE sync_peers
        SET last_sync_status = :status,
            last_sync_error = :error
        WHERE server_device_id = :serverDeviceId
        """,
    )
    suspend fun updateSyncError(
        serverDeviceId: String,
        status: String,
        error: String?,
    )
}

@Dao
interface CalendarEventMappingDao {
    @Query("SELECT COUNT(*) FROM calendar_event_mappings")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM calendar_event_mappings")
    suspend fun getCount(): Int

    @Query("SELECT * FROM calendar_event_mappings")
    suspend fun getAll(): List<CalendarEventMappingEntity>

    @Query("SELECT * FROM calendar_event_mappings WHERE occurrence_id = :occurrenceId LIMIT 1")
    suspend fun getByOccurrenceId(occurrenceId: String): CalendarEventMappingEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CalendarEventMappingEntity)

    @Query("DELETE FROM calendar_event_mappings WHERE occurrence_id = :occurrenceId")
    suspend fun deleteByOccurrenceId(occurrenceId: String)

    @Query("DELETE FROM calendar_event_mappings")
    suspend fun deleteAll()
}

@Dao
interface AdhocTimerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AdhocTimerTaskEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM adhoc_timer_tasks WHERE task_id = :taskId)")
    suspend fun isAdhoc(taskId: String): Boolean

    @Query("SELECT task_id FROM adhoc_timer_tasks")
    fun observeAdhocTaskIds(): Flow<List<String>>

    @Query("SELECT task_id FROM adhoc_timer_tasks")
    suspend fun getAdhocTaskIds(): List<String>

    @Query("DELETE FROM adhoc_timer_tasks WHERE task_id = :taskId")
    suspend fun deleteByTaskId(taskId: String)
}

@Dao
interface TimerTemplateLocalMetaDao {
    @Query("SELECT * FROM timer_template_local_meta")
    fun observeAll(): Flow<List<TimerTemplateLocalMetaEntity>>

    @Query("SELECT * FROM timer_template_local_meta")
    suspend fun getAll(): List<TimerTemplateLocalMetaEntity>

    @Query("SELECT * FROM timer_template_local_meta WHERE task_id = :taskId LIMIT 1")
    suspend fun getByTaskId(taskId: String): TimerTemplateLocalMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TimerTemplateLocalMetaEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<TimerTemplateLocalMetaEntity>)

    @Query("DELETE FROM timer_template_local_meta WHERE task_id = :taskId")
    suspend fun deleteByTaskId(taskId: String)
}

@Dao
interface DndSilencedLogDao {
    @Query("SELECT * FROM dnd_silenced_log ORDER BY silenced_at_ms DESC")
    suspend fun getAll(): List<DndSilencedLogEntity>

    @Query("SELECT COUNT(*) FROM dnd_silenced_log")
    suspend fun getCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DndSilencedLogEntity)

    @Query("DELETE FROM dnd_silenced_log WHERE occurrence_id = :occurrenceId")
    suspend fun deleteByOccurrenceId(occurrenceId: String)

    @Query("DELETE FROM dnd_silenced_log")
    suspend fun deleteAll()
}
