package com.todoassistant.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.todoassistant.BuildConfig
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Pure native [AppWidgetManager] updater for all 5 home screen widget receivers.
 *
 * Replaces Jetpack Glance + WorkManager `SessionWorker` (which held ~45s Partial WakeLocks on every
 * update) with direct <30ms Room snapshot reads -> native XML [android.widget.RemoteViews] pushes.
 */
@Singleton
class WidgetUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepositoryProvider: Provider<TodoRepository>,
    private val preferencesRepositoryProvider: Provider<DevicePreferencesRepository>,
    private val systemDndMonitorProvider: Provider<SystemDndMonitor>,
) {
    private fun appWidgetManager(): AppWidgetManager = AppWidgetManager.getInstance(context)

    private fun isUserUnlocked(): Boolean =
        context.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    private fun idsFor(providerClass: Class<out AppWidgetProvider>): IntArray =
        runCatching {
            appWidgetManager().getAppWidgetIds(ComponentName(context, providerClass))
        }.getOrDefault(IntArray(0))

    fun hasAnyPinnedWidgets(): Boolean {
        return TODAY_RECEIVERS.any { idsFor(it.receiverClass).isNotEmpty() } ||
            idsFor(TimerShortcutsWidgetReceiver::class.java).isNotEmpty() ||
            idsFor(QuickAddWidgetReceiver::class.java).isNotEmpty()
    }

    suspend fun updateAllWidgets() = withContext(Dispatchers.IO) {
        updateTodayWidgetsInternal(receiverFilter = null, specificIds = null)
        updateTimerWidgetsInternal(specificIds = null)
        updateQuickAddWidgetsInternal(specificIds = null)
    }

    /**
     * Lightweight refresh for active countdown ticks (skips static QuickAdd widgets).
     */
    suspend fun updateActiveTimerWidgets() = withContext(Dispatchers.IO) {
        updateTimerWidgetsInternal(specificIds = null)
        updateTodayWidgetsInternal(receiverFilter = null, specificIds = null)
    }

    suspend fun updateTodayWidgets(
        receiverClass: Class<out AppWidgetProvider>? = null,
        appWidgetIds: IntArray? = null,
    ) = withContext(Dispatchers.IO) {
        updateTodayWidgetsInternal(receiverFilter = receiverClass, specificIds = appWidgetIds)
    }

    suspend fun updateTimerWidgets(appWidgetIds: IntArray? = null) = withContext(Dispatchers.IO) {
        updateTimerWidgetsInternal(specificIds = appWidgetIds)
    }

    suspend fun updateQuickAddWidgets(appWidgetIds: IntArray? = null) = withContext(Dispatchers.IO) {
        updateQuickAddWidgetsInternal(specificIds = appWidgetIds)
    }

    private suspend fun updateTodayWidgetsInternal(
        receiverFilter: Class<out AppWidgetProvider>?,
        specificIds: IntArray?,
    ) {
        val manager = appWidgetManager()
        val targets = TODAY_RECEIVERS.mapNotNull { spec ->
            if (receiverFilter != null && spec.receiverClass != receiverFilter) return@mapNotNull null
            val ids = if (specificIds != null && receiverFilter != null) {
                specificIds
            } else {
                idsFor(spec.receiverClass)
            }
            if (ids.isEmpty()) null else spec to ids
        }
        if (targets.isEmpty()) return

        if (!isUserUnlocked()) {
            val lockedRv = WidgetThemeSpec.buildLockedPlaceholder(context, "解锁后显示待办")
            for ((_, ids) in targets) {
                for (id in ids) {
                    runCatching { manager.updateAppWidget(id, lockedRv) }
                }
            }
            return
        }

        runCatching {
            val repo = todoRepositoryProvider.get()
            val prefsRepo = preferencesRepositoryProvider.get()
            val dndMonitor = systemDndMonitorProvider.get()

            val zoneId = ZoneId.systemDefault()
            val nowMs = System.currentTimeMillis()
            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            val snapshot = repo.observeTodayWidgetSnapshot(zoneId, today).first()
            val showCompleted = runCatching { prefsRepo.todayWidgetShowCompletedFlow.first() }.getOrDefault(false)
            val showInbox = runCatching { prefsRepo.todayWidgetShowInboxFlow.first() }.getOrDefault(false)
            val themeMode = prefsRepo.cachedThemeMode
            val dnd = dndMonitor.readSnapshot()
            val renderNowMs = maxOf(snapshot.generatedAtMs, nowMs)
            val solarHeader = TodoFormatting.formatSolarHeader(today)
            val lunarShort = TodoFormatting.formatLunarMonthDay(today)

            for ((spec, ids) in targets) {
                for (appWidgetId in ids) {
                    val rv = TodayTasksWidget.buildForWidget(
                        context = context,
                        manager = manager,
                        appWidgetId = appWidgetId,
                        defaultWidthDp = spec.defaultWidthDp,
                        defaultHeightDp = spec.defaultHeightDp,
                        solarHeader = solarHeader,
                        lunarShort = lunarShort,
                        snapshot = snapshot,
                        dnd = dnd,
                        nowMs = renderNowMs,
                        zoneId = zoneId,
                        showCompleted = showCompleted,
                        showInbox = showInbox,
                        themeMode = themeMode,
                    )
                    manager.updateAppWidget(appWidgetId, rv)
                }
            }
            prefsRepo.setLastWidgetSyncEpochDay(today.toEpochDay())
        }.onFailure { err ->
            Log.w(TAG, "TODAY_WIDGET_UPDATE_ERROR err=${err.message}")
        }
    }

    private suspend fun updateTimerWidgetsInternal(specificIds: IntArray?) {
        val manager = appWidgetManager()
        val ids = specificIds ?: idsFor(TimerShortcutsWidgetReceiver::class.java)
        if (ids.isEmpty()) return

        if (!isUserUnlocked()) {
            val lockedRv = WidgetThemeSpec.buildLockedPlaceholder(context, "解锁后显示计时")
            for (id in ids) {
                runCatching { manager.updateAppWidget(id, lockedRv) }
            }
            return
        }

        runCatching {
            val repo = todoRepositoryProvider.get()
            val prefsRepo = preferencesRepositoryProvider.get()
            val snapshot = repo.observeTimerWidgetSnapshot().first()
            val themeMode = prefsRepo.cachedThemeMode
            val zoneId = ZoneId.systemDefault()
            val nowMs = maxOf(snapshot.generatedAtMs, System.currentTimeMillis())

            for (appWidgetId in ids) {
                val configuredIds = runCatching {
                    prefsRepo.getTimerWidgetSelectedTemplateIds(appWidgetId)
                }.getOrDefault(emptyList())
                val rv = TimerWidget.buildForWidget(
                    context = context,
                    manager = manager,
                    appWidgetId = appWidgetId,
                    snapshot = snapshot,
                    configuredIds = configuredIds,
                    nowMs = nowMs,
                    zoneId = zoneId,
                    themeMode = themeMode,
                )
                manager.updateAppWidget(appWidgetId, rv)
            }
        }.onFailure { err ->
            Log.w(TAG, "TIMER_WIDGET_UPDATE_ERROR err=${err.message}")
        }
    }

    private fun updateQuickAddWidgetsInternal(specificIds: IntArray?) {
        val manager = appWidgetManager()
        val ids = specificIds ?: idsFor(QuickAddWidgetReceiver::class.java)
        if (ids.isEmpty()) return

        runCatching {
            val themeMode = if (isUserUnlocked()) {
                preferencesRepositoryProvider.get().cachedThemeMode
            } else {
                DevicePreferencesRepository.THEME_MODE_SYSTEM
            }
            for (appWidgetId in ids) {
                val rv = QuickAddWidget.buildForWidget(
                    context = context,
                    manager = manager,
                    appWidgetId = appWidgetId,
                    themeMode = themeMode,
                )
                manager.updateAppWidget(appWidgetId, rv)
            }
        }.onFailure { err ->
            Log.w(TAG, "QUICKADD_WIDGET_UPDATE_ERROR err=${err.message}")
        }
    }

    /**
     * Registers native Android 15+ (API 35+) dynamic widget picker previews once per app version,
     * eliminating redundant cold-start preview regeneration storms.
     */
    suspend fun registerWidgetPreviews(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@withContext
        if (!isUserUnlocked()) return@withContext
        val prefsRepo = preferencesRepositoryProvider.get()
        if (!force && prefsRepo.lastWidgetPreviewVersionCode == BuildConfig.VERSION_CODE) {
            return@withContext
        }

        val manager = appWidgetManager()
        val category = AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN
        val themeMode = prefsRepo.cachedThemeMode
        var anySucceeded = false

        val entries = listOf(
            TodayTasksWidgetReceiver::class.java to TodayTasksWidget.buildPreviewRemoteViews(context, themeMode = themeMode),
            TodayTasksStack2x2WidgetReceiver::class.java to TodayTasksWidget.buildPreviewRemoteViews(context, compact2x2 = true, themeMode = themeMode),
            TodayTasksStack4x2WidgetReceiver::class.java to TodayTasksWidget.buildPreviewRemoteViews(context, medium4x2 = true, themeMode = themeMode),
            TimerShortcutsWidgetReceiver::class.java to TimerWidget.buildPreviewRemoteViews(context, themeMode = themeMode),
            QuickAddWidgetReceiver::class.java to QuickAddWidget.buildPreviewRemoteViews(context, themeMode = themeMode),
        )
        for ((receiverClass, previewRv) in entries) {
            runCatching {
                manager.setWidgetPreview(ComponentName(context, receiverClass), category, previewRv)
                anySucceeded = true
            }.onFailure { err ->
                Log.w(TAG, "WIDGET_PREVIEW_ERROR receiver=${receiverClass.simpleName} err=${err.message}")
            }
        }
        if (anySucceeded) {
            prefsRepo.setLastWidgetPreviewVersionCode(BuildConfig.VERSION_CODE)
        }
    }

    private data class TodayReceiverSpec(
        val receiverClass: Class<out AppWidgetProvider>,
        val defaultWidthDp: Float,
        val defaultHeightDp: Float,
    )

    companion object {
        private const val TAG = "TodoWidgets"

        private val TODAY_RECEIVERS = listOf(
            TodayReceiverSpec(TodayTasksWidgetReceiver::class.java, 240f, 240f),
            TodayReceiverSpec(TodayTasksStack2x2WidgetReceiver::class.java, 160f, 160f),
            TodayReceiverSpec(TodayTasksStack4x2WidgetReceiver::class.java, 320f, 160f),
        )
    }
}
