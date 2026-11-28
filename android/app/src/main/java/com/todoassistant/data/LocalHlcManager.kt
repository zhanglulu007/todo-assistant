package com.todoassistant.data

import com.todoassistant.data.local.MetaDao
import com.todoassistant.data.local.MetaEntity
import com.todoassistant.data.local.OccurrenceDao
import com.todoassistant.data.local.TagDao
import com.todoassistant.data.local.TaskDao
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.HlcClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalHlcManager @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val metaDao: MetaDao,
    private val taskDao: TaskDao,
    private val occurrenceDao: OccurrenceDao,
    private val tagDao: TagDao,
) {
    private val initMutex = Mutex()

    @Volatile
    private var initialized = false
    private lateinit var clock: HlcClock
    private lateinit var cachedDeviceId: String

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            val deviceId = preferencesRepository.getOrCreateDeviceId()
            cachedDeviceId = deviceId
            val hlcClock = HlcClock(deviceId = deviceId)

            val existingMax = listOfNotNull(
                metaDao.getValue(MetaEntity.KEY_MAX_HLC),
                taskDao.getMaxHlc(),
                occurrenceDao.getMaxHlc(),
                tagDao.getMaxTagHlc(),
                tagDao.getMaxTaskTagHlc(),
            ).filter { it.isNotBlank() }.maxWithOrNull(HlcClock::compare)

            hlcClock.seedFromExisting(existingMax)
            clock = hlcClock
            initialized = true
        }
    }

    suspend fun deviceId(): String {
        ensureInitialized()
        return cachedDeviceId
    }

    suspend fun tick(nowMs: Long = System.currentTimeMillis()): Pair<String, String> {
        ensureInitialized()
        return clock.tick(nowMs) to cachedDeviceId
    }

    suspend fun receive(remoteHlc: String, nowMs: Long = System.currentTimeMillis()): Pair<String, String> {
        ensureInitialized()
        return clock.receive(remoteHlc, nowMs) to cachedDeviceId
    }
}
