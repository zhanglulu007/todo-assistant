package com.todoassistant.domain

import java.util.Locale

data class HlcTimestamp(
    val physicalMs: Long,
    val counter: Int,
    val deviceId: String,
) : Comparable<HlcTimestamp> {
    init {
        require(physicalMs >= 0L) { "HLC physicalMs must be >= 0, got $physicalMs" }
        require(counter in 0..HlcClock.MAX_COUNTER) {
            "HLC counter must be in 0..${HlcClock.MAX_COUNTER}, got $counter"
        }
        require(deviceId.isNotBlank()) { "HLC deviceId must not be blank" }
    }

    fun format(): String = HlcClock.format(physicalMs, counter, deviceId)

    override fun compareTo(other: HlcTimestamp): Int =
        HlcClock.compare(format(), other.format())
}

/**
 * Hybrid Logical Clock (HLC) matching `spec/data-model.md` §1.
 *
 * Canonical string format:
 * `<physicalMs:15 zero-padded decimal digits>-<counter:4 uppercase hex digits>-<deviceId>`
 *
 * Standard ASCII/UTF-8 ordinal lexicographical comparison strictly orders `(physicalMs, counter, deviceId)`.
 */
class HlcClock(
    private val deviceIdProvider: () -> String,
    initialPhysicalMs: Long = 0L,
    initialCounter: Int = 0,
) {
    constructor(
        deviceId: String,
        initialPhysicalMs: Long = 0L,
        initialCounter: Int = 0,
    ) : this(
        deviceIdProvider = { deviceId },
        initialPhysicalMs = initialPhysicalMs,
        initialCounter = initialCounter,
    )

    private val lock = Any()
    private var lastMs: Long = initialPhysicalMs.coerceAtLeast(0L)
    private var lastCounter: Int = initialCounter.coerceIn(0, MAX_COUNTER)

    fun currentPhysicalMs(): Long = synchronized(lock) { lastMs }

    fun currentCounter(): Int = synchronized(lock) { lastCounter }

    fun seedFromExisting(maxHlc: String?) {
        if (maxHlc.isNullOrBlank()) return
        val parsed = runCatching { parse(maxHlc) }.getOrNull() ?: return
        synchronized(lock) {
            if (parsed.physicalMs > lastMs || (parsed.physicalMs == lastMs && parsed.counter > lastCounter)) {
                lastMs = parsed.physicalMs
                lastCounter = parsed.counter
            }
        }
    }

    fun tick(nowMs: Long = System.currentTimeMillis()): String = synchronized(lock) {
        val safeNow = nowMs.coerceAtLeast(0L)
        if (safeNow > lastMs) {
            lastMs = safeNow
            lastCounter = 0
        } else {
            lastCounter += 1
            if (lastCounter > MAX_COUNTER) {
                lastMs += 1L
                lastCounter = 0
            }
        }
        format(lastMs, lastCounter, deviceIdProvider())
    }

    fun receive(remoteHlc: String, nowMs: Long = System.currentTimeMillis()): String = synchronized(lock) {
        val remote = parse(remoteHlc)
        val safeNow = nowMs.coerceAtLeast(0L)
        var nextMs = maxOf(safeNow, lastMs, remote.physicalMs)
        var nextCounter = when {
            nextMs == lastMs && nextMs == remote.physicalMs -> maxOf(lastCounter, remote.counter) + 1
            nextMs == lastMs -> lastCounter + 1
            nextMs == remote.physicalMs -> remote.counter + 1
            else -> 0
        }
        if (nextCounter > MAX_COUNTER) {
            nextMs += 1L
            nextCounter = 0
        }
        lastMs = nextMs
        lastCounter = nextCounter
        format(lastMs, lastCounter, deviceIdProvider())
    }

    companion object {
        const val MAX_COUNTER = 0xFFFF

        fun format(physicalMs: Long, counter: Int, deviceId: String): String {
            require(physicalMs >= 0L) { "physicalMs must be >= 0, got $physicalMs" }
            require(counter in 0..MAX_COUNTER) { "counter must be in 0..$MAX_COUNTER, got $counter" }
            require(deviceId.isNotBlank()) { "deviceId must not be blank" }
            return String.format(Locale.US, "%015d-%04X-%s", physicalMs, counter, deviceId)
        }

        fun parse(hlc: String): HlcTimestamp {
            require(hlc.length >= 22 && hlc[15] == '-' && hlc[20] == '-') {
                "Invalid HLC format: '$hlc'"
            }
            val msPart = hlc.substring(0, 15)
            val counterPart = hlc.substring(16, 20)
            val devicePart = hlc.substring(21)
            require(msPart.all { it in '0'..'9' }) { "Invalid HLC physicalMs: '$msPart'" }
            require(counterPart.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) {
                "Invalid HLC counter: '$counterPart'"
            }
            val physicalMs = msPart.toLong()
            val counter = counterPart.toInt(16)
            return HlcTimestamp(physicalMs = physicalMs, counter = counter, deviceId = devicePart)
        }

        /**
         * Standard ASCII/UTF-8 ordinal lexicographical comparison matching `spec/data-model.md`.
         */
        fun compare(a: String, b: String): Int = a.compareTo(b)
    }
}
