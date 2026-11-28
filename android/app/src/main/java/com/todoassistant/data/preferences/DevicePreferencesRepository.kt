package com.todoassistant.data.preferences

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.UuidV7
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.todoPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "todo_assistant_prefs",
)

@Singleton
class DevicePreferencesRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val dataStore = context.todoPreferencesDataStore

    val deviceName: String
        get() = Build.MODEL.ifBlank { "Android" }

    val deviceIdFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_DEVICE_ID]
    }

    val lastPingEndpointFlow: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_PING_ENDPOINT] ?: DEFAULT_PING_ENDPOINT
    }

    val defaultReminderSettingsFlow: Flow<DefaultReminderSettings> = dataStore.data.map { prefs ->
        val ackMode = prefs[KEY_DEFAULT_ACK_MODE]?.let {
            runCatching { AckMode.fromWireName(it) }.getOrNull()
        } ?: AckMode.NOTIFY
        val nagInterval = (prefs[KEY_DEFAULT_NAG_INTERVAL] ?: NagPolicy.DEFAULT_INTERVAL_MINUTES)
            .coerceIn(1, 180)
        val nagMaxCount = (prefs[KEY_DEFAULT_NAG_MAX_COUNT] ?: NagPolicy.DEFAULT_MAX_COUNT)
            .coerceIn(0, 30)
        val calendarMode = prefs[KEY_DEFAULT_CALENDAR_MODE]?.let {
            runCatching { CalendarMode.fromWireName(it) }.getOrNull()
        } ?: CalendarMode.DISPLAY

        DefaultReminderSettings(
            defaultAckMode = ackMode,
            defaultNagIntervalMinutes = nagInterval,
            defaultNagMaxCount = nagMaxCount,
            defaultCalendarMode = calendarMode,
        )
    }

    suspend fun getDefaultReminderSettings(): DefaultReminderSettings =
        defaultReminderSettingsFlow.first()

    suspend fun setDefaultAckMode(mode: AckMode) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_ACK_MODE] = mode.wireName
        }
    }

    suspend fun setDefaultNagIntervalMinutes(minutes: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_NAG_INTERVAL] = minutes.coerceIn(1, 180)
        }
    }

    suspend fun setDefaultNagMaxCount(maxCount: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_NAG_MAX_COUNT] = maxCount.coerceIn(0, 30)
        }
    }

    suspend fun setDefaultCalendarMode(mode: CalendarMode) {
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_CALENDAR_MODE] = mode.wireName
        }
    }

    suspend fun getOrCreateDeviceId(): String {
        val existing = dataStore.data.first()[KEY_DEVICE_ID]
        if (!existing.isNullOrBlank()) return existing

        var resolved = ""
        dataStore.edit { prefs ->
            val current = prefs[KEY_DEVICE_ID]
            resolved = if (!current.isNullOrBlank()) {
                current
            } else {
                UuidV7.generate().also { generated ->
                    prefs[KEY_DEVICE_ID] = generated
                }
            }
        }
        return resolved
    }

    suspend fun saveLastPingEndpoint(endpoint: String) {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return
        dataStore.edit { prefs ->
            prefs[KEY_LAST_PING_ENDPOINT] = trimmed
        }
    }

    companion object {
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_LAST_PING_ENDPOINT = stringPreferencesKey("last_ping_endpoint")
        private val KEY_DEFAULT_ACK_MODE = stringPreferencesKey("default_ack_mode")
        private val KEY_DEFAULT_NAG_INTERVAL = intPreferencesKey("default_nag_interval_minutes")
        private val KEY_DEFAULT_NAG_MAX_COUNT = intPreferencesKey("default_nag_max_count")
        private val KEY_DEFAULT_CALENDAR_MODE = stringPreferencesKey("default_calendar_mode")
        const val DEFAULT_PING_ENDPOINT = "192.168.50.118:${PingProtocol.DEFAULT_PORT}"
    }
}
