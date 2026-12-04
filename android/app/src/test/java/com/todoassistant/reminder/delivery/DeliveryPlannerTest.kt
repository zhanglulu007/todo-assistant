package com.todoassistant.reminder.delivery

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.DndConfirmMode
import com.todoassistant.domain.DndStrategy
import com.todoassistant.domain.DndStrategySettings
import com.todoassistant.domain.DndTimerDoneMode
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-E1 / 02 §4: Comprehensive pure-JVM matrix verification of [DeliveryPlanner] (>= 45 distinct test cases).
 * Verifies:
 * - Night Quiet Hours priority over System DND and Normal modes
 * - 4 DND filters × 3 ringer modes × alarm volume == 0 × 3 DndStrategies × Confirm/TimerDone modes
 * - 30-min (and custom) Confirm vibration throttling + first/final nag vibration guarantees
 * - SP-1 / D12 Iron Rule: ALWAYS targets existing `*_v2` channels, NEVER `*_v3`.
 */
class DeliveryPlannerTest {

    private val nowMs = 1_765_000_000_000L

    private fun dndOff(
        ringerMode: Int = DndSnapshot.RINGER_NORMAL,
        alarmVol: Int = 10,
    ) = DndSnapshot(
        filter = DndSnapshot.FILTER_ALL,
        active = false,
        alarmsAllowed = true,
        remindersAllowed = true,
        eventsAllowed = true,
        ringerMode = ringerMode,
        alarmStreamVolume = alarmVol,
    )

    private fun dndPriority(
        alarmsAllowed: Boolean = true,
        ringerMode: Int = DndSnapshot.RINGER_NORMAL,
        alarmVol: Int = 10,
        bypassChannels: Set<String> = emptySet(),
    ) = DndSnapshot(
        filter = DndSnapshot.FILTER_PRIORITY,
        active = true,
        alarmsAllowed = alarmsAllowed,
        remindersAllowed = false,
        eventsAllowed = false,
        ringerMode = ringerMode,
        alarmStreamVolume = alarmVol,
        bypassChannels = bypassChannels,
    )

    private fun dndAlarmsOnly(
        ringerMode: Int = DndSnapshot.RINGER_NORMAL,
        alarmVol: Int = 10,
    ) = DndSnapshot(
        filter = DndSnapshot.FILTER_ALARMS,
        active = true,
        alarmsAllowed = true,
        remindersAllowed = false,
        eventsAllowed = false,
        ringerMode = ringerMode,
        alarmStreamVolume = alarmVol,
    )

    private fun dndTotalSilence(
        ringerMode: Int = DndSnapshot.RINGER_SILENT,
        alarmVol: Int = 10,
        bypassChannels: Set<String> = emptySet(),
    ) = DndSnapshot(
        filter = DndSnapshot.FILTER_NONE,
        active = true,
        alarmsAllowed = false,
        remindersAllowed = false,
        eventsAllowed = false,
        ringerMode = ringerMode,
        alarmStreamVolume = alarmVol,
        bypassChannels = bypassChannels,
    )

    // --- 1. Night Quiet Hours Priority (8 cases) ---

    @Test
    fun `night quiet hours suppresses all 8 trigger kinds into quiet_v2 even when system DND is off`() {
        for (kind in DeliveryTriggerKind.entries) {
            val plan = DeliveryPlanner.plan(
                kind = kind,
                ackMode = AckMode.ALARM,
                appQuietHoursSuppressed = true,
                dnd = dndOff(),
                settings = DndStrategySettings(strategy = DndStrategy.TIERED),
                nowMs = nowMs,
            )
            assertEquals("kind=$kind", NotificationChannelRegistry.CHANNEL_QUIET_V2, plan.channelId)
            assertEquals("kind=$kind", AlertLevel.SILENT, plan.alertLevel)
            assertFalse("kind=$kind no ringer", plan.useRingerService)
            assertFalse("kind=$kind no fullscreen", plan.useFullScreen)
            assertFalse("kind=$kind not counted in DND digest", plan.countInDndDigest)
            assertTrue("kind=$kind suppress sound", plan.suppressChannelSound)
            assertEquals("app_night_quiet_hours", plan.reason)
            assertEquals("夜间静默", plan.subTextBadge)
        }
    }

    @Test
    fun `night quiet hours overrides active system DND for strong alarm`() {
        val plan = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.ALARM_MAIN,
            ackMode = AckMode.ALARM,
            appQuietHoursSuppressed = true,
            dnd = dndPriority(alarmsAllowed = true),
            settings = DndStrategySettings(strategy = DndStrategy.TIERED),
            nowMs = nowMs,
        )
        assertEquals(NotificationChannelRegistry.CHANNEL_QUIET_V2, plan.channelId)
        assertEquals(AlertLevel.SILENT, plan.alertLevel)
        assertFalse(plan.useRingerService)
        assertFalse(plan.countInDndDigest)
    }

    // --- 2. Normal Mode (DND OFF) across all 8 trigger kinds + muted alarm (10 cases) ---

    @Test
    fun `normal mode routes every trigger kind to its canonical v2 channel`() {
        val expected = mapOf(
            DeliveryTriggerKind.NORMAL_NOTIFY to Triple(NotificationChannelRegistry.CHANNEL_REMINDER_V2, true, false),
            DeliveryTriggerKind.DEADLINE_LEAD to Triple(NotificationChannelRegistry.CHANNEL_DEADLINE_V2, true, false),
            DeliveryTriggerKind.CONFIRM_MAIN to Triple(NotificationChannelRegistry.CHANNEL_CONFIRM_V2, false, false),
            DeliveryTriggerKind.CONFIRM_NAG to Triple(NotificationChannelRegistry.CHANNEL_CONFIRM_V2, false, false),
            DeliveryTriggerKind.ALARM_MAIN to Triple(NotificationChannelRegistry.CHANNEL_ALARM_V2, false, true),
            DeliveryTriggerKind.TIMER_DONE_ALARM to Triple(NotificationChannelRegistry.CHANNEL_ALARM_V2, false, true),
            DeliveryTriggerKind.TIMER_DONE_CONFIRM to Triple(NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2, false, false),
            DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY to Triple(NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2, false, false),
        )
        for ((kind, spec) in expected) {
            val (channel, mergeDigest, ringer) = spec
            val plan = DeliveryPlanner.plan(
                kind = kind,
                ackMode = AckMode.CONFIRM,
                appQuietHoursSuppressed = false,
                dnd = dndOff(),
                settings = DndStrategySettings(),
                nowMs = nowMs,
            )
            assertEquals("kind=$kind channel", channel, plan.channelId)
            assertEquals("kind=$kind mergeDigest", mergeDigest, plan.mergeIntoNotifiedDigest)
            assertEquals("kind=$kind ringer", ringer, plan.useRingerService)
            assertEquals("kind=$kind alert", AlertLevel.SOUND_AND_VIBRATE, plan.alertLevel)
            assertFalse("kind=$kind not DND digest", plan.countInDndDigest)
        }
    }

    @Test
    fun `normal mode degrades alarm alert level to SILENT when STREAM_ALARM volume is zero`() {
        val plan = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.ALARM_MAIN,
            ackMode = AckMode.ALARM,
            appQuietHoursSuppressed = false,
            dnd = dndOff(alarmVol = 0),
            settings = DndStrategySettings(),
            nowMs = nowMs,
        )
        assertEquals(NotificationChannelRegistry.CHANNEL_ALARM_V2, plan.channelId)
        assertEquals(AlertLevel.SILENT, plan.alertLevel)
        assertTrue(plan.useRingerService)
        assertTrue(plan.useFullScreen)
        assertEquals("normal_alarm_muted_degraded", plan.reason)
    }

    @Test
    fun `normal mode keeps alarm audible when ringer is silent or vibrate if alarm volume positive`() {
        for (ringer in listOf(DndSnapshot.RINGER_SILENT, DndSnapshot.RINGER_VIBRATE)) {
            val plan = DeliveryPlanner.plan(
                kind = DeliveryTriggerKind.ALARM_MAIN,
                ackMode = AckMode.ALARM,
                appQuietHoursSuppressed = false,
                dnd = dndOff(ringerMode = ringer, alarmVol = 8),
                settings = DndStrategySettings(),
                nowMs = nowMs,
            )
            assertEquals(AlertLevel.SOUND_AND_VIBRATE, plan.alertLevel)
            assertTrue(plan.requestPromotedOngoing)
        }
    }

    // --- 3. SYSTEM_DEFAULT strategy in DND (4 cases) ---

    @Test
    fun `system default strategy keeps canonical channels during active DND`() {
        val settings = DndStrategySettings(strategy = DndStrategy.SYSTEM_DEFAULT)
        val notifyPlan = DeliveryPlanner.plan(
            DeliveryTriggerKind.NORMAL_NOTIFY, AckMode.NOTIFY, false, dndPriority(), settings, nowMs,
        )
        val confirmPlan = DeliveryPlanner.plan(
            DeliveryTriggerKind.CONFIRM_MAIN, AckMode.CONFIRM, false, dndPriority(), settings, nowMs,
        )
        val alarmAllowed = DeliveryPlanner.plan(
            DeliveryTriggerKind.ALARM_MAIN, AckMode.ALARM, false, dndPriority(alarmsAllowed = true), settings, nowMs,
        )
        val alarmBlocked = DeliveryPlanner.plan(
            DeliveryTriggerKind.ALARM_MAIN, AckMode.ALARM, false, dndTotalSilence(), settings, nowMs,
        )

        assertEquals(NotificationChannelRegistry.CHANNEL_REMINDER_V2, notifyPlan.channelId)
        assertEquals("dnd_system_default_notify", notifyPlan.reason)
        assertEquals(NotificationChannelRegistry.CHANNEL_CONFIRM_V2, confirmPlan.channelId)
        assertEquals(AlertLevel.SOUND_AND_VIBRATE, alarmAllowed.alertLevel)
        assertEquals(AlertLevel.SILENT, alarmBlocked.alertLevel)
    }

    // --- 4. ALL_SILENT strategy in DND (8 cases) ---

    @Test
    fun `all silent strategy silences every trigger kind and records DND digest`() {
        val settings = DndStrategySettings(strategy = DndStrategy.ALL_SILENT)
        for (kind in DeliveryTriggerKind.entries) {
            val plan = DeliveryPlanner.plan(
                kind = kind,
                ackMode = AckMode.ALARM,
                appQuietHoursSuppressed = false,
                dnd = dndPriority(alarmsAllowed = true),
                settings = settings,
                nowMs = nowMs,
            )
            assertEquals("kind=$kind", AlertLevel.SILENT, plan.alertLevel)
            assertTrue("kind=$kind suppress sound", plan.suppressChannelSound)
            assertTrue("kind=$kind onlyAlertOnce", plan.onlyAlertOnce)
            assertTrue("kind=$kind countInDndDigest", plan.countInDndDigest)
            assertEquals("勿扰静默", plan.subTextBadge)
        }

        val alarmPlan = DeliveryPlanner.plan(
            DeliveryTriggerKind.ALARM_MAIN, AckMode.ALARM, false, dndPriority(), settings, nowMs,
        )
        assertEquals(NotificationChannelRegistry.CHANNEL_ALARM_V2, alarmPlan.channelId)
        assertTrue(alarmPlan.useRingerService)
        assertTrue(alarmPlan.requestPromotedOngoing)
        assertFalse(alarmPlan.useFullScreen)
    }

    // --- 5. TIERED strategy in DND (core matrix, 18+ cases) ---

    @Test
    fun `tiered DND merges notify, deadline lead, and notify timer into quiet_v2 digest silently`() {
        val settings = DndStrategySettings(strategy = DndStrategy.TIERED)
        for (kind in listOf(
            DeliveryTriggerKind.NORMAL_NOTIFY,
            DeliveryTriggerKind.DEADLINE_LEAD,
            DeliveryTriggerKind.TIMER_AUTO_DONE_NOTIFY,
        )) {
            val plan = DeliveryPlanner.plan(
                kind = kind,
                ackMode = AckMode.NOTIFY,
                appQuietHoursSuppressed = false,
                dnd = dndPriority(),
                settings = settings,
                nowMs = nowMs,
            )
            assertEquals(NotificationChannelRegistry.CHANNEL_QUIET_V2, plan.channelId)
            assertEquals(AlertLevel.SILENT, plan.alertLevel)
            assertTrue(plan.mergeIntoNotifiedDigest)
            assertTrue(plan.countInDndDigest)
            assertTrue(plan.suppressChannelSound)
            assertEquals("勿扰静默", plan.subTextBadge)
        }
    }

    @Test
    fun `tiered DND confirmMode SILENT keeps confirm_v2 card silent without vibration`() {
        val settings = DndStrategySettings(
            strategy = DndStrategy.TIERED,
            confirmMode = DndConfirmMode.SILENT,
        )
        for (kind in listOf(DeliveryTriggerKind.CONFIRM_MAIN, DeliveryTriggerKind.CONFIRM_NAG)) {
            val plan = DeliveryPlanner.plan(
                kind = kind,
                ackMode = AckMode.CONFIRM,
                appQuietHoursSuppressed = false,
                dnd = dndPriority(),
                settings = settings,
                nowMs = nowMs,
                nagCount = 1,
            )
            assertEquals(NotificationChannelRegistry.CHANNEL_CONFIRM_V2, plan.channelId)
            assertEquals(AlertLevel.SILENT, plan.alertLevel)
            assertTrue(plan.onlyAlertOnce)
            assertTrue(plan.suppressChannelSound)
            assertTrue(plan.countInDndDigest)
            assertEquals("dnd_tiered_confirm_silent", plan.reason)
        }
    }

    @Test
    fun `tiered DND confirmMode VIBRATE_ONLY pulses on first nag, throttles within 30m, pulses after 30m and on final nag`() {
        val settings = DndStrategySettings(
            strategy = DndStrategy.TIERED,
            confirmMode = DndConfirmMode.VIBRATE_ONLY,
            confirmThrottleMinutes = 30,
        )
        // 1. First trigger (CONFIRM_MAIN) -> VIBRATE_PULSE_ONLY
        val first = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_MAIN,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs,
            nagCount = 1,
            nagMaxCount = 6,
            lastDndVibrateAtMs = null,
        )
        assertEquals(AlertLevel.VIBRATE_PULSE_ONLY, first.alertLevel)
        assertEquals("勿扰轻振", first.subTextBadge)
        assertEquals("dnd_tiered_confirm_vibrate", first.reason)
        assertTrue(first.onlyAlertOnce)
        assertTrue(first.suppressChannelSound)

        // 2. Second nag 10 min later (< 30m) -> throttled SILENT
        val nag2 = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs + 10 * 60_000L,
            nagCount = 2,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.SILENT, nag2.alertLevel)
        assertEquals("勿扰静默", nag2.subTextBadge)
        assertEquals("dnd_tiered_confirm_throttled", nag2.reason)

        // 3. Third nag 20 min later (< 30m) -> still throttled SILENT
        val nag3 = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs + 20 * 60_000L,
            nagCount = 3,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.SILENT, nag3.alertLevel)

        // 4. Fourth nag 30 min later (>= 30m) -> VIBRATE_PULSE_ONLY
        val nag4 = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs + 30 * 60_000L,
            nagCount = 4,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.VIBRATE_PULSE_ONLY, nag4.alertLevel)

        // 5. Final nag (nagCount == nagMaxCount) vibrates even if only 5 min after last pulse
        val finalNag = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs + 35 * 60_000L,
            nagCount = 6,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs + 30 * 60_000L,
        )
        assertEquals(AlertLevel.VIBRATE_PULSE_ONLY, finalNag.alertLevel)
        assertEquals("dnd_tiered_confirm_vibrate", finalNag.reason)

        // 6. Unlimited nags (nagMaxCount == 0) does NOT treat nagCount=2 as final
        val unlimitedThrottled = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = settings,
            nowMs = nowMs + 10 * 60_000L,
            nagCount = 2,
            nagMaxCount = 0,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.SILENT, unlimitedThrottled.alertLevel)
    }

    @Test
    fun `tiered DND confirm honors custom throttle window and bypassChannels category upgrade`() {
        val settings = DndStrategySettings(
            strategy = DndStrategy.TIERED,
            confirmMode = DndConfirmMode.VIBRATE_ONLY,
            confirmThrottleMinutes = 15,
        )
        val withoutBypass = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(bypassChannels = emptySet()),
            settings = settings,
            nowMs = nowMs + 15 * 60_000L,
            nagCount = 2,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        val withBypass = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(bypassChannels = setOf(NotificationChannelRegistry.CHANNEL_CONFIRM_V2)),
            settings = settings,
            nowMs = nowMs + 15 * 60_000L,
            nagCount = 2,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.VIBRATE_PULSE_ONLY, withoutBypass.alertLevel)
        assertEquals(DeliveryPlanner.CATEGORY_EVENT, withoutBypass.category)
        assertEquals(DeliveryPlanner.CATEGORY_REMINDER, withBypass.category)

        // First-only mode (confirmThrottleMinutes == 0): middle nag stays silent even after 2 hours
        val firstOnlySettings = settings.copy(confirmThrottleMinutes = 0)
        val midFirstOnly = DeliveryPlanner.plan(
            kind = DeliveryTriggerKind.CONFIRM_NAG,
            ackMode = AckMode.CONFIRM,
            appQuietHoursSuppressed = false,
            dnd = dndPriority(),
            settings = firstOnlySettings,
            nowMs = nowMs + 120 * 60_000L,
            nagCount = 3,
            nagMaxCount = 6,
            lastDndVibrateAtMs = nowMs,
        )
        assertEquals(AlertLevel.SILENT, midFirstOnly.alertLevel)
        assertEquals("dnd_tiered_confirm_throttled", midFirstOnly.reason)
    }

    @Test
    fun `tiered DND strong alarms ring in PRIORITY-alarms and ALARMS-only, degrade in NONE or zero volume`() {
        val settings = DndStrategySettings(strategy = DndStrategy.TIERED)
        val allowedCases = listOf(
            dndPriority(alarmsAllowed = true, ringerMode = DndSnapshot.RINGER_SILENT, alarmVol = 10),
            dndAlarmsOnly(ringerMode = DndSnapshot.RINGER_VIBRATE, alarmVol = 5),
            dndPriority(
                alarmsAllowed = false,
                alarmVol = 8,
                bypassChannels = setOf(NotificationChannelRegistry.CHANNEL_ALARM_V2),
            ),
        )
        for (dnd in allowedCases) {
            for (kind in listOf(DeliveryTriggerKind.ALARM_MAIN, DeliveryTriggerKind.TIMER_DONE_ALARM)) {
                val plan = DeliveryPlanner.plan(kind, AckMode.ALARM, false, dnd, settings, nowMs)
                assertEquals(NotificationChannelRegistry.CHANNEL_ALARM_V2, plan.channelId)
                assertEquals(AlertLevel.SOUND_AND_VIBRATE, plan.alertLevel)
                assertTrue(plan.useRingerService)
                assertTrue(plan.requestPromotedOngoing)
                assertTrue(plan.useFullScreen)
                assertFalse(plan.countInDndDigest)
                assertEquals("dnd_alarm_allowed", plan.reason)
            }
        }

        val blockedCases = listOf(
            dndTotalSilence(alarmVol = 10),
            dndTotalSilence(alarmVol = 10, bypassChannels = setOf(NotificationChannelRegistry.CHANNEL_ALARM_V2)),
            dndPriority(alarmsAllowed = true, alarmVol = 0),
            dndPriority(alarmsAllowed = false, alarmVol = 10, bypassChannels = emptySet()),
        )
        for (dnd in blockedCases) {
            val plan = DeliveryPlanner.plan(
                DeliveryTriggerKind.ALARM_MAIN, AckMode.ALARM, false, dnd, settings, nowMs,
            )
            assertEquals(AlertLevel.SILENT, plan.alertLevel)
            assertTrue(plan.useRingerService)
            assertTrue(plan.useFullScreen)
            assertTrue(plan.countInDndDigest)
            assertEquals("已被系统静音", plan.subTextBadge)
            assertEquals("dnd_alarm_muted_degraded", plan.reason)
        }
    }

    @Test
    fun `tiered DND timer done confirm honors VIBRATE_ONLY and RING_ALARM with muted fallback`() {
        val vibrateSettings = DndStrategySettings(
            strategy = DndStrategy.TIERED,
            timerDoneMode = DndTimerDoneMode.VIBRATE_ONLY,
        )
        val vibPlan = DeliveryPlanner.plan(
            DeliveryTriggerKind.TIMER_DONE_CONFIRM, AckMode.CONFIRM, false, dndPriority(), vibrateSettings, nowMs,
        )
        assertEquals(NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2, vibPlan.channelId)
        assertEquals(AlertLevel.VIBRATE_PULSE_ONLY, vibPlan.alertLevel)
        assertTrue(vibPlan.requestPromotedOngoing)
        assertTrue(vibPlan.onlyAlertOnce)
        assertEquals("勿扰轻振", vibPlan.subTextBadge)

        val ringSettings = DndStrategySettings(
            strategy = DndStrategy.TIERED,
            timerDoneMode = DndTimerDoneMode.RING_ALARM,
        )
        val ringAllowed = DeliveryPlanner.plan(
            DeliveryTriggerKind.TIMER_DONE_CONFIRM, AckMode.CONFIRM, false, dndPriority(alarmsAllowed = true), ringSettings, nowMs,
        )
        assertEquals(AlertLevel.SOUND_AND_VIBRATE, ringAllowed.alertLevel)
        assertEquals("dnd_tiered_timer_done_ring", ringAllowed.reason)

        val ringMuted = DeliveryPlanner.plan(
            DeliveryTriggerKind.TIMER_DONE_CONFIRM, AckMode.CONFIRM, false, dndTotalSilence(), ringSettings, nowMs,
        )
        assertEquals(AlertLevel.SILENT, ringMuted.alertLevel)
        assertEquals("dnd_tiered_timer_done_muted", ringMuted.reason)
    }

    // --- 6. Exhaustive Cartesian Invariant Matrix (4 filters × 3 ringers × 2 vols × 3 strategies × 8 kinds = 576 cases) ---

    @Test
    fun `exhaustive 576-case matrix always emits existing v2 channels and never emits v3 channels`() {
        val validV2 = NotificationChannelRegistry.ALL_V2_CHANNEL_IDS.toSet()
        val snapshots = listOf(
            dndOff(),
            dndPriority(alarmsAllowed = true),
            dndAlarmsOnly(),
            dndTotalSilence(),
        )
        val ringerModes = listOf(DndSnapshot.RINGER_NORMAL, DndSnapshot.RINGER_VIBRATE, DndSnapshot.RINGER_SILENT)
        val volumes = listOf(0, 10)
        var evaluated = 0

        for (baseSnap in snapshots) {
            for (ringer in ringerModes) {
                for (vol in volumes) {
                    val snap = baseSnap.copy(ringerMode = ringer, alarmStreamVolume = vol)
                    for (strategy in DndStrategy.entries) {
                        val settings = DndStrategySettings(strategy = strategy)
                        for (kind in DeliveryTriggerKind.entries) {
                            val plan = DeliveryPlanner.plan(
                                kind = kind,
                                ackMode = AckMode.CONFIRM,
                                appQuietHoursSuppressed = false,
                                dnd = snap,
                                settings = settings,
                                nowMs = nowMs,
                            )
                            evaluated++
                            assertTrue(
                                "Unexpected channelId=${plan.channelId} for kind=$kind strategy=$strategy filter=${snap.filter}",
                                plan.channelId in validV2,
                            )
                            assertFalse(
                                "SP-1 violation: channelId=${plan.channelId} must never be v3",
                                plan.channelId.contains("_v3"),
                            )
                            assertTrue("reason must not be blank", plan.reason.isNotBlank())
                        }
                    }
                }
            }
        }
        assertEquals(576, evaluated)
    }
}
