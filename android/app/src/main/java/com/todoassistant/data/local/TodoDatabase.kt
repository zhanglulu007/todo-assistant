package com.todoassistant.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [SpikeAlarmLogEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class TodoDatabase : RoomDatabase() {
    abstract fun spikeAlarmLogDao(): SpikeAlarmLogDao
}
