package com.todoassistant.data.preferences

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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
        const val DEFAULT_PING_ENDPOINT = "192.168.50.118:${PingProtocol.DEFAULT_PORT}"
    }
}
