package com.todoassistant.calendar

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.CalendarEventMappingDao
import com.todoassistant.data.local.CalendarEventMappingEntity
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.CalendarMode
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

data class CalendarSyncResult(
    val permissionGranted: Boolean,
    val enabled: Boolean,
    val created: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    val unchanged: Int = 0,
    val totalMapped: Int = 0,
    val error: String? = null,
)

/**
 * Maps active TodoAssistant occurrences into a dedicated local Android system calendar
 * via `CalendarContract` (no Google/cloud calendar pollution; supports `DISPLAY` vs `REMIND`).
 */
@Singleton
class CalendarSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val mappingDao: CalendarEventMappingDao,
    private val preferencesRepository: DevicePreferencesRepository,
) {
    private val syncMutex = Mutex()

    fun hasCalendarPermissions(): Boolean {
        val readGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR,
        ) == PackageManager.PERMISSION_GRANTED
        val writeGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_CALENDAR,
        ) == PackageManager.PERMISSION_GRANTED
        return readGranted && writeGranted
    }

    fun observeMappedCount(): Flow<Int> = mappingDao.observeCount()

    suspend fun syncAllToCalendar(nowMs: Long = System.currentTimeMillis()): CalendarSyncResult =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                val enabled = preferencesRepository.isCalendarSyncEnabled()
                if (!hasCalendarPermissions()) {
                    val count = mappingDao.getCount()
                    Log.i(
                        AlarmConstants.CALENDAR_LOG_TAG,
                        "CALENDAR_SYNC_SKIPPED reason=missing_permission mapped=$count",
                    )
                    return@withLock CalendarSyncResult(
                        permissionGranted = false,
                        enabled = enabled,
                        totalMapped = count,
                    )
                }

                if (!enabled) {
                    val count = mappingDao.getCount()
                    Log.i(
                        AlarmConstants.CALENDAR_LOG_TAG,
                        "CALENDAR_SYNC_SKIPPED reason=disabled mapped=$count",
                    )
                    return@withLock CalendarSyncResult(
                        permissionGranted = true,
                        enabled = false,
                        totalMapped = count,
                    )
                }

                val calendarId = ensureDedicatedCalendarId()
                if (calendarId == null) {
                    val count = mappingDao.getCount()
                    Log.w(
                        AlarmConstants.CALENDAR_LOG_TAG,
                        "CALENDAR_SYNC_FAILED reason=calendar_unavailable mapped=$count",
                    )
                    return@withLock CalendarSyncResult(
                        permissionGranted = true,
                        enabled = true,
                        totalMapped = count,
                        error = "无法访问或创建本地系统日历",
                    )
                }

                val horizonMs = nowMs + SYNC_HORIZON_DAYS * TodoRepository.DAY_MS
                val candidates = todoRepository.getCalendarSyncCandidates(horizonMs)
                val candidateById = candidates.associateBy { it.occurrence.id }
                val existingMappings = mappingDao.getAll().associateBy { it.occurrenceId }
                val liveEventIds = queryLiveEventIds(calendarId)

                var created = 0
                var updated = 0
                var deleted = 0
                var unchanged = 0

                // 1. Delete stale mappings whose occurrences are now done/skipped/deleted/archived/OFF
                // or outside the active candidate set.
                for ((occId, mapping) in existingMappings) {
                    if (occId !in candidateById) {
                        deleteCalendarEventSafe(mapping.calendarEventId)
                        mappingDao.deleteByOccurrenceId(occId)
                        deleted += 1
                    }
                }

                // 2. Create or update active candidates with hash-based change detection.
                for (item in candidates) {
                    val occ = item.occurrence
                    val task = item.task
                    val startMs = occ.snoozeUntilMs ?: occ.scheduledAtMs ?: continue
                    val endMs = startMs + DEFAULT_EVENT_DURATION_MS
                    val timezone = task.timezone.ifBlank { ZoneId.systemDefault().id }
                    val contentHash = computeContentHash(
                        title = task.title,
                        notes = task.notes,
                        startMs = startMs,
                        endMs = endMs,
                        calendarMode = task.calendarMode,
                        timezone = timezone,
                    )

                    val existing = existingMappings[occ.id]
                    val existsInProvider = existing != null &&
                        existing.calendarId == calendarId &&
                        existing.calendarEventId in liveEventIds

                    if (existsInProvider && existing.syncedHash == contentHash) {
                        unchanged += 1
                        continue
                    }

                    val eventValues = ContentValues().apply {
                        put(CalendarContract.Events.CALENDAR_ID, calendarId)
                        put(CalendarContract.Events.TITLE, task.title)
                        put(CalendarContract.Events.DESCRIPTION, task.notes)
                        put(CalendarContract.Events.DTSTART, startMs)
                        put(CalendarContract.Events.DTEND, endMs)
                        put(CalendarContract.Events.EVENT_TIMEZONE, timezone)
                        put(CalendarContract.Events.HAS_ALARM, if (task.calendarMode == CalendarMode.REMIND) 1 else 0)
                        put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CONFIRMED)
                    }

                    if (existsInProvider) {
                        val eventId = existing.calendarEventId
                        val updatedRows = runCatching {
                            val eventUri = asSyncAdapter(
                                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
                            )
                            context.contentResolver.update(eventUri, eventValues, null, null)
                        }.onFailure { err ->
                            Log.w(
                                AlarmConstants.CALENDAR_LOG_TAG,
                                "CALENDAR_EVENT_UPDATE_ERROR occId=${occ.id} eventId=$eventId err=${err.message}",
                            )
                        }.getOrDefault(0)

                        if (updatedRows > 0) {
                            syncEventReminders(eventId, task.calendarMode)
                            mappingDao.upsert(
                                CalendarEventMappingEntity(
                                    occurrenceId = occ.id,
                                    calendarId = calendarId,
                                    calendarEventId = eventId,
                                    syncedHash = contentHash,
                                    calendarMode = task.calendarMode.wireName,
                                    updatedAtMs = nowMs,
                                ),
                            )
                            updated += 1
                            continue
                        }
                    }

                    // Insert fresh event (either brand new, or previous calendar/event disappeared).
                    if (existing != null && existing.calendarId != calendarId) {
                        deleteCalendarEventSafe(existing.calendarEventId)
                    }
                    val insertedEventId = runCatching {
                        val insertedUri = context.contentResolver.insert(
                            asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                            eventValues,
                        ) ?: return@runCatching null
                        val parsed = ContentUris.parseId(insertedUri)
                        if (parsed > 0L) parsed else null
                    }.onFailure { err ->
                        Log.w(
                            AlarmConstants.CALENDAR_LOG_TAG,
                            "CALENDAR_EVENT_INSERT_ERROR occId=${occ.id} err=${err.message}",
                        )
                    }.getOrNull()

                    if (insertedEventId != null) {
                        syncEventReminders(insertedEventId, task.calendarMode)
                        mappingDao.upsert(
                            CalendarEventMappingEntity(
                                occurrenceId = occ.id,
                                calendarId = calendarId,
                                calendarEventId = insertedEventId,
                                syncedHash = contentHash,
                                calendarMode = task.calendarMode.wireName,
                                updatedAtMs = nowMs,
                            ),
                        )
                        created += 1
                    }
                }

                val totalMapped = mappingDao.getCount()
                Log.i(
                    AlarmConstants.CALENDAR_LOG_TAG,
                    "CALENDAR_SYNC_DONE calId=$calendarId created=$created updated=$updated deleted=$deleted unchanged=$unchanged totalMapped=$totalMapped",
                )
                CalendarSyncResult(
                    permissionGranted = true,
                    enabled = true,
                    created = created,
                    updated = updated,
                    deleted = deleted,
                    unchanged = unchanged,
                    totalMapped = totalMapped,
                )
            }
        }

    suspend fun clearAllCalendarEvents(): CalendarSyncResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val enabled = preferencesRepository.isCalendarSyncEnabled()
            val hasPerm = hasCalendarPermissions()
            val existing = mappingDao.getAll()
            var deleted = 0

            if (hasPerm) {
                for (mapping in existing) {
                    if (deleteCalendarEventSafe(mapping.calendarEventId)) {
                        deleted += 1
                    }
                }
                // Also clean up any orphaned events in our dedicated calendar.
                findDedicatedCalendarId()?.let { calId ->
                    runCatching {
                        val extraDeleted = context.contentResolver.delete(
                            asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                            "${CalendarContract.Events.CALENDAR_ID} = ?",
                            arrayOf(calId.toString()),
                        )
                        if (extraDeleted > 0) {
                            deleted += extraDeleted
                        }
                    }.onFailure { err ->
                        Log.w(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_CLEAR_ORPHANS_ERROR err=${err.message}")
                    }
                }
            }

            mappingDao.deleteAll()
            Log.i(
                AlarmConstants.CALENDAR_LOG_TAG,
                "CALENDAR_CLEAR_DONE permission=$hasPerm deleted=$deleted",
            )
            CalendarSyncResult(
                permissionGranted = hasPerm,
                enabled = enabled,
                deleted = deleted,
                totalMapped = 0,
            )
        }
    }

    private fun ensureDedicatedCalendarId(): Long? {
        findDedicatedCalendarId()?.let { return it }

        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT_NAME)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(CalendarContract.Calendars.NAME, CALENDAR_INTERNAL_NAME)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CALENDAR_DISPLAY_NAME)
            put(CalendarContract.Calendars.CALENDAR_COLOR, CALENDAR_COLOR)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, ACCOUNT_NAME)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
            put(
                CalendarContract.Calendars.ALLOWED_REMINDERS,
                "${CalendarContract.Reminders.METHOD_DEFAULT},${CalendarContract.Reminders.METHOD_ALERT}",
            )
        }

        return runCatching {
            val uri = context.contentResolver.insert(
                asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                values,
            ) ?: return@runCatching null
            val id = ContentUris.parseId(uri)
            if (id > 0L) {
                Log.i(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_CREATED id=$id displayName=$CALENDAR_DISPLAY_NAME")
                id
            } else {
                null
            }
        }.onFailure { err ->
            Log.e(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_CREATE_FAILED err=${err.message}", err)
        }.getOrNull()
    }

    private fun findDedicatedCalendarId(): Long? = runCatching {
        val projection = arrayOf(CalendarContract.Calendars._ID)
        val selection = "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?"
        val args = arrayOf(ACCOUNT_NAME, CalendarContract.ACCOUNT_TYPE_LOCAL)
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            selection,
            args,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }.onFailure { err ->
        Log.w(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_QUERY_FAILED err=${err.message}")
    }.getOrNull()

    private fun queryLiveEventIds(calendarId: Long): Set<Long> = runCatching {
        val ids = HashSet<Long>()
        val projection = arrayOf(CalendarContract.Events._ID)
        val selection = "${CalendarContract.Events.CALENDAR_ID} = ? AND (${CalendarContract.Events.DELETED} IS NULL OR ${CalendarContract.Events.DELETED} = 0)"
        context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            projection,
            selection,
            arrayOf(calendarId.toString()),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                ids.add(cursor.getLong(0))
            }
        }
        ids
    }.onFailure { err ->
        Log.w(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_LIVE_EVENTS_QUERY_FAILED err=${err.message}")
    }.getOrDefault(emptySet())

    private fun syncEventReminders(eventId: Long, calendarMode: CalendarMode) {
        runCatching {
            context.contentResolver.delete(
                CalendarContract.Reminders.CONTENT_URI,
                "${CalendarContract.Reminders.EVENT_ID} = ?",
                arrayOf(eventId.toString()),
            )
            if (calendarMode == CalendarMode.REMIND) {
                val reminderValues = ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventId)
                    put(CalendarContract.Reminders.MINUTES, 0)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                }
                context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, reminderValues)
            }
        }.onFailure { err ->
            Log.w(
                AlarmConstants.CALENDAR_LOG_TAG,
                "CALENDAR_REMINDER_SYNC_ERROR eventId=$eventId mode=${calendarMode.wireName} err=${err.message}",
            )
        }
    }

    private fun deleteCalendarEventSafe(eventId: Long): Boolean = runCatching {
        val uri = asSyncAdapter(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId))
        context.contentResolver.delete(uri, null, null) > 0
    }.onFailure { err ->
        Log.w(AlarmConstants.CALENDAR_LOG_TAG, "CALENDAR_EVENT_DELETE_ERROR eventId=$eventId err=${err.message}")
    }.getOrDefault(false)

    private fun asSyncAdapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT_NAME)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
        .build()

    companion object {
        const val ACCOUNT_NAME = "TodoAssistant"
        const val CALENDAR_INTERNAL_NAME = "TodoAssistantLocal"
        const val CALENDAR_DISPLAY_NAME = "待办助手"
        const val CALENDAR_COLOR = 0xFF2563EB.toInt()
        const val SYNC_HORIZON_DAYS = 30L
        const val DEFAULT_EVENT_DURATION_MS = 30L * 60_000L

        internal fun computeContentHash(
            title: String,
            notes: String,
            startMs: Long,
            endMs: Long,
            calendarMode: CalendarMode,
            timezone: String,
        ): String {
            val payload = "$title|$notes|$startMs|$endMs|${calendarMode.wireName}|$timezone"
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )
    }
}
