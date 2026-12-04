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
        SyncPeerEntity::class,
        CalendarEventMappingEntity::class,
        AdhocTimerTaskEntity::class,
        TimerTemplateLocalMetaEntity::class,
        DndSilencedLogEntity::class,
    ],
    version = 6,
    exportSchema = true,
)
abstract class TodoDatabase : RoomDatabase() {
    abstract fun spikeAlarmLogDao(): SpikeAlarmLogDao
    abstract fun metaDao(): MetaDao
    abstract fun taskDao(): TaskDao
    abstract fun occurrenceDao(): OccurrenceDao
    abstract fun actionLogDao(): ActionLogDao
    abstract fun tagDao(): TagDao
    abstract fun syncPeerDao(): SyncPeerDao
    abstract fun calendarEventMappingDao(): CalendarEventMappingDao
    abstract fun adhocTimerDao(): AdhocTimerDao
    abstract fun timerTemplateLocalMetaDao(): TimerTemplateLocalMetaDao
    abstract fun dndSilencedLogDao(): DndSilencedLogDao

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

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_peers` (
                        `server_device_id` TEXT NOT NULL,
                        `server_device_name` TEXT NOT NULL,
                        `encrypted_secret` TEXT NOT NULL,
                        `last_known_endpoint` TEXT,
                        `manual_endpoint` TEXT,
                        `last_pulled_server_seq` INTEGER NOT NULL,
                        `last_pushed_local_seq` INTEGER NOT NULL,
                        `last_sync_at_ms` INTEGER,
                        `last_sync_status` TEXT,
                        `last_sync_error` TEXT,
                        `paired_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`server_device_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tasks_local_seq` ON `tasks` (`local_seq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_occurrences_local_seq` ON `occurrences` (`local_seq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_action_logs_local_seq` ON `action_logs` (`local_seq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tags_local_seq` ON `tags` (`local_seq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_task_tags_local_seq` ON `task_tags` (`local_seq`)",
                )
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `calendar_event_mappings` (
                        `occurrence_id` TEXT NOT NULL,
                        `calendar_id` INTEGER NOT NULL,
                        `calendar_event_id` INTEGER NOT NULL,
                        `synced_hash` TEXT NOT NULL,
                        `calendar_mode` TEXT NOT NULL,
                        `updated_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`occurrence_id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `adhoc_timer_tasks` (
                        `task_id` TEXT NOT NULL,
                        `created_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`task_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `timer_template_local_meta` (
                        `task_id` TEXT NOT NULL,
                        `emoji` TEXT NOT NULL,
                        `sort_order` INTEGER NOT NULL,
                        `last_used_at_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`task_id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `dnd_silenced_log` (
                        `occurrence_id` TEXT NOT NULL,
                        `task_id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `ack_mode` TEXT NOT NULL,
                        `silenced_at_ms` INTEGER NOT NULL,
                        `needs_confirmation` INTEGER NOT NULL,
                        PRIMARY KEY(`occurrence_id`)
                    )
                    """.trimIndent(),
                )
            }
        }
    }
}
