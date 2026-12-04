package com.todoassistant.platform

import android.app.AppOpsManager
import android.app.Notification
import androidx.core.app.NotificationCompat
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * T-E1 / SP-5 / D17 / S2-04: Verifies pure JVM logic behind Reliability Center,
 * MIUI AppOps reflection mode mapping, System DND strong-alarm audibility detection,
 * 3-tier LockscreenPrivacy (incl. D17 action auth & tile redaction), and friendly LLM model labels.
 */
class ReliabilityInspectorTest {

    @Test
    fun `MiuiAppOpsInspector maps AppOpsManager modes accurately`() {
        assertEquals(MiuiOpState.ALLOWED, MiuiAppOpsInspector.mapAppOpMode(AppOpsManager.MODE_ALLOWED))
        assertEquals(MiuiOpState.DENIED, MiuiAppOpsInspector.mapAppOpMode(AppOpsManager.MODE_IGNORED))
        assertEquals(MiuiOpState.DENIED, MiuiAppOpsInspector.mapAppOpMode(AppOpsManager.MODE_ERRORED))
        assertEquals(MiuiOpState.DENIED, MiuiAppOpsInspector.mapAppOpMode(AppOpsManager.MODE_DEFAULT))
        assertEquals(MiuiOpState.UNAVAILABLE, MiuiAppOpsInspector.mapAppOpMode(999))
    }

    @Test
    fun `DndSnapshot accurately reports strong alarm audibility and Chinese labels`() {
        // DND off, positive alarm volume -> audible
        assertTrue(DndSnapshot(active = false, alarmStreamVolume = 7).canStrongAlarmAudiblyRing)
        // Alarm volume 0 -> muted regardless of DND
        val mutedVol = DndSnapshot(active = false, alarmStreamVolume = 0)
        assertFalse(mutedVol.canStrongAlarmAudiblyRing)
        assertTrue(mutedVol.isAlarmStreamMuted)
        // Total silence (FILTER_NONE) -> muted even if alarm_v2 in bypassChannels
        val totalSilence = DndSnapshot(
            filter = DndSnapshot.FILTER_NONE,
            active = true,
            alarmsAllowed = false,
            alarmStreamVolume = 10,
            bypassChannels = setOf(NotificationChannelRegistry.CHANNEL_ALARM_V2),
        )
        assertFalse(totalSilence.canStrongAlarmAudiblyRing)
        assertEquals("完全静音", totalSilence.filterLabelZh)
        // Priority mode with alarmsAllowed=false but alarm_v2 bypassing DND -> audible
        val priorityBypass = DndSnapshot(
            filter = DndSnapshot.FILTER_PRIORITY,
            active = true,
            alarmsAllowed = false,
            alarmStreamVolume = 10,
            bypassChannels = setOf(NotificationChannelRegistry.CHANNEL_ALARM_V2),
        )
        assertTrue(priorityBypass.canStrongAlarmAudiblyRing)
        assertEquals("优先模式", priorityBypass.filterLabelZh)
        // Alarms-only mode -> audible
        val alarmsOnly = DndSnapshot(
            filter = DndSnapshot.FILTER_ALARMS,
            active = true,
            alarmsAllowed = true,
            alarmStreamVolume = 10,
        )
        assertTrue(alarmsOnly.canStrongAlarmAudiblyRing)
        assertEquals("仅闹钟", alarmsOnly.filterLabelZh)
        assertEquals("静音", DndSnapshot(ringerMode = DndSnapshot.RINGER_SILENT).ringerLabelZh)
        assertEquals("振动", DndSnapshot(ringerMode = DndSnapshot.RINGER_VIBRATE).ringerLabelZh)
        assertEquals("响铃", DndSnapshot(ringerMode = DndSnapshot.RINGER_NORMAL).ringerLabelZh)
    }

    @Test
    fun `LockscreenPrivacy enforces 3-tier visibility, D17 unlock policy, time-bearing copy, and tile redaction`() {
        assertEquals(
            NotificationCompat.VISIBILITY_PUBLIC,
            LockscreenPrivacy.notificationVisibility(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC),
        )
        assertEquals(
            NotificationCompat.VISIBILITY_PRIVATE,
            LockscreenPrivacy.notificationVisibility(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE),
        )
        assertEquals(
            NotificationCompat.VISIBILITY_SECRET,
            LockscreenPrivacy.notificationVisibility(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET),
        )
        assertEquals(
            Notification.VISIBILITY_SECRET,
            LockscreenPrivacy.platformVisibility(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET),
        )

        // Decision D17: PRIVATE & SECRET require unlock for ALL actions
        for (mode in listOf(
            DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
            DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET,
        )) {
            for (action in PresentationActionKind.entries) {
                assertTrue("mode=$mode action=$action must require auth", LockscreenPrivacy.requiresAuthentication(mode, action))
            }
        }
        // PUBLIC allows DONE/SNOOZE/EXTEND/ACKNOWLEDGE without unlock; OPEN/RESCHEDULE/REOPEN still require unlock
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.DONE))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.SNOOZE_10M))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.EXTEND_10M))
        assertFalse(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.ACKNOWLEDGE))
        assertTrue(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.OPEN))
        assertTrue(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.RESCHEDULE))
        assertTrue(LockscreenPrivacy.requiresAuthentication(DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC, PresentationActionKind.REOPEN))

        // Redacted copy includes formatted HH:mm time without leaking task title
        val zone = ZoneId.of("Asia/Shanghai")
        val timeMs = OffsetDateTime.parse("2026-12-02T09:30:00+08:00").toInstant().toEpochMilli()
        assertEquals("需确认待办 · 09:30", LockscreenPrivacy.redactedForKind(PresentationKind.NAGGING, timeMs, zone).title)
        assertEquals("强提醒 · 09:30", LockscreenPrivacy.redactedForKind(PresentationKind.ALARM_RINGING, timeMs, zone).title)
        assertEquals("计时进行中 · 至 09:30", LockscreenPrivacy.redactedForKind(PresentationKind.TIMER_RUNNING, timeMs, zone).title)
        assertEquals("计时已到点 · 原定 09:30", LockscreenPrivacy.redactedForKind(PresentationKind.TIMER_OVERTIME, timeMs, zone).title)
        assertEquals("3 条待办提醒", LockscreenPrivacy.redactedForKind(null, null, zone, count = 3).title)

        // Tile subtitle redaction
        assertEquals(
            "洗衣服 · 至 09:30",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
                isLocked = false,
                fullSubtitle = "洗衣服 · 至 09:30",
                redactedSubtitle = "计时进行中",
            ),
        )
        assertEquals(
            "计时进行中",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
                isLocked = true,
                fullSubtitle = "洗衣服 · 至 09:30",
                redactedSubtitle = "计时进行中",
            ),
        )
        assertEquals(
            "计时进行中",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET,
                isLocked = true,
                fullSubtitle = "洗衣服 · 至 09:30",
                redactedSubtitle = "计时进行中",
            ),
        )
        assertEquals(
            "洗衣服 · 至 09:30",
            LockscreenPrivacy.redactTileSubtitle(
                privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
                isLocked = true,
                fullSubtitle = "洗衣服 · 至 09:30",
                redactedSubtitle = "计时进行中",
            ),
        )
    }

    @Test
    fun `AiConfig formats friendly Chinese model labels for known models`() {
        assertEquals("DeepSeek 快速模型", AiConfig.formatFriendlyModelName("deepseek-flash"))
        assertEquals("DeepSeek Pro 模型", AiConfig.formatFriendlyModelName("deepseek-v4-pro"))
        assertEquals("DeepSeek 对话模型", AiConfig.formatFriendlyModelName("deepseek-chat"))
        assertEquals("DeepSeek 推理模型", AiConfig.formatFriendlyModelName("deepseek-reasoner"))
        assertEquals("在线模型", AiConfig.formatFriendlyModelName("  "))
        assertEquals("custom-model-x", AiConfig.formatFriendlyModelName("custom-model-x"))
    }
}
