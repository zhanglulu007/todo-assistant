package com.todoassistant.data

import android.content.Context
import androidx.room.Room
import com.todoassistant.data.local.ActionLogDao
import com.todoassistant.data.local.AdhocTimerDao
import com.todoassistant.data.local.CalendarEventMappingDao
import com.todoassistant.data.local.DndSilencedLogDao
import com.todoassistant.data.local.MetaDao
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.SpikeAlarmLogDao
import com.todoassistant.data.local.SyncPeerDao
import com.todoassistant.data.local.TagDao
import com.todoassistant.data.local.TaskDao
import com.todoassistant.data.local.TimerTemplateLocalMetaDao
import com.todoassistant.data.local.TodoDatabase
import com.todoassistant.domain.PingProtocol
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun provideTodoDatabase(@ApplicationContext context: Context): TodoDatabase =
        Room.databaseBuilder(
            context,
            TodoDatabase::class.java,
            "todo_assistant.db",
        )
            .addMigrations(
                TodoDatabase.MIGRATION_1_2,
                TodoDatabase.MIGRATION_2_3,
                TodoDatabase.MIGRATION_3_4,
                TodoDatabase.MIGRATION_4_5,
                TodoDatabase.MIGRATION_5_6,
            )
            .build()

    @Provides
    fun provideSpikeAlarmLogDao(database: TodoDatabase): SpikeAlarmLogDao =
        database.spikeAlarmLogDao()

    @Provides
    fun provideMetaDao(database: TodoDatabase): MetaDao =
        database.metaDao()

    @Provides
    fun provideTaskDao(database: TodoDatabase): TaskDao =
        database.taskDao()

    @Provides
    fun provideOccurrenceDao(database: TodoDatabase): OccurrenceDao =
        database.occurrenceDao()

    @Provides
    fun provideActionLogDao(database: TodoDatabase): ActionLogDao =
        database.actionLogDao()

    @Provides
    fun provideTagDao(database: TodoDatabase): TagDao =
        database.tagDao()

    @Provides
    fun provideSyncPeerDao(database: TodoDatabase): SyncPeerDao =
        database.syncPeerDao()

    @Provides
    fun provideCalendarEventMappingDao(database: TodoDatabase): CalendarEventMappingDao =
        database.calendarEventMappingDao()

    @Provides
    fun provideAdhocTimerDao(database: TodoDatabase): AdhocTimerDao =
        database.adhocTimerDao()

    @Provides
    fun provideTimerTemplateLocalMetaDao(database: TodoDatabase): TimerTemplateLocalMetaDao =
        database.timerTemplateLocalMetaDao()

    @Provides
    fun provideDndSilencedLogDao(database: TodoDatabase): DndSilencedLogDao =
        database.dndSilencedLogDao()

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

    @Provides
    @Singleton
    fun provideJson(): Json = PingProtocol.json

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
