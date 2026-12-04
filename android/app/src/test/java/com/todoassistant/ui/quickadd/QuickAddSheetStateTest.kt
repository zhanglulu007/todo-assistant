package com.todoassistant.ui.quickadd

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.ai.OfflineNaturalLanguageParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

/**
 * T-E1 / T-A3 / Q2-01..Q2-09: Verifies [QuickAddStateLogic] anti-regression invariants:
 * - Delayed DataStore defaultSettings emissions never overwrite manual user choices (Q2-07)
 * - Implicit NL ack never overrides default or user ack; explicit NL ack updates unless manual (Q2-01)
 * - Truncated share-title detection (Q2-08)
 * - Timer mode honors `timerDefaultAckMode` unless user manually overrides (Q2-09)
 */
class QuickAddSheetStateTest {

    private fun preview(ackMode: AckMode?, explicit: Boolean) = QuickAddNlPreview(
        cleanedTitle = "喝水",
        triggerType = TriggerType.ONCE,
        ackMode = ackMode,
        ackModeExplicit = explicit,
        summaryLabel = "1 分钟后",
    )

    @Test
    fun `delayed defaults emission updates ackMode only when neither manual nor explicit NL`() {
        // Initial cold emission while untouched -> adopts new default CONFIRM
        assertEquals(
            AckMode.CONFIRM,
            QuickAddStateLogic.resolveAckModeOnDefaultsEmission(
                currentAckMode = AckMode.NOTIFY,
                newDefaultAckMode = AckMode.CONFIRM,
                ackModeManuallyChosen = false,
                nlPreview = null,
            ),
        )
        // User manually picked ALARM -> delayed default emission MUST NOT clobber (Q2-07)
        assertEquals(
            AckMode.ALARM,
            QuickAddStateLogic.resolveAckModeOnDefaultsEmission(
                currentAckMode = AckMode.ALARM,
                newDefaultAckMode = AckMode.CONFIRM,
                ackModeManuallyChosen = true,
                nlPreview = null,
            ),
        )
        // User typed explicit "强提醒" in NL -> delayed default emission MUST NOT clobber
        assertEquals(
            AckMode.ALARM,
            QuickAddStateLogic.resolveAckModeOnDefaultsEmission(
                currentAckMode = AckMode.ALARM,
                newDefaultAckMode = AckMode.NOTIFY,
                ackModeManuallyChosen = false,
                nlPreview = preview(AckMode.ALARM, explicit = true),
            ),
        )
    }

    @Test
    fun `NL preview only overrides ackMode when explicit and not manually chosen`() {
        // Implicit NL ack (e.g. "1分钟后喝水" where parser filled default NOTIFY) -> keeps user's CONFIRM default (Q2-01)
        assertEquals(
            AckMode.CONFIRM,
            QuickAddStateLogic.resolveAckModeOnNlPreview(
                currentAckMode = AckMode.CONFIRM,
                ackModeManuallyChosen = false,
                nlPreview = preview(AckMode.NOTIFY, explicit = false),
            ),
        )
        // Explicit NL ack (e.g. "1分钟后强提醒喝水") -> upgrades to ALARM when not manually chosen
        assertEquals(
            AckMode.ALARM,
            QuickAddStateLogic.resolveAckModeOnNlPreview(
                currentAckMode = AckMode.CONFIRM,
                ackModeManuallyChosen = false,
                nlPreview = preview(AckMode.ALARM, explicit = true),
            ),
        )
        // Manual choice ALWAYS wins even over explicit NL ack
        assertEquals(
            AckMode.NOTIFY,
            QuickAddStateLogic.resolveAckModeOnNlPreview(
                currentAckMode = AckMode.NOTIFY,
                ackModeManuallyChosen = true,
                nlPreview = preview(AckMode.ALARM, explicit = true),
                defaultAckMode = AckMode.CONFIRM,
            ),
        )
        // Deleting explicit keyword reverts ackMode back to default when not manually chosen
        assertEquals(
            AckMode.CONFIRM,
            QuickAddStateLogic.resolveAckModeOnNlPreview(
                currentAckMode = AckMode.ALARM,
                ackModeManuallyChosen = false,
                nlPreview = preview(AckMode.NOTIFY, explicit = false),
                defaultAckMode = AckMode.CONFIRM,
            ),
        )
    }

    @Test
    fun `fast submit within debounce window honors on-demand explicit ackMode unless manually chosen`() {
        assertEquals(
            AckMode.ALARM,
            QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = AckMode.CONFIRM,
                isTimerMode = false,
                ackModeManuallyChosen = false,
                timerDefaultAckMode = AckMode.CONFIRM,
                onDemandExplicitAckMode = AckMode.ALARM,
            ),
        )
        assertEquals(
            AckMode.NOTIFY,
            QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = AckMode.NOTIFY,
                isTimerMode = false,
                ackModeManuallyChosen = true,
                timerDefaultAckMode = AckMode.CONFIRM,
                onDemandExplicitAckMode = AckMode.ALARM,
            ),
        )
    }

    @Test
    fun `submit ackMode uses visible task mode or timerDefaultAckMode unless manually chosen`() {
        // Task mode uses exact visible selectedAckMode
        assertEquals(
            AckMode.CONFIRM,
            QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = AckMode.CONFIRM,
                isTimerMode = false,
                ackModeManuallyChosen = false,
                timerDefaultAckMode = AckMode.ALARM,
            ),
        )
        // Timer mode uses timerDefaultAckMode when untouched (Q2-09)
        assertEquals(
            AckMode.ALARM,
            QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = AckMode.NOTIFY,
                isTimerMode = true,
                ackModeManuallyChosen = false,
                timerDefaultAckMode = AckMode.ALARM,
            ),
        )
        // Timer mode respects manual override
        assertEquals(
            AckMode.NOTIFY,
            QuickAddStateLogic.resolveSubmitAckMode(
                selectedAckMode = AckMode.NOTIFY,
                isTimerMode = true,
                ackModeManuallyChosen = true,
                timerDefaultAckMode = AckMode.ALARM,
            ),
        )
    }

    @Test
    fun `detects truncated share titles ending in ellipsis`() {
        assertTrue(QuickAddStateLogic.isTruncatedTitle("一篇很长的公众号文章标题…"))
        assertTrue(QuickAddStateLogic.isTruncatedTitle("Long article title...  "))
        assertFalse(QuickAddStateLogic.isTruncatedTitle("明天上午十点开会"))
    }

    @Test
    fun `offline NL parser distinguishes implicit vs explicit ackMode for Q2-01`() {
        val nowMs = OffsetDateTime.parse("2026-12-02T14:00:00+08:00").toInstant().toEpochMilli()
        val implicitPlan = OfflineNaturalLanguageParser.parse(
            inputText = "1分钟后喝水",
            nowMs = nowMs,
            timezone = "Asia/Shanghai",
            defaultAckMode = AckMode.CONFIRM,
        )
        val implicitOp = implicitPlan.operations.first()
        assertFalse("Implicit input must have ackModeExplicit=false", implicitOp.ackModeExplicit)
        assertEquals(AckMode.CONFIRM, implicitOp.ackMode)

        val explicitPlan = OfflineNaturalLanguageParser.parse(
            inputText = "1分钟后强提醒吃药",
            nowMs = nowMs,
            timezone = "Asia/Shanghai",
            defaultAckMode = AckMode.NOTIFY,
        )
        val explicitOp = explicitPlan.operations.first()
        assertTrue("Explicit '强提醒' must set ackModeExplicit=true", explicitOp.ackModeExplicit)
        assertEquals(AckMode.ALARM, explicitOp.ackMode)
    }
}
