package com.todoassistant.data.preferences

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.todoassistant.data.SecretStorage
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.DndConfirmMode
import com.todoassistant.domain.DndStrategy
import com.todoassistant.domain.DndStrategySettings
import com.todoassistant.domain.DndTimerDoneMode
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.QuietHoursWindow
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.UuidV7
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.platform.hyperos.aikey.AiKeyConfig
import com.todoassistant.platform.hyperos.aikey.AiKeyJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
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

    // Fast synchronous cache for cold-start theme resolution (prevents X-06 theme flash).
    private val fastPrefs by lazy {
        context.getSharedPreferences(FAST_PREFS_NAME, Context.MODE_PRIVATE)
    }

    val cachedThemeMode: String
        get() = normalizeThemeMode(
            runCatching { fastPrefs.getString(FAST_KEY_THEME_MODE, THEME_MODE_SYSTEM) }.getOrNull(),
        )

    /** T-A3 / Q2-01: Zero-latency synchronous cache for cold-start QuickAdd & widgets. */
    val cachedDefaultReminderSettings: DefaultReminderSettings
        get() = runCatching {
            val ack = fastPrefs.getString(FAST_KEY_DEFAULT_ACK_MODE, null)?.let {
                runCatching { AckMode.fromWireName(it) }.getOrNull()
            } ?: AckMode.NOTIFY
            val nagInterval = fastPrefs.getInt(FAST_KEY_DEFAULT_NAG_INTERVAL, NagPolicy.DEFAULT_INTERVAL_MINUTES)
                .coerceIn(1, 180)
            val nagMax = fastPrefs.getInt(FAST_KEY_DEFAULT_NAG_MAX_COUNT, NagPolicy.DEFAULT_MAX_COUNT)
                .coerceIn(0, 30)
            val cal = fastPrefs.getString(FAST_KEY_DEFAULT_CALENDAR_MODE, null)?.let {
                runCatching { CalendarMode.fromWireName(it) }.getOrNull()
            } ?: CalendarMode.DISPLAY
            DefaultReminderSettings(
                defaultAckMode = ack,
                defaultNagIntervalMinutes = nagInterval,
                defaultNagMaxCount = nagMax,
                defaultCalendarMode = cal,
            )
        }.getOrElse { DefaultReminderSettings() }

    val cachedQuickAddDefaultPreset: String
        get() = runCatching {
            fastPrefs.getString(FAST_KEY_QUICK_ADD_PRESET, QUICK_ADD_PRESET_IN_1_HOUR)
        }.getOrNull()?.ifBlank { null } ?: QUICK_ADD_PRESET_IN_1_HOUR

    val cachedLockscreenPrivacyMode: String
        get() = normalizeLockscreenPrivacy(
            runCatching { fastPrefs.getString(FAST_KEY_LOCKSCREEN_PRIVACY, LOCKSCREEN_PRIVACY_PUBLIC) }.getOrNull(),
        )

    val cachedTimerDefaultAckMode: AckMode
        get() = runCatching {
            fastPrefs.getString(FAST_KEY_TIMER_DEFAULT_ACK, null)?.let {
                runCatching { AckMode.fromWireName(it) }.getOrNull()
            }
        }.getOrNull() ?: AckMode.CONFIRM

    val cachedConfirmNoAlarmClock: Boolean
        get() = runCatching {
            fastPrefs.getBoolean(FAST_KEY_CONFIRM_NO_ALARM_CLOCK, false)
        }.getOrDefault(false)

    val cachedLiveDisplayMode: String
        get() = normalizeLiveDisplayMode(
            runCatching { fastPrefs.getString(FAST_KEY_LIVE_DISPLAY_MODE, null) }.getOrNull()
                ?: if (runCatching { fastPrefs.getBoolean(FAST_KEY_LIVE_UPDATE_CAPSULE, true) }.getOrDefault(true)) {
                    LIVE_DISPLAY_MODE_NATIVE
                } else {
                    LIVE_DISPLAY_MODE_CUSTOM
                },
        )

    val cachedLiveUpdateCapsuleEnabled: Boolean
        get() = cachedLiveDisplayMode != LIVE_DISPLAY_MODE_CUSTOM

    val cachedHyperIslandEnabled: Boolean
        get() = runCatching {
            fastPrefs.getBoolean(FAST_KEY_HYPER_ISLAND_ENABLED, false)
        }.getOrDefault(false)

    val lastWidgetPreviewVersionCode: Int
        get() = runCatching {
            fastPrefs.getInt(FAST_KEY_WIDGET_PREVIEW_VERSION, 0)
        }.getOrDefault(0)

    fun setLastWidgetPreviewVersionCode(versionCode: Int) {
        runCatching {
            fastPrefs.edit().putInt(FAST_KEY_WIDGET_PREVIEW_VERSION, versionCode).apply()
        }
    }

    val lastWidgetSyncEpochDay: Long
        get() = runCatching {
            fastPrefs.getLong(FAST_KEY_LAST_WIDGET_SYNC_EPOCH_DAY, Long.MIN_VALUE)
        }.getOrDefault(Long.MIN_VALUE)

    fun setLastWidgetSyncEpochDay(epochDay: Long) {
        runCatching {
            fastPrefs.edit().putLong(FAST_KEY_LAST_WIDGET_SYNC_EPOCH_DAY, epochDay).apply()
        }
    }

    val cachedHyperIslandShizukuStrategy: String
        get() = normalizeHyperIslandShizukuStrategy(
            runCatching { fastPrefs.getString(FAST_KEY_HYPER_ISLAND_SHIZUKU_STRATEGY, null) }.getOrNull(),
        )

    fun wasXmsfBlockedByApp(): Boolean = runCatching {
        fastPrefs.getBoolean(FAST_KEY_XMSF_BLOCKED_BY_APP, false)
    }.getOrDefault(false)

    fun setXmsfBlockedByAppSync(blocked: Boolean) {
        runCatching {
            fastPrefs.edit().putBoolean(FAST_KEY_XMSF_BLOCKED_BY_APP, blocked).commit()
        }
    }

    suspend fun warmupCaches() {
        runCatching {
            val prefs = dataStore.data.first()
            val editor = fastPrefs.edit()
            editor.putString(FAST_KEY_THEME_MODE, normalizeThemeMode(prefs[KEY_THEME_MODE]))
            prefs[KEY_DEFAULT_ACK_MODE]?.let { editor.putString(FAST_KEY_DEFAULT_ACK_MODE, it) }
            prefs[KEY_DEFAULT_NAG_INTERVAL]?.let { editor.putInt(FAST_KEY_DEFAULT_NAG_INTERVAL, it) }
            prefs[KEY_DEFAULT_NAG_MAX_COUNT]?.let { editor.putInt(FAST_KEY_DEFAULT_NAG_MAX_COUNT, it) }
            prefs[KEY_DEFAULT_CALENDAR_MODE]?.let { editor.putString(FAST_KEY_DEFAULT_CALENDAR_MODE, it) }
            prefs[KEY_QUICK_ADD_DEFAULT_PRESET]?.let { editor.putString(FAST_KEY_QUICK_ADD_PRESET, it) }
            editor.putString(FAST_KEY_LOCKSCREEN_PRIVACY, normalizeLockscreenPrivacy(prefs[KEY_LOCKSCREEN_PRIVACY_MODE]))
            prefs[KEY_TIMER_DEFAULT_ACK_MODE]?.let { editor.putString(FAST_KEY_TIMER_DEFAULT_ACK, it) }
            editor.putBoolean(FAST_KEY_CONFIRM_NO_ALARM_CLOCK, prefs[KEY_CONFIRM_NO_ALARM_CLOCK] ?: false)
            val resolvedLiveMode = resolveLiveDisplayMode(
                rawMode = prefs[KEY_LIVE_DISPLAY_MODE],
                legacyCapsuleEnabled = prefs[KEY_LIVE_UPDATE_CAPSULE_ENABLED],
            )
            editor.putString(FAST_KEY_LIVE_DISPLAY_MODE, resolvedLiveMode)
            editor.putBoolean(FAST_KEY_LIVE_UPDATE_CAPSULE, resolvedLiveMode != LIVE_DISPLAY_MODE_CUSTOM)
            editor.putBoolean(FAST_KEY_HYPER_ISLAND_ENABLED, prefs[KEY_HYPER_ISLAND_ENABLED] ?: false)
            editor.putString(
                FAST_KEY_HYPER_ISLAND_SHIZUKU_STRATEGY,
                normalizeHyperIslandShizukuStrategy(prefs[KEY_HYPER_ISLAND_SHIZUKU_STRATEGY]),
            )
            editor.apply()
        }
    }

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
        runCatching { fastPrefs.edit().putString(FAST_KEY_THEME_MODE, normalized).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = normalized
        }
    }

    // -------------------------------------------------------------------------
    // v1.1 Onboarding, Reliability, Display, Privacy & Interaction Preferences
    // -------------------------------------------------------------------------

    val onboardingVersionFlow: Flow<Int> = dataStore.data.map { prefs ->
        prefs[KEY_ONBOARDING_VERSION] ?: 0
    }

    suspend fun getOnboardingVersion(): Int = onboardingVersionFlow.first()

    suspend fun setOnboardingVersion(version: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_ONBOARDING_VERSION] = version
        }
    }

    val v2ChannelsNoticePendingFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_V2_CHANNELS_NOTICE_PENDING] ?: false
    }

    suspend fun setV2ChannelsNoticePending(pending: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_V2_CHANNELS_NOTICE_PENDING] = pending
        }
    }

    val lockscreenPrivacyModeFlow: Flow<String> = dataStore.data.map { prefs ->
        normalizeLockscreenPrivacy(prefs[KEY_LOCKSCREEN_PRIVACY_MODE])
    }

    suspend fun getLockscreenPrivacyMode(): String = lockscreenPrivacyModeFlow.first()

    suspend fun setLockscreenPrivacyMode(mode: String) {
        val normalized = normalizeLockscreenPrivacy(mode)
        runCatching { fastPrefs.edit().putString(FAST_KEY_LOCKSCREEN_PRIVACY, normalized).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_LOCKSCREEN_PRIVACY_MODE] = normalized
        }
    }

    val liveDisplayModeFlow: Flow<String> = dataStore.data.map { prefs ->
        resolveLiveDisplayMode(
            rawMode = prefs[KEY_LIVE_DISPLAY_MODE],
            legacyCapsuleEnabled = prefs[KEY_LIVE_UPDATE_CAPSULE_ENABLED],
        )
    }

    suspend fun getLiveDisplayMode(): String = liveDisplayModeFlow.first()

    suspend fun setLiveDisplayMode(mode: String) {
        val normalized = normalizeLiveDisplayMode(mode)
        runCatching {
            fastPrefs.edit()
                .putString(FAST_KEY_LIVE_DISPLAY_MODE, normalized)
                .putBoolean(FAST_KEY_LIVE_UPDATE_CAPSULE, normalized != LIVE_DISPLAY_MODE_CUSTOM)
                .apply()
        }
        dataStore.edit { prefs ->
            prefs[KEY_LIVE_DISPLAY_MODE] = normalized
            prefs[KEY_LIVE_UPDATE_CAPSULE_ENABLED] = normalized != LIVE_DISPLAY_MODE_CUSTOM
        }
    }

    val liveUpdateCapsuleEnabledFlow: Flow<Boolean> = liveDisplayModeFlow.map { it != LIVE_DISPLAY_MODE_CUSTOM }

    suspend fun isLiveUpdateCapsuleEnabled(): Boolean = getLiveDisplayMode() != LIVE_DISPLAY_MODE_CUSTOM

    suspend fun setLiveUpdateCapsuleEnabled(enabled: Boolean) {
        setLiveDisplayMode(if (enabled) LIVE_DISPLAY_MODE_NATIVE else LIVE_DISPLAY_MODE_CUSTOM)
    }

    val hyperIslandEnabledFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        // v1.2 N2-05 / Phase 2: Default OFF; standard Android 16+ Promoted Live Update works cleanly on HyperOS
        prefs[KEY_HYPER_ISLAND_ENABLED] ?: false
    }

    suspend fun isHyperIslandEnabled(): Boolean = hyperIslandEnabledFlow.first()

    suspend fun setHyperIslandEnabled(enabled: Boolean) {
        runCatching { fastPrefs.edit().putBoolean(FAST_KEY_HYPER_ISLAND_ENABLED, enabled).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_HYPER_ISLAND_ENABLED] = enabled
        }
    }

    val hyperIslandShizukuStrategyFlow: Flow<String> = dataStore.data.map { prefs ->
        normalizeHyperIslandShizukuStrategy(prefs[KEY_HYPER_ISLAND_SHIZUKU_STRATEGY])
    }

    suspend fun getHyperIslandShizukuStrategy(): String = hyperIslandShizukuStrategyFlow.first()

    suspend fun setHyperIslandShizukuStrategy(strategy: String) {
        val normalized = normalizeHyperIslandShizukuStrategy(strategy)
        runCatching { fastPrefs.edit().putString(FAST_KEY_HYPER_ISLAND_SHIZUKU_STRATEGY, normalized).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_HYPER_ISLAND_SHIZUKU_STRATEGY] = normalized
        }
    }

    val hapticsEnabledFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_HAPTICS_ENABLED] ?: true
    }

    suspend fun isHapticsEnabled(): Boolean = hapticsEnabledFlow.first()

    suspend fun setHapticsEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_HAPTICS_ENABLED] = enabled
        }
    }

    val alarmRingTimeoutSecondsFlow: Flow<Int> = dataStore.data.map { prefs ->
        (prefs[KEY_ALARM_RING_TIMEOUT_SECONDS] ?: DEFAULT_ALARM_RING_TIMEOUT_SECONDS).coerceIn(30, 180)
    }

    suspend fun getAlarmRingTimeoutSeconds(): Int = alarmRingTimeoutSecondsFlow.first()

    suspend fun setAlarmRingTimeoutSeconds(seconds: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_ALARM_RING_TIMEOUT_SECONDS] = seconds.coerceIn(30, 180)
        }
    }

    val quickAddDefaultPresetFlow: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_QUICK_ADD_DEFAULT_PRESET] ?: QUICK_ADD_PRESET_IN_1_HOUR
    }

    suspend fun getQuickAddDefaultPreset(): String = quickAddDefaultPresetFlow.first()

    suspend fun setQuickAddDefaultPreset(preset: String) {
        runCatching { fastPrefs.edit().putString(FAST_KEY_QUICK_ADD_PRESET, preset).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_QUICK_ADD_DEFAULT_PRESET] = preset
        }
    }

    val defaultLeadRemindersFlow: Flow<List<Int>> = dataStore.data.map { prefs ->
        val raw = prefs[KEY_DEFAULT_LEAD_REMINDERS_JSON]
        if (raw.isNullOrBlank()) DEFAULT_LEAD_REMINDERS else TodoJson.decodeIntList(raw)
    }

    suspend fun getDefaultLeadReminders(): List<Int> = defaultLeadRemindersFlow.first()

    suspend fun setDefaultLeadReminders(minutes: List<Int>) {
        val cleaned = minutes.filter { it > 0 }.distinct().sortedDescending()
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_LEAD_REMINDERS_JSON] = TodoJson.encodeIntList(cleaned)
        }
    }

    val tileDefaultTimerTemplateIdFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_TILE_DEFAULT_TIMER_TEMPLATE_ID]?.ifBlank { null }
    }

    suspend fun getTileDefaultTimerTemplateId(): String? = tileDefaultTimerTemplateIdFlow.first()

    suspend fun setTileDefaultTimerTemplateId(taskId: String?) {
        dataStore.edit { prefs ->
            if (taskId.isNullOrBlank()) {
                prefs.remove(KEY_TILE_DEFAULT_TIMER_TEMPLATE_ID)
            } else {
                prefs[KEY_TILE_DEFAULT_TIMER_TEMPLATE_ID] = taskId
            }
        }
    }

    val todayWidgetShowCompletedFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_TODAY_WIDGET_SHOW_COMPLETED] ?: false
    }

    suspend fun setTodayWidgetShowCompleted(show: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_TODAY_WIDGET_SHOW_COMPLETED] = show }
    }

    val todayWidgetShowInboxFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_TODAY_WIDGET_SHOW_INBOX] ?: false
    }

    suspend fun setTodayWidgetShowInbox(show: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_TODAY_WIDGET_SHOW_INBOX] = show }
    }

    fun timerWidgetSelectedTemplateIdsFlow(appWidgetId: Int): Flow<List<String>> = dataStore.data.map { prefs ->
        val perWidgetKey = stringPreferencesKey("${KEY_TIMER_WIDGET_PREFIX}$appWidgetId")
        val raw = prefs[perWidgetKey] ?: prefs[KEY_TIMER_WIDGET_TEMPLATE_IDS_JSON]
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { TodoJson.json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        }
    }

    suspend fun getTimerWidgetSelectedTemplateIds(appWidgetId: Int): List<String> =
        timerWidgetSelectedTemplateIdsFlow(appWidgetId).first()

    suspend fun setTimerWidgetSelectedTemplateIds(appWidgetId: Int, ids: List<String>) {
        val encoded = TodoJson.json.encodeToString(ids.distinct())
        dataStore.edit { prefs ->
            if (appWidgetId == android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID) {
                prefs[KEY_TIMER_WIDGET_TEMPLATE_IDS_JSON] = encoded
            } else {
                // W2-09: Isolate per-appWidgetId selection; never overwrite global fallback for other widgets.
                val perWidgetKey = stringPreferencesKey("${KEY_TIMER_WIDGET_PREFIX}$appWidgetId")
                prefs[perWidgetKey] = encoded
            }
        }
    }

    suspend fun clearTimerWidgetSelectedTemplateIds(appWidgetId: Int) {
        if (appWidgetId == android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID) return
        val perWidgetKey = stringPreferencesKey("${KEY_TIMER_WIDGET_PREFIX}$appWidgetId")
        dataStore.edit { prefs -> prefs.remove(perWidgetKey) }
    }

    val timerWidgetSelectedTemplateIdsFlow: Flow<List<String>> = dataStore.data.map { prefs ->
        val raw = prefs[KEY_TIMER_WIDGET_TEMPLATE_IDS_JSON]
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { TodoJson.json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        }
    }

    suspend fun getTimerWidgetSelectedTemplateIds(): List<String> =
        timerWidgetSelectedTemplateIdsFlow.first()

    suspend fun setTimerWidgetSelectedTemplateIds(ids: List<String>) {
        dataStore.edit { prefs ->
            prefs[KEY_TIMER_WIDGET_TEMPLATE_IDS_JSON] = TodoJson.json.encodeToString(ids.distinct())
        }
    }

    val planSortOrderFlow: Flow<String> = dataStore.data.map { prefs ->
        prefs[KEY_PLAN_SORT_ORDER] ?: PLAN_SORT_NEXT_FIRE
    }

    suspend fun setPlanSortOrder(order: String) {
        dataStore.edit { prefs -> prefs[KEY_PLAN_SORT_ORDER] = order }
    }

    val reliabilityBannerDismissedAtMsFlow: Flow<Long> = dataStore.data.map { prefs ->
        prefs[KEY_RELIABILITY_BANNER_DISMISSED_AT_MS] ?: 0L
    }

    suspend fun setReliabilityBannerDismissedAtMs(atMs: Long) {
        dataStore.edit { prefs -> prefs[KEY_RELIABILITY_BANNER_DISMISSED_AT_MS] = atMs }
    }

    val lastStatusNotifAtMsFlow: Flow<Long> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_STATUS_NOTIF_AT_MS] ?: 0L
    }

    suspend fun getLastStatusNotifAtMs(): Long = lastStatusNotifAtMsFlow.first()

    suspend fun setLastStatusNotifAtMs(atMs: Long) {
        dataStore.edit { prefs -> prefs[KEY_LAST_STATUS_NOTIF_AT_MS] = atMs }
    }

    val hyperosAutostartConfirmedFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_HYPEROS_AUTOSTART_CONFIRMED] ?: false
    }

    suspend fun setHyperosAutostartConfirmed(confirmed: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_HYPEROS_AUTOSTART_CONFIRMED] = confirmed }
    }

    val hyperosLockscreenConfirmedFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_HYPEROS_LOCKSCREEN_CONFIRMED] ?: false
    }

    suspend fun setHyperosLockscreenConfirmed(confirmed: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_HYPEROS_LOCKSCREEN_CONFIRMED] = confirmed }
    }

    val hyperosBgPopupConfirmedFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_HYPEROS_BG_POPUP_CONFIRMED] ?: false
    }

    suspend fun setHyperosBgPopupConfirmed(confirmed: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_HYPEROS_BG_POPUP_CONFIRMED] = confirmed }
    }

    val lastTestReminderResultFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_TEST_REMINDER_RESULT]?.ifBlank { null }
    }

    suspend fun setLastTestReminderResult(result: String) {
        dataStore.edit { prefs -> prefs[KEY_LAST_TEST_REMINDER_RESULT] = result }
    }

    val lastLiveUpdatePromotedFlow: Flow<Boolean?> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_LIVE_UPDATE_PROMOTED]
    }

    val lastLiveUpdateDetailFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_LAST_LIVE_UPDATE_DETAIL]?.ifBlank { null }
    }

    suspend fun recordLiveUpdateCheck(promoted: Boolean, detail: String) {
        dataStore.edit { prefs ->
            prefs[KEY_LAST_LIVE_UPDATE_PROMOTED] = promoted
            prefs[KEY_LAST_LIVE_UPDATE_DETAIL] = detail
        }
    }

    val developerOptionsEnabledFlow: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEY_DEVELOPER_OPTIONS_ENABLED] ?: false
    }

    suspend fun setDeveloperOptionsEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_DEVELOPER_OPTIONS_ENABLED] = enabled }
    }

    // -------------------------------------------------------------------------
    // Default Reminder Settings
    // -------------------------------------------------------------------------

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
        runCatching { fastPrefs.edit().putString(FAST_KEY_DEFAULT_ACK_MODE, mode.wireName).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_ACK_MODE] = mode.wireName
        }
    }

    suspend fun setDefaultNagIntervalMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(1, 180)
        runCatching { fastPrefs.edit().putInt(FAST_KEY_DEFAULT_NAG_INTERVAL, clamped).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_NAG_INTERVAL] = clamped
        }
    }

    suspend fun setDefaultNagMaxCount(maxCount: Int) {
        val clamped = maxCount.coerceIn(0, 30)
        runCatching { fastPrefs.edit().putInt(FAST_KEY_DEFAULT_NAG_MAX_COUNT, clamped).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_NAG_MAX_COUNT] = clamped
        }
    }

    suspend fun setDefaultCalendarMode(mode: CalendarMode) {
        runCatching { fastPrefs.edit().putString(FAST_KEY_DEFAULT_CALENDAR_MODE, mode.wireName).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_DEFAULT_CALENDAR_MODE] = mode.wireName
        }
    }

    // -------------------------------------------------------------------------
    // v1.2 System DND Strategy, Alarm Ringtone & Timer Default Preferences
    // -------------------------------------------------------------------------

    val timerDefaultAckModeFlow: Flow<AckMode> = dataStore.data.map { prefs ->
        prefs[KEY_TIMER_DEFAULT_ACK_MODE]?.let {
            runCatching { AckMode.fromWireName(it) }.getOrNull()
        } ?: AckMode.CONFIRM
    }

    suspend fun getTimerDefaultAckMode(): AckMode = timerDefaultAckModeFlow.first()

    suspend fun setTimerDefaultAckMode(mode: AckMode) {
        runCatching { fastPrefs.edit().putString(FAST_KEY_TIMER_DEFAULT_ACK, mode.wireName).apply() }
        dataStore.edit { prefs ->
            prefs[KEY_TIMER_DEFAULT_ACK_MODE] = mode.wireName
        }
    }

    val alarmRingtoneUriFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_ALARM_RINGTONE_URI]?.ifBlank { null }
    }

    suspend fun getAlarmRingtoneUri(): String? = alarmRingtoneUriFlow.first()

    suspend fun setAlarmRingtoneUri(uri: String?) {
        dataStore.edit { prefs ->
            if (uri.isNullOrBlank()) {
                prefs.remove(KEY_ALARM_RINGTONE_URI)
            } else {
                prefs[KEY_ALARM_RINGTONE_URI] = uri.trim()
            }
        }
    }

    val dndStrategySettingsFlow: Flow<DndStrategySettings> = dataStore.data.map { prefs ->
        val rawThrottle = prefs[KEY_DND_CONFIRM_THROTTLE_MINUTES]
            ?: DndStrategySettings.DEFAULT_CONFIRM_THROTTLE_MINUTES
        DndStrategySettings(
            strategy = DndStrategy.fromWireName(prefs[KEY_DND_STRATEGY]),
            confirmMode = DndConfirmMode.fromWireName(prefs[KEY_DND_CONFIRM_MODE]),
            confirmThrottleMinutes = if (rawThrottle <= 0) 0 else rawThrottle.coerceIn(5, 120),
            timerDoneMode = DndTimerDoneMode.fromWireName(prefs[KEY_DND_TIMER_DONE_MODE]),
            digestOnDndEndEnabled = prefs[KEY_DND_DIGEST_ENABLED] ?: true,
            confirmNoAlarmClock = prefs[KEY_CONFIRM_NO_ALARM_CLOCK] ?: false,
        )
    }

    suspend fun getDndStrategySettings(): DndStrategySettings = dndStrategySettingsFlow.first()

    suspend fun setDndStrategy(strategy: DndStrategy) {
        dataStore.edit { prefs -> prefs[KEY_DND_STRATEGY] = strategy.wireName }
    }

    suspend fun setDndConfirmMode(mode: DndConfirmMode) {
        dataStore.edit { prefs -> prefs[KEY_DND_CONFIRM_MODE] = mode.wireName }
    }

    suspend fun setDndConfirmThrottleMinutes(minutes: Int) {
        val normalized = if (minutes <= 0) 0 else minutes.coerceIn(5, 120)
        dataStore.edit { prefs -> prefs[KEY_DND_CONFIRM_THROTTLE_MINUTES] = normalized }
    }

    suspend fun setDndTimerDoneMode(mode: DndTimerDoneMode) {
        dataStore.edit { prefs -> prefs[KEY_DND_TIMER_DONE_MODE] = mode.wireName }
    }

    suspend fun setDndDigestEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[KEY_DND_DIGEST_ENABLED] = enabled }
    }

    suspend fun setConfirmNoAlarmClock(noAlarmClock: Boolean) {
        runCatching { fastPrefs.edit().putBoolean(FAST_KEY_CONFIRM_NO_ALARM_CLOCK, noAlarmClock).apply() }
        dataStore.edit { prefs -> prefs[KEY_CONFIRM_NO_ALARM_CLOCK] = noAlarmClock }
    }

    val dndBannerDismissedDateIsoFlow: Flow<String?> = dataStore.data.map { prefs ->
        prefs[KEY_DND_BANNER_DISMISSED_DATE_ISO]?.ifBlank { null }
    }

    suspend fun setDndBannerDismissedDateIso(dateIso: String) {
        dataStore.edit { prefs -> prefs[KEY_DND_BANNER_DISMISSED_DATE_ISO] = dateIso.trim() }
    }

    val dndContinuousStartMsFlow: Flow<Long> = dataStore.data.map { prefs ->
        prefs[KEY_DND_CONTINUOUS_START_MS] ?: 0L
    }

    suspend fun getDndContinuousStartMs(): Long = dndContinuousStartMsFlow.first()

    suspend fun setDndContinuousStartMs(startMs: Long) {
        dataStore.edit { prefs -> prefs[KEY_DND_CONTINUOUS_START_MS] = startMs }
    }

    // -------------------------------------------------------------------------
    // M3 / v1.1: Quiet Hours (Multi-window), Daily Digest & Calendar Preferences
    // -------------------------------------------------------------------------

    val quietHoursPolicyFlow: Flow<QuietHoursPolicy> = dataStore.data.map { prefs ->
        val extraRaw = prefs[KEY_QUIET_HOURS_EXTRA_WINDOWS_JSON]
        val extraWindows = if (extraRaw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { TodoJson.json.decodeFromString<List<QuietHoursWindow>>(extraRaw) }
                .getOrDefault(emptyList())
        }
        QuietHoursPolicy(
            enabled = prefs[KEY_QUIET_HOURS_ENABLED] ?: false,
            startMinutes = (prefs[KEY_QUIET_HOURS_START_MINUTES] ?: QuietHoursPolicy.DEFAULT_START_MINUTES)
                .coerceIn(0, 1439),
            endMinutes = (prefs[KEY_QUIET_HOURS_END_MINUTES] ?: QuietHoursPolicy.DEFAULT_END_MINUTES)
                .coerceIn(0, 1439),
            allowAlarmBypass = prefs[KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS] ?: true,
            extraWindows = extraWindows,
        )
    }

    suspend fun getQuietHoursPolicy(): QuietHoursPolicy = quietHoursPolicyFlow.first()

    suspend fun setQuietHoursPolicy(policy: QuietHoursPolicy) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_ENABLED] = policy.enabled
            prefs[KEY_QUIET_HOURS_START_MINUTES] = policy.startMinutes.coerceIn(0, 1439)
            prefs[KEY_QUIET_HOURS_END_MINUTES] = policy.endMinutes.coerceIn(0, 1439)
            prefs[KEY_QUIET_HOURS_ALLOW_ALARM_BYPASS] = policy.allowAlarmBypass
            prefs[KEY_QUIET_HOURS_EXTRA_WINDOWS_JSON] = TodoJson.json.encodeToString(policy.extraWindows)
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

    suspend fun setQuietHoursExtraWindows(windows: List<QuietHoursWindow>) {
        dataStore.edit { prefs ->
            prefs[KEY_QUIET_HOURS_EXTRA_WINDOWS_JSON] = TodoJson.json.encodeToString(windows)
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
        dataStore.edit { prefs ->
            prefs[KEY_LAST_PING_ENDPOINT] = trimmed
        }
    }

    // -------------------------------------------------------------------------
    // HyperOS 4 Physical AI Key Shortcuts (Device-Local, NEVER Synced)
    // -------------------------------------------------------------------------

    val aiKeyConfigFlow: Flow<AiKeyConfig> = dataStore.data.map { prefs ->
        val raw = prefs[KEY_AI_KEY_CONFIG_JSON]
        if (raw.isNullOrBlank()) {
            AiKeyConfig()
        } else {
            runCatching { AiKeyJson.decodeFromString<AiKeyConfig>(raw).normalized() }
                .getOrDefault(AiKeyConfig())
        }
    }

    suspend fun getAiKeyConfig(): AiKeyConfig = aiKeyConfigFlow.first()

    suspend fun setAiKeyConfig(config: AiKeyConfig) {
        val normalized = config.normalized()
        dataStore.edit { prefs ->
            prefs[KEY_AI_KEY_CONFIG_JSON] = AiKeyJson.encodeToString(normalized)
        }
    }

    companion object {
        const val THEME_MODE_SYSTEM = "system"
        const val THEME_MODE_LIGHT = "light"
        const val THEME_MODE_DARK = "dark"

        const val LOCKSCREEN_PRIVACY_PUBLIC = "public"
        const val LOCKSCREEN_PRIVACY_PRIVATE = "private"
        const val LOCKSCREEN_PRIVACY_SECRET = "secret"

        const val QUICK_ADD_PRESET_IN_10_MIN = "in_10_min"
        const val QUICK_ADD_PRESET_IN_1_HOUR = "in_1_hour"
        const val QUICK_ADD_PRESET_TONIGHT = "tonight"
        const val QUICK_ADD_PRESET_TOMORROW_9 = "tomorrow_9"
        const val QUICK_ADD_PRESET_INBOX = "inbox"

        const val PLAN_SORT_NEXT_FIRE = "next_fire"
        const val PLAN_SORT_CREATED = "created"
        const val PLAN_SORT_TITLE = "title"
        const val PLAN_SORT_TRIGGER_TYPE = "trigger_type"

        const val CURRENT_ONBOARDING_VERSION = 1
        const val DEFAULT_ALARM_RING_TIMEOUT_SECONDS = 60
        val DEFAULT_LEAD_REMINDERS = listOf(1440, 120)

        // S-11: No hardcoded developer LAN IP.
        const val DEFAULT_PING_ENDPOINT = ""

        private const val FAST_PREFS_NAME = "todo_fast_boot_prefs"
        private const val FAST_KEY_THEME_MODE = "theme_mode"
        private const val FAST_KEY_DEFAULT_ACK_MODE = "default_ack_mode"
        private const val FAST_KEY_DEFAULT_NAG_INTERVAL = "default_nag_interval"
        private const val FAST_KEY_DEFAULT_NAG_MAX_COUNT = "default_nag_max_count"
        private const val FAST_KEY_DEFAULT_CALENDAR_MODE = "default_calendar_mode"
        private const val FAST_KEY_QUICK_ADD_PRESET = "quick_add_preset"
        private const val FAST_KEY_LOCKSCREEN_PRIVACY = "lockscreen_privacy"
        const val LIVE_DISPLAY_MODE_ISLAND_ONLY = "island_only"
        const val LIVE_DISPLAY_MODE_COEXIST = "coexist"
        const val LIVE_DISPLAY_MODE_NATIVE = "native"
        const val LIVE_DISPLAY_MODE_CUSTOM = "custom"

        const val HYPER_ISLAND_STRATEGY_TRANSIENT = "transient"
        const val HYPER_ISLAND_STRATEGY_ACTIVE_SESSION = "active_session"

        private const val FAST_KEY_TIMER_DEFAULT_ACK = "timer_default_ack"
        private const val FAST_KEY_CONFIRM_NO_ALARM_CLOCK = "confirm_no_alarm_clock"
        private const val FAST_KEY_LIVE_UPDATE_CAPSULE = "live_update_capsule"
        private const val FAST_KEY_LIVE_DISPLAY_MODE = "live_display_mode"
        private const val FAST_KEY_HYPER_ISLAND_ENABLED = "hyper_island_enabled"
        private const val FAST_KEY_HYPER_ISLAND_SHIZUKU_STRATEGY = "hyper_island_shizuku_strategy"
        private const val FAST_KEY_XMSF_BLOCKED_BY_APP = "xmsf_blocked_by_app"
        private const val FAST_KEY_WIDGET_PREVIEW_VERSION = "widget_preview_version"
        private const val FAST_KEY_LAST_WIDGET_SYNC_EPOCH_DAY = "last_widget_sync_epoch_day"
        private const val KEY_TIMER_WIDGET_PREFIX = "timer_widget_template_ids_json_"

        fun normalizeThemeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            THEME_MODE_LIGHT -> THEME_MODE_LIGHT
            THEME_MODE_DARK -> THEME_MODE_DARK
            else -> THEME_MODE_SYSTEM
        }

        fun normalizeLockscreenPrivacy(raw: String?): String = when (raw?.trim()?.lowercase()) {
            LOCKSCREEN_PRIVACY_PRIVATE -> LOCKSCREEN_PRIVACY_PRIVATE
            LOCKSCREEN_PRIVACY_SECRET -> LOCKSCREEN_PRIVACY_SECRET
            else -> LOCKSCREEN_PRIVACY_PUBLIC
        }

        fun normalizeLiveDisplayMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
            LIVE_DISPLAY_MODE_ISLAND_ONLY -> LIVE_DISPLAY_MODE_ISLAND_ONLY
            LIVE_DISPLAY_MODE_COEXIST -> LIVE_DISPLAY_MODE_COEXIST
            LIVE_DISPLAY_MODE_CUSTOM -> LIVE_DISPLAY_MODE_CUSTOM
            else -> LIVE_DISPLAY_MODE_NATIVE
        }

        fun resolveLiveDisplayMode(rawMode: String?, legacyCapsuleEnabled: Boolean?): String = when {
            !rawMode.isNullOrBlank() -> normalizeLiveDisplayMode(rawMode)
            legacyCapsuleEnabled == false -> LIVE_DISPLAY_MODE_CUSTOM
            else -> LIVE_DISPLAY_MODE_NATIVE
        }

        fun normalizeHyperIslandShizukuStrategy(raw: String?): String = when (raw?.trim()?.lowercase()) {
            HYPER_ISLAND_STRATEGY_ACTIVE_SESSION -> HYPER_ISLAND_STRATEGY_ACTIVE_SESSION
            else -> HYPER_ISLAND_STRATEGY_TRANSIENT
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
        private val KEY_QUIET_HOURS_EXTRA_WINDOWS_JSON = stringPreferencesKey("quiet_hours_extra_windows_json")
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

        private val KEY_ONBOARDING_VERSION = intPreferencesKey("onboarding_version")
        private val KEY_V2_CHANNELS_NOTICE_PENDING = booleanPreferencesKey("v2_channels_notice_pending")
        private val KEY_LOCKSCREEN_PRIVACY_MODE = stringPreferencesKey("lockscreen_privacy_mode")
        private val KEY_LIVE_UPDATE_CAPSULE_ENABLED = booleanPreferencesKey("live_update_capsule_enabled")
        private val KEY_LIVE_DISPLAY_MODE = stringPreferencesKey("live_display_mode")
        private val KEY_HYPER_ISLAND_ENABLED = booleanPreferencesKey("hyper_island_enabled")
        private val KEY_HYPER_ISLAND_SHIZUKU_STRATEGY = stringPreferencesKey("hyper_island_shizuku_strategy")
        private val KEY_HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        private val KEY_ALARM_RING_TIMEOUT_SECONDS = intPreferencesKey("alarm_ring_timeout_seconds")
        private val KEY_QUICK_ADD_DEFAULT_PRESET = stringPreferencesKey("quick_add_default_preset")
        private val KEY_DEFAULT_LEAD_REMINDERS_JSON = stringPreferencesKey("default_lead_reminders_json")
        private val KEY_TILE_DEFAULT_TIMER_TEMPLATE_ID = stringPreferencesKey("tile_default_timer_template_id")
        private val KEY_TODAY_WIDGET_SHOW_COMPLETED = booleanPreferencesKey("today_widget_show_completed")
        private val KEY_TODAY_WIDGET_SHOW_INBOX = booleanPreferencesKey("today_widget_show_inbox")
        private val KEY_TIMER_WIDGET_TEMPLATE_IDS_JSON = stringPreferencesKey("timer_widget_template_ids_json")
        private val KEY_PLAN_SORT_ORDER = stringPreferencesKey("plan_sort_order")
        private val KEY_RELIABILITY_BANNER_DISMISSED_AT_MS = longPreferencesKey("reliability_banner_dismissed_at_ms")
        private val KEY_LAST_STATUS_NOTIF_AT_MS = longPreferencesKey("last_status_notif_at_ms")
        private val KEY_HYPEROS_AUTOSTART_CONFIRMED = booleanPreferencesKey("hyperos_autostart_confirmed")
        private val KEY_HYPEROS_LOCKSCREEN_CONFIRMED = booleanPreferencesKey("hyperos_lockscreen_confirmed")
        private val KEY_HYPEROS_BG_POPUP_CONFIRMED = booleanPreferencesKey("hyperos_bg_popup_confirmed")
        private val KEY_LAST_TEST_REMINDER_RESULT = stringPreferencesKey("last_test_reminder_result")
        private val KEY_LAST_LIVE_UPDATE_PROMOTED = booleanPreferencesKey("last_live_update_promoted")
        private val KEY_LAST_LIVE_UPDATE_DETAIL = stringPreferencesKey("last_live_update_detail")
        private val KEY_DEVELOPER_OPTIONS_ENABLED = booleanPreferencesKey("developer_options_enabled")
        private val KEY_TIMER_DEFAULT_ACK_MODE = stringPreferencesKey("timer_default_ack_mode")
        private val KEY_ALARM_RINGTONE_URI = stringPreferencesKey("alarm_ringtone_uri")
        private val KEY_DND_STRATEGY = stringPreferencesKey("dnd_strategy")
        private val KEY_DND_CONFIRM_MODE = stringPreferencesKey("dnd_confirm_mode")
        private val KEY_DND_CONFIRM_THROTTLE_MINUTES = intPreferencesKey("dnd_confirm_throttle_minutes")
        private val KEY_DND_TIMER_DONE_MODE = stringPreferencesKey("dnd_timer_done_mode")
        private val KEY_DND_DIGEST_ENABLED = booleanPreferencesKey("dnd_digest_enabled")
        private val KEY_CONFIRM_NO_ALARM_CLOCK = booleanPreferencesKey("confirm_no_alarm_clock")
        private val KEY_DND_BANNER_DISMISSED_DATE_ISO = stringPreferencesKey("dnd_banner_dismissed_date_iso")
        private val KEY_DND_CONTINUOUS_START_MS = longPreferencesKey("dnd_continuous_start_ms")
        private val KEY_AI_KEY_CONFIG_JSON = stringPreferencesKey("ai_key_config_json")
    }
}
