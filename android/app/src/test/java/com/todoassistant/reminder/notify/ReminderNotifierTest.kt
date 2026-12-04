package com.todoassistant.reminder.notify

import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationIcon
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.platform.LockscreenPrivacy
import com.todoassistant.reminder.TimerProgressScheduler
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * T-B4 / T-B6 / T-E1: Pure JVM verification for [ReminderNotifier] routing & digest serialization,
 * [LockscreenPrivacy] 3-tier redaction & D17 authentication rules, [TimerNotifier] Super Island capsule copy,
 * and [TimerProgressScheduler] exact minute rollover + overtime backoff caps.
 */
class ReminderNotifierTest {

    @Test
    fun `resolveChannelId maps every notification kind and quiet mode to canonical v2 channels`() {
        assertEquals(
            NotificationChannelRegistry.CHANNEL_QUIET_V2,
            ReminderNotifier.resolveChannelId(PresentationKind.DELIVERED, AckMode.NOTIFY, isLeadReminder = false, silentQuietDelivery = true),
        )
        assertEquals(
            NotificationChannelRegistry.CHANNEL_DEADLINE_V2,
            ReminderNotifier.resolveChannelId(PresentationKind.LEAD_WARNING, AckMode.NOTIFY, isLeadReminder = true, silentQuietDelivery = false),
        )
        assertEquals(
            NotificationChannelRegistry.CHANNEL_ALARM_V2,
            ReminderNotifier.resolveChannelId(PresentationKind.ALARM_RINGING, AckMode.ALARM, isLeadReminder = false, silentQuietDelivery = false),
        )
        assertEquals(
            NotificationChannelRegistry.CHANNEL_CONFIRM_V2,
            ReminderNotifier.resolveChannelId(PresentationKind.NAGGING, AckMode.CONFIRM, isLeadReminder = false, silentQuietDelivery = false),
        )
        assertEquals(
            NotificationChannelRegistry.CHANNEL_REMINDER_V2,
            ReminderNotifier.resolveChannelId(PresentationKind.DELIVERED, AckMode.NOTIFY, isLeadReminder = false, silentQuietDelivery = false),
        )
    }

    @Test
    fun `smallIconResFor chooses distinct semantic status icons`() {
        assertEquals(R.drawable.ic_stat_alarm, ReminderNotifier.smallIconResFor(PresentationIcon.ALARM, PresentationKind.ALARM_RINGING))
        assertEquals(R.drawable.ic_stat_timer, ReminderNotifier.smallIconResFor(PresentationIcon.TIMER, PresentationKind.TIMER_RUNNING))
        assertEquals(R.drawable.ic_stat_confirm, ReminderNotifier.smallIconResFor(PresentationIcon.CONFIRM, PresentationKind.NAGGING))
        assertEquals(R.drawable.ic_stat_reminder, ReminderNotifier.smallIconResFor(PresentationIcon.REMINDER, PresentationKind.DELIVERED))
    }

    @Test
    fun `NotifiedDigestEntry round-trips cleanly through TodoJson`() {
        val entries = listOf(
            NotifiedDigestEntry(
                occurrenceId = "occ-1",
                taskId = "task-1",
                title = "交水电费",
                subtitle = "14:00 已提醒",
                timezone = "Asia/Shanghai",
                firedAtMs = 1_765_000_000_000L,
                isLeadReminder = false,
            ),
            NotifiedDigestEntry(
                occurrenceId = "occ-2",
                taskId = "task-2",
                title = "提交周报",
                subtitle = "距截止还有 2 小时",
                timezone = "Asia/Shanghai",
                firedAtMs = 1_765_000_120_000L,
                isLeadReminder = true,
            ),
        )
        val encoded = TodoJson.json.encodeToString(entries)
        val decoded = TodoJson.json.decodeFromString<List<NotifiedDigestEntry>>(encoded)
        assertEquals(entries, decoded)
    }

    @Test
    fun `LockscreenPrivacy D17 enforces unlock auth in PRIVATE and SECRET while allowing quick actions in PUBLIC`() {
        // PUBLIC: done/snooze/extend/ack allowed without unlock; open/reschedule/reopen require unlock
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.DONE))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.SNOOZE_10M))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.EXTEND_5M))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.ACKNOWLEDGE))
        assertTrue(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.OPEN))
        assertTrue(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.RESCHEDULE))

        // PRIVATE & SECRET: ALL actions require authentication
        for (mode in listOf(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE, DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET)) {
            for (kind in PresentationActionKind.entries) {
                assertTrue("mode=$mode kind=$kind must require unlock", LockscreenPrivacy.requiresAuthentication(mode, kind))
            }
        }
    }

    @Test
    fun `LockscreenPrivacy redactedForKind preserves time without leaking task title`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val epochMs = 1_764_756_000_000L // exact minute
        val alarm = LockscreenPrivacy.redactedForKind(PresentationKind.ALARM_RINGING, epochMs, zone)
        assertTrue(alarm.title.startsWith("强提醒 · "))
        assertEquals("解锁后查看详情", alarm.text)

        val confirm = LockscreenPrivacy.redactedForKind(PresentationKind.NAGGING, epochMs, zone)
        assertTrue(confirm.title.startsWith("需确认待办 · "))

        val multiDelivered = LockscreenPrivacy.redactedForKind(PresentationKind.DELIVERED, epochMs, zone, count = 3)
        assertEquals("3 条待办提醒", multiDelivered.title)

        // QS tile subtitle redaction
        assertEquals(
            "计时进行中",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
                isLocked = true,
                fullSubtitle = "洗衣服 · 剩 10 分钟",
                redactedSubtitle = "计时进行中",
            ),
        )
        assertEquals(
            "洗衣服 · 剩 10 分钟",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
                isLocked = false,
                fullSubtitle = "洗衣服 · 剩 10 分钟",
                redactedSubtitle = "计时进行中",
            ),
        )
    }

    @Test
    fun `TimerNotifier capsule copy stays compact across all remaining intervals`() {
        assertEquals("<1分", TimerNotifier.formatRunningCapsuleText(0L))
        assertEquals("<1分", TimerNotifier.formatRunningCapsuleText(46_000L))
        assertEquals("<1分", TimerNotifier.formatRunningCapsuleText(59_999L))
        assertEquals("剩1分", TimerNotifier.formatRunningCapsuleText(60_000L))
        assertEquals("剩2分", TimerNotifier.formatRunningCapsuleText(60_001L))
        assertEquals("剩25分", TimerNotifier.formatRunningCapsuleText(25L * 60_000L))
    }

    @Test
    fun `live display mode defaults to native island plus overlay and migrates legacy flags cleanly`() {
        assertEquals(
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE,
            DevicePreferencesRepository.resolveLiveDisplayMode(null, null),
        )
        assertEquals(
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE,
            DevicePreferencesRepository.resolveLiveDisplayMode(null, true),
        )
        assertEquals(
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM,
            DevicePreferencesRepository.resolveLiveDisplayMode(null, false),
        )
        assertEquals(
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST,
            DevicePreferencesRepository.resolveLiveDisplayMode("coexist", false),
        )
        assertEquals(
            DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY,
            DevicePreferencesRepository.resolveLiveDisplayMode("island_only", false),
        )
        val staticIds = setOf(
            NotificationIds.ALARM_RINGER_FGS,
            NotificationIds.ALARM_LIVE_CAPSULE,
            NotificationIds.TIMER_LIVE_FGS,
            NotificationIds.TIMER_LIVE_CAPSULE,
        )
        assertEquals(4, staticIds.size)
    }

    @Test
    fun `TimerNotifier glass gradient segments always sum to 1000 within HyperOS safe count and min width`() {
        for (p in listOf(0, 8, 48, 80, 120, 125, 130, 180, 420, 500, 745, 910, 990, 1000)) {
            val segs = TimerNotifier.buildGlassGradientSegments(progressPermille = p, isOvertime = false)
            assertEquals("progress=$p must sum to 1000", 1000, segs.sumOf { it.first })
            assertTrue("progress=$p segment count must stay <= 9, actual=${segs.size}", segs.size in 8..9)
            assertTrue("progress=$p every segment must be >= 40 permille", segs.all { it.first >= 40 })
        }
        val otSegs = TimerNotifier.buildGlassGradientSegments(progressPermille = 1000, isOvertime = true)
        assertEquals(8, otSegs.size)
        assertEquals(1000, otSegs.sumOf { it.first })
    }

    @Test
    fun `TimerProgressScheduler minute transitions fire right after minute rollover and back off when overtime`() {
        val dueAt = 1_000_000_000L
        // 65s remaining -> displays "剩2分", should transition to "<1分" at dueAt - 60_000 + 500
        val nextUnderMin = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = dueAt,
            nowMs = dueAt - 65_000L,
            isOvertime = false,
        )
        assertEquals(dueAt - 60_000L + 500L, nextUnderMin)

        // 46s remaining -> already "<1分", no intermediate minute tick before dueAt alarm
        assertNull(
            TimerProgressScheduler.computeNextMinuteTransitionMs(
                dueAtMs = dueAt,
                nowMs = dueAt - 46_000L,
                isOvertime = false,
            ),
        )

        // Overtime 2m -> 1m cadence (at +3m)
        val otEarly = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = dueAt,
            nowMs = dueAt + 125_000L,
            isOvertime = true,
        )
        assertEquals(dueAt + 3L * 60_000L + 500L, otEarly)

        // Overtime 35m -> 5m cadence (at +40m)
        val otMid = TimerProgressScheduler.computeNextMinuteTransitionMs(
            dueAtMs = dueAt,
            nowMs = dueAt + 36L * 60_000L,
            isOvertime = true,
        )
        assertEquals(dueAt + 40L * 60_000L + 500L, otMid)

        // Overtime >= 2h -> stops background ticks (N2-12)
        assertNull(
            TimerProgressScheduler.computeNextMinuteTransitionMs(
                dueAtMs = dueAt,
                nowMs = dueAt + 121L * 60_000L,
                isOvertime = true,
            ),
        )

        // 10% boundary for a 10-minute timer started at dueAt - 600_000
        val tenPct = TimerProgressScheduler.computeNextTenPercentBoundaryMs(
            startedAtMs = dueAt - 600_000L,
            dueAtMs = dueAt,
            nowMs = dueAt - 590_000L,
        )
        assertNotNull(tenPct)
        assertEquals(dueAt - 540_000L, tenPct)
    }
}
