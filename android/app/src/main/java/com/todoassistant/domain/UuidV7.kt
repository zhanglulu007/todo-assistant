package com.todoassistant.domain

import java.security.SecureRandom
import java.util.Random
import java.util.UUID

/**
 * RFC 9562 UUIDv7 generator with a 12-bit monotonic counter in `rand_a` (Section 6.2 Method 1).
 *
 * Guarantees strictly monotonic lexicographical string ordering even across multiple IDs
 * generated within the same millisecond or during minor backward wall-clock adjustments.
 */
class UuidV7Generator(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val random: Random = SecureRandom(),
) {
    private val lock = Any()
    private var lastTimestampMs: Long = -1L
    private var counter: Int = 0

    fun nextUuid(): UUID = synchronized(lock) {
        val nowMs = clockMs() and TIMESTAMP_MASK
        if (nowMs > lastTimestampMs) {
            lastTimestampMs = nowMs
            // Initialize counter in [0, 2047] (MSB = 0) to retain randomness while
            // guaranteeing >= 2048 monotonic steps in the same ms without overflowing.
            counter = random.nextInt(COUNTER_INIT_BOUND)
        } else {
            counter += 1
            if (counter > MAX_COUNTER) {
                lastTimestampMs = (lastTimestampMs + 1L) and TIMESTAMP_MASK
                counter = 0
            }
        }

        val msb = (lastTimestampMs shl 16) or VERSION_7_BITS or (counter.toLong() and COUNTER_MASK)
        val randB = random.nextLong()
        val lsb = (randB and VARIANT_PAYLOAD_MASK) or VARIANT_RFC_9562_BITS
        UUID(msb, lsb)
    }

    fun nextString(): String = nextUuid().toString()

    companion object {
        private const val TIMESTAMP_MASK = 0x0000_FFFF_FFFF_FFFFL
        private const val VERSION_7_BITS = 0x0000_0000_0000_7000L
        private const val COUNTER_MASK = 0x0FFFL
        private const val MAX_COUNTER = 0x0FFF
        private const val COUNTER_INIT_BOUND = 0x0800
        private const val VARIANT_PAYLOAD_MASK = 0x3FFF_FFFF_FFFF_FFFFL
        private const val VARIANT_RFC_9562_BITS = Long.MIN_VALUE // 0b10 << 62

        fun extractTimestampMs(uuidString: String): Long {
            val uuid = UUID.fromString(uuidString)
            return uuid.mostSignificantBits ushr 16
        }
    }
}

object UuidV7 {
    private val defaultGenerator = UuidV7Generator()

    fun generate(): String = defaultGenerator.nextString()

    fun generateUuid(): UUID = defaultGenerator.nextUuid()
}
