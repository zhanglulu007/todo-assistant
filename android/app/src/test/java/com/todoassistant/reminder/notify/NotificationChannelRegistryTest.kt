package com.todoassistant.reminder.notify

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-E1 / SP-1 / SP-2 / D12: Verifies [NotificationChannelRegistry] pure invariants:
 * - `resolveInheritedBypassDnd` NEVER resets an enabled `bypassDnd` back to `false` on routine `ensureChannels()`.
 * - `ALL_V2_CHANNEL_IDS` holds all 9 canonical `*_v2` channel IDs and zero `*_v3` IDs.
 * - `ChannelHealthInfo` accurately detects disabled / degraded channels.
 */
class NotificationChannelRegistryTest {

    @Test
    fun `resolveInheritedBypassDnd preserves existing true unless explicitly overridden`() {
        assertTrue(NotificationChannelRegistry.resolveInheritedBypassDnd(existingBypassDnd = true, explicitOverride = null))
        assertFalse(NotificationChannelRegistry.resolveInheritedBypassDnd(existingBypassDnd = false, explicitOverride = null))
        assertTrue(NotificationChannelRegistry.resolveInheritedBypassDnd(existingBypassDnd = false, explicitOverride = true))
        assertFalse(NotificationChannelRegistry.resolveInheritedBypassDnd(existingBypassDnd = true, explicitOverride = false))
    }

    @Test
    fun `channel registry contains exact 9 v2 channels and zero v3 channels`() {
        val expected = setOf(
            "reminder_v2",
            "confirm_v2",
            "alarm_v2",
            "deadline_v2",
            "timer_live_v2",
            "timer_done_v2",
            "digest_v2",
            "quiet_v2",
            "status_v2",
        )
        assertEquals(9, NotificationChannelRegistry.ALL_V2_CHANNEL_IDS.size)
        assertEquals(expected, NotificationChannelRegistry.ALL_V2_CHANNEL_IDS.toSet())
        assertTrue(NotificationChannelRegistry.ALL_V2_CHANNEL_IDS.all { it.endsWith("_v2") })
        assertTrue(NotificationChannelRegistry.ALL_V2_CHANNEL_IDS.none { it.contains("_v3") })
    }

    @Test
    fun `channel health info flags disabled, downgraded importance, and missing expected sound`() {
        val healthyAlarm = ChannelHealthInfo(
            channelId = NotificationChannelRegistry.CHANNEL_ALARM_V2,
            displayName = "强提醒",
            importance = NotificationManager.IMPORTANCE_HIGH,
            expectedMinImportance = NotificationManager.IMPORTANCE_HIGH,
            hasSound = false,
            expectsSound = false,
            canBypassDnd = true,
        )
        assertFalse(healthyAlarm.isDisabled)
        assertFalse(healthyAlarm.isDegraded)

        val mutedConfirm = ChannelHealthInfo(
            channelId = NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
            displayName = "需确认催办",
            importance = NotificationManager.IMPORTANCE_HIGH,
            expectedMinImportance = NotificationManager.IMPORTANCE_HIGH,
            hasSound = false,
            expectsSound = true,
            canBypassDnd = false,
        )
        assertFalse(mutedConfirm.isDisabled)
        assertTrue(mutedConfirm.isDegraded)

        val disabledChannel = ChannelHealthInfo(
            channelId = NotificationChannelRegistry.CHANNEL_REMINDER_V2,
            displayName = "到点提醒",
            importance = NotificationManager.IMPORTANCE_NONE,
            expectedMinImportance = NotificationManager.IMPORTANCE_HIGH,
            hasSound = true,
            expectsSound = true,
            canBypassDnd = false,
        )
        assertTrue(disabledChannel.isDisabled)
        assertTrue(disabledChannel.isDegraded)
    }
}
