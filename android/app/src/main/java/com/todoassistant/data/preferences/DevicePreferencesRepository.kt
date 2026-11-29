package com.todoassistant.data.preferences

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.todoassistant.data.SecretStorage
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.UuidV7
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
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
    private val secretStorage: SecretStorage,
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

    val themeModeFlow: Flow<String> = dataStore.data.map { prefs ->
        normalizeThemeMode(prefs[KEY_THEME_MODE])
    }

    suspend fun getThemeMode(): String = themeModeFlow.first()

    suspend fun setThemeMode(mode: String) {
        val normalized = normalizeThemeMode(mode)
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = normalized
        }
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

    // -------------------------------------------------------------------------
    // M3: Quiet Hours, Daily Missed Summary & Calendar Sync Preferences
    // -------------------------------------------------------------------------

    val quietHoursPolicyFlow: Flow<QuietHoursPolicy> = dataStore.data.map { prefs ->
        QuietHoursPolicy(
            enabled = prefs[KEY_QUIET_HOURS_ENABLED] ?: false,
            startMinutes = (prefs[KEY_QUIET_HOURS_START_MINUTES] ?: QuietHoursPolicy.DEFAULT_START_MINUTES)
                .coerceIn(0, 1439),
            endMinutes = (prefs[KEY_QUIET_HOURS_END_MINUTES] ?: QuietHoursPolicy.DEFAULT_END_MINUTES)
                .coerceIn(0, 1439),
            allowAlarmBypass = prefs[KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS] ?: true,
        )
    }

    suspend fun getQuietHoursPolicy(): QuietHoursPolicy = quietHoursPolicyFlow.first()

    suspend fun setQuietHoursPolicy(policy: QuietHoursPolicy) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_ENABLED] = policy.enabled
            prefs[KEY_QUIET_HOURS_START_MINUTES] = policy.startMinutes.coerceIn(0, 1439)
            prefs[KEY_QUIET_HOURS_END_MINUTES] = policy.endMinutes.coerceIn(0, 1439)
            prefs[KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS] = policy.allowAlarmBypass
        }
    }

    suspend fun setQuietHoursEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_ENABLED] = enabled
        }
    }

    suspend fun setQuietHoursRange(startMinutes: Int, endMinutes: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_START_MINUTES] = startMinutes.coerceIn(0, 1439)
            prefs[KEY_QUIET_HOURS_END_MINUTES] = endMinutes.coerceIn(0, 1439)
        }
    }

    suspend fun setQuietHoursAllowAlarmBypass(allow: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS] = allow
        }
    }

    val missedSummaryPolicyFlow: Flow<MissedSummaryPolicy> = dataStore.data.map { prefs ->
        MissedSummaryPolicy(
            enabled = prefs[KEY_MISSED_SUMMARY_ENABLED] ?: true,
            summaryTimeMinutes = (prefs[KEY_MISSED_SUMMARY_TIME_MINUTES] ?: MissedSummaryPolicy.DEFAULT_SUMMARY_TIME_MINUTES)
                .coerceIn(0, 1439),
        )
    }

    suspend fun getMissedSummaryPolicy(): MissedSummaryPolicy = missedSummaryPolicyFlow.first()

    suspend fun setMissedSummaryEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_MISSED_SUMMARY_ENABLED] = enabled
        }
    }

    suspend fun setMissedSummaryTimeMinutes(minutes: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_MISSED_SUMMARY_TIME_MINUTES] = minutes.coerceIn(0, 1439)
        }
    }

    val lastDigestDateIsoFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_DIGEST_DATE_ISO]?.ifBlank { null }
    }

    suspend fun getLastDigestDateIso(): String? = lastDigestDateIsoFlow.first()

    suspend fun setLastDigestDateIso(dateIso: String) {
        dataStore.edit { prefs ->
            prefs[KEY_LAST_DIGEST_DATE_ISO] = dateIso.trim()
        }
    }

    val calendarSyncEnabledFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_CALENDAR_SYNC_ENABLED] ?: true
    }

    suspend fun isCalendarSyncEnabled(): Boolean = calendarSyncEnabledFlow.first()

    suspend fun setCalendarSyncEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_CALENDAR_SYNC_ENABLED] = enabled
        }
    }

    // -------------------------------------------------------------------------
    // M4: AI Assistant & Voice Preferences (Device-Local, NEVER Synced)
    // -------------------------------------------------------------------------

    val aiConfigFlow: Flow<AiConfig> = dataStore.data.map { prefs ->
        AiConfig(
            llmBaseUrl = prefs[KEY_AI_LLM_BASE_URL]?.trim()?.ifBlank { null }
                ?: AiConfig.DEFAULT_LLM_BASE_URL,
            llmModel = prefs[KEY_AI_LLM_MODEL]?.trim()?.ifBlank { null }
                ?: AiConfig.DEFAULT_LLM_MODEL,
            asrProvider = AsrProvider.fromWireName(prefs[KEY_AI_ASR_PROVIDER]),
            asrBaseUrl = prefs[KEY_AI_ASR_BASE_URL]?.trim().orEmpty(),
            asrModel = prefs[KEY_AI_ASR_MODEL]?.trim().orEmpty(),
            preferOfflineParser = prefs[KEY_AI_PREFER_OFFLINE] ?: false,
            hasLlmApiKey = !prefs[KEY_AI_LLM_API_KEY_ENC].isNullOrBlank(),
            hasAsrApiKey = !prefs[KEY_AI_ASR_API_KEY_ENC].isNullOrBlank(),
        )
    }

    suspend fun getAiConfig(): AiConfig = aiConfigFlow.first()

    suspend fun setLlmBaseUrl(url: String) {
        val cleaned = url.trim().trimEnd('/').ifBlank { AiConfig.DEFAULT_LLM_BASE_URL }
        dataStore.edit { prefs ->
            prefs[KEY_AI_LLM_BASE_URL] = cleaned
        }
    }

    suspend fun setLlmModel(model: String) {
        val cleaned = model.trim().ifBlank { AiConfig.DEFAULT_LLM_MODEL }
        dataStore.edit { prefs ->
            prefs[KEY_AI_LLM_MODEL] = cleaned
        }
    }

    suspend fun setAsrProvider(provider: AsrProvider) {
        dataStore.edit { prefs ->
            prefs[KEY_AI_ASR_PROVIDER] = provider.wireName
        }
    }

    suspend fun setAsrBaseUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        dataStore.edit { prefs ->
            prefs[KEY_AI_ASR_BASE_URL] = cleaned
        }
    }

    suspend fun setAsrModel(model: String) {
        dataStore.edit { prefs ->
            prefs[KEY_AI_ASR_MODEL] = model.trim()
        }
    }

    suspend fun setPreferOfflineParser(preferOffline: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_AI_PREFER_OFFLINE] = preferOffline
        }
    }

    suspend fun saveLlmApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearLlmApiKey()
            return
        }
        val encrypted = secretStorage.encryptSecret(trimmed.toByteArray(Charsets.UTF_8))
        dataStore.edit { prefs ->
            prefs[KEY_AI_LLM_API_KEY_ENC] = encrypted
        }
    }

    suspend fun getLlmApiKey(): String? {
        val encrypted = dataStore.data.first()[KEY_AI_LLM_API_KEY_ENC]
        if (encrypted.isNullOrBlank()) return null
        return runCatching {
            secretStorage.decryptSecret(encrypted).toString(Charsets.UTF_8).trim().ifBlank { null }
        }.getOrNull()
    }

    suspend fun clearLlmApiKey() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_AI_LLM_API_KEY_ENC)
        }
    }

    suspend fun saveAsrApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearAsrApiKey()
            return
        }
        val encrypted = secretStorage.encryptSecret(trimmed.toByteArray(Charsets.UTF_8))
        dataStore.edit { prefs ->
            prefs[KEY_AI_ASR_API_KEY_ENC] = encrypted
        }
    }

    suspend fun getAsrApiKey(): String? {
        val encrypted = dataStore.data.first()[KEY_AI_ASR_API_KEY_ENC]
        if (encrypted.isNullOrBlank()) return null
        return runCatching {
            secretStorage.decryptSecret(encrypted).toString(Charsets.UTF_8).trim().ifBlank { null }
        }.getOrNull()
    }

    suspend fun clearAsrApiKey() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_AI_ASR_API_KEY_ENC)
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
        const val THEME_MODE_SYSTEM = "system"
        const val THEME_MODE_LIGHT = "light"
        const val THEME_MODE_DARK = "dark"

        fun normalizeThemeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            THEME_MODE_LIGHT -> THEME_MODE_LIGHT
            THEME_MODE_DARK -> THEME_MODE_DARK
            else -> THEME_MODE_SYSTEM
        }

        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_LAST_PING_ENDPOINT = stringPreferencesKey("last_ping_endpoint")
        private val KEY_DEFAULT_ACK_MODE = stringPreferencesKey("default_ack_mode")
        private val KEY_DEFAULT_NAG_INTERVAL = intPreferencesKey("default_nag_interval_minutes")
        private val KEY_DEFAULT_NAG_MAX_COUNT = intPreferencesKey("default_nag_max_count")
        private val KEY_DEFAULT_CALENDAR_MODE = stringPreferencesKey("default_calendar_mode")
        private val KEY_QUIET_HOURS_ENABLED = booleanPreferencesKey("quiet_hours_enabled")
        private val KEY_QUIET_HOURS_START_MINUTES = intPreferencesKey("quiet_hours_start_minutes")
        private val KEY_QUIET_HOURS_END_MINUTES = intPreferencesKey("quiet_hours_end_minutes")
        private val KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS = booleanPreferencesKey("quiet_hours_allow_alarm_bypass")
        private val KEY_MISSED_SUMMARY_ENABLED = booleanPreferencesKey("missed_summary_enabled")
        private val KEY_MISSED_SUMMARY_TIME_MINUTES = intPreferencesKey("missed_summary_time_minutes")
        private val KEY_LAST_DIGEST_DATE_ISO = stringPreferencesKey("last_digest_date_iso")
        private val KEY_CALENDAR_SYNC_ENABLED = booleanPreferencesKey("calendar_sync_enabled")
        private val KEY_AI_LLM_BASE_URL = stringPreferencesKey("ai_llm_base_url")
        private val KEY_AI_LLM_MODEL = stringPreferencesKey("ai_llm_model")
        private val KEY_AI_LLM_API_KEY_ENC = stringPreferencesKey("ai_llm_api_key_enc")
        private val KEY_AI_ASR_PROVIDER = stringPreferencesKey("ai_asr_provider")
        private val KEY_AI_ASR_BASE_URL = stringPreferencesKey("ai_asr_base_url")
        private val KEY_AI_ASR_MODEL = stringPreferencesKey("ai_asr_model")
        private val KEY_AI_ASR_API_KEY_ENC = stringPreferencesKey("ai_asr_api_key_enc")
        private val KEY_AI_PREFER_OFFLINE = booleanPreferencesKey("ai_prefer_offline")
        const val DEFAULT_PING_ENDPOINT = "192.168.50.118:${PingProtocol.DEFAULT_PORT}"
    }
}
