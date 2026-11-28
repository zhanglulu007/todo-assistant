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
}

@Dao
interface OccurrenceDao {
    @Query("SELECT * FROM occurrences WHERE deleted = 0 ORDER BY CASE WHEN scheduled_at_ms IS NULL THEN 1 ELSE 0 END, scheduled_at_ms ASC")
    fun observeAllNonDeleted(): Flow<List<OccurrenceEntity>>

    @Query("SELECT * FROM occurrences WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): OccurrenceEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM occurrences WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Query("SELECT COUNT(*) FROM occurrences WHERE task_id = :taskId")
    suspend fun countAllByTaskId(taskId: String): Int

    @Query("SELECT * FROM occurrences WHERE task_id = :taskId")
    suspend fun getAllByTaskId(taskId: String): List<OccurrenceEntity>

    @Query("SELECT * FROM occurrences WHERE task_id = :taskId AND deleted = 0 AND state = 'pending'")
    suspend fun getPendingByTaskId(taskId: String): List<OccurrenceEntity>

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
}

@Dao
interface ActionLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ActionLogEntity)

    @Query("SELECT * FROM action_logs WHERE occurrence_id = :occurrenceId ORDER BY at_ms DESC")
    fun observeByOccurrenceId(occurrenceId: String): Flow<List<ActionLogEntity>>

    @Query("SELECT * FROM action_logs ORDER BY at_ms DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<ActionLogEntity>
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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTaskTag(entity: TaskTagEntity)

    @Query("SELECT MAX(hlc) FROM tags WHERE hlc != ''")
    suspend fun getMaxTagHlc(): String?

    @Query("SELECT MAX(hlc) FROM task_tags WHERE hlc != ''")
    suspend fun getMaxTaskTagHlc(): String?
}
