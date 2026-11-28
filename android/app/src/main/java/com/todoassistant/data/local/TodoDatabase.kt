package com.todoassistant.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SpikeAlarmLogEntity::class,
        MetaEntity::class,
        TaskEntity::class,
        OccurrenceEntity::class,
        ActionLogEntity::class,
        TagEntity::class,
        TaskTagEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class TodoDatabase : RoomDatabase() {
    abstract fun spikeAlarmLogDao(): SpikeAlarmLogDao
    abstract fun metaDao(): MetaDao
    abstract fun taskDao(): TaskDao
    abstract fun occurrenceDao(): OccurrenceDao
    abstract fun actionLogDao(): ActionLogDao
    abstract fun tagDao(): TagDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `meta` (
                        `key` TEXT NOT NULL,
                        `value` TEXT NOT NULL,
                        PRIMARY KEY(`key`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tasks` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `notes` TEXT NOT NULL,
                        `trigger_type` TEXT NOT NULL,
                        `rrule` TEXT,
                        `interval_days` INTEGER,
                        `timer_minutes` INTEGER,
                        `due_at_ms` INTEGER,
                        `time_of_day_minutes` INTEGER,
                        `timezone` TEXT NOT NULL,
                        `lead_reminders_json` TEXT NOT NULL,
                        `lunar_month` INTEGER,
                        `lunar_day` INTEGER,
                        `lunar_is_leap` INTEGER NOT NULL,
                        `ack_mode` TEXT NOT NULL,
                        `nag_policy_json` TEXT NOT NULL,
                        `calendar_mode` TEXT NOT NULL,
                        `subtasks_json` TEXT NOT NULL,
                        `archived` INTEGER NOT NULL,
                        `created_at_ms` INTEGER NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        `hlc` TEXT NOT NULL,
                        `deleted` INTEGER NOT NULL,
                        `local_seq` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `occurrences` (
                        `id` TEXT NOT NULL,
                        `task_id` TEXT NOT NULL,
                        `scheduled_at_ms` INTEGER,
                        `state` TEXT NOT NULL,
                        `snooze_until_ms` INTEGER,
                        `nag_count` INTEGER NOT NULL,
                        `fired_lead_indices_json` TEXT NOT NULL,
                        `next_fire_at_ms` INTEGER,
                        `last_fired_at_ms` INTEGER,
                        `completed_at_ms` INTEGER,
                        `updated_at_ms` INTEGER NOT NULL,
                        `hlc` TEXT NOT NULL,
                        `deleted` INTEGER NOT NULL,
                        `local_seq` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_occurrences_task_id` ON `occurrences` (`task_id`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_occurrences_next_fire_at_ms` ON `occurrences` (`next_fire_at_ms`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_occurrences_state_scheduled_at_ms` ON `occurrences` (`state`, `scheduled_at_ms`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `action_logs` (
                        `id` TEXT NOT NULL,
                        `occurrence_id` TEXT NOT NULL,
                        `task_id` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `device_id` TEXT NOT NULL,
                        `at_ms` INTEGER NOT NULL,
                        `payload_json` TEXT,
                        `local_seq` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_action_logs_occurrence_id` ON `action_logs` (`occurrence_id`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tags` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `color_hex` TEXT NOT NULL,
                        `hlc` TEXT NOT NULL,
                        `deleted` INTEGER NOT NULL,
                        `local_seq` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `task_tags` (
                        `task_id` TEXT NOT NULL,
                        `tag_id` TEXT NOT NULL,
                        `hlc` TEXT NOT NULL,
                        `deleted` INTEGER NOT NULL,
                        `local_seq` INTEGER NOT NULL,
                        PRIMARY KEY(`task_id`, `tag_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_task_tags_tag_id` ON `task_tags` (`tag_id`)",
                )
            }
        }
    }
}
