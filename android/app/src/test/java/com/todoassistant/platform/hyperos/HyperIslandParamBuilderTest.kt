package com.todoassistant.platform.hyperos

import com.todoassistant.domain.presentation.ChronoSpec
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationAction
import com.todoassistant.domain.presentation.PresentationActionKind
import com.todoassistant.domain.presentation.PresentationIcon
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.PresentationModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HyperIslandParamBuilderTest {

    private val json = Json

    @Test
    fun `timer running builds valid param_v2 with countdown chronometer and stays under 3KB`() {
        val dueAt = 1_800_000_000_000L
        val model = PresentationModel(
            kind = PresentationKind.TIMER_RUNNING,
            title = "洗衣机快洗",
            subtitle = "预计 21:30 结束",
            accent = PresentationAccent.WARNING,
            icon = PresentationIcon.TIMER,
            chronometer = ChronoSpec(baseEpochMs = dueAt, countDown = true),
            progress = 0.45f,
            actions = listOf(
                PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                PresentationAction(PresentationActionKind.EXTEND_5M, "+5分", isPrimary = false),
            ),
        )

        val raw = HyperIslandParamBuilder.buildParamJson(model, HyperIslandScene.TIMER_RUNNING)
        assertTrue(
            "Payload must stay below 3KB limit, actual=${raw.toByteArray(Charsets.UTF_8).size}",
            raw.toByteArray(Charsets.UTF_8).size < HyperIslandParamBuilder.MAX_JSON_BYTES,
        )

        val root = json.parseToJsonElement(raw).jsonObject
        val v2 = root.getValue("param_v2").jsonObject
        assertEquals(1, v2.getValue("protocol").jsonPrimitive.int)
        assertEquals("todo_timer", v2.getValue("business").jsonPrimitive.content)
        assertFalse(v2.getValue("enableFloat").jsonPrimitive.boolean)

        val island = v2.getValue("param_island").jsonObject
        assertEquals(1, island.getValue("islandProperty").jsonPrimitive.int)

        val smallTimer = island
            .getValue("smallIslandArea").jsonObject
            .getValue("sameWidthDigitInfo").jsonObject
            .getValue("timerInfo").jsonObject
        assertEquals(-1, smallTimer.getValue("timerType").jsonPrimitive.int)
        assertEquals(dueAt, smallTimer.getValue("timerWhen").jsonPrimitive.long)

        val big = island.getValue("bigIslandArea").jsonObject
        assertEquals(45, big.getValue("progressInfo").jsonObject.getValue("progress").jsonPrimitive.int)
        assertEquals(2, big.getValue("actions").jsonArray.size)
    }

    @Test
    fun `timer overtime sets count-up chronometer and red reach color with enableFloat`() {
        val dueAt = 1_800_000_000_000L
        val model = PresentationModel(
            kind = PresentationKind.TIMER_OVERTIME,
            title = "蒸蛋",
            subtitle = "已超时，点击完成",
            accent = PresentationAccent.DANGER,
            icon = PresentationIcon.TIMER,
            chronometer = ChronoSpec(baseEpochMs = dueAt, countDown = false),
            progress = 1.0f,
            actions = listOf(PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true)),
        )

        val raw = HyperIslandParamBuilder.buildParamJson(model, HyperIslandScene.TIMER_OVERTIME)
        assertTrue(raw.toByteArray(Charsets.UTF_8).size < HyperIslandParamBuilder.MAX_JSON_BYTES)

        val v2 = json.parseToJsonElement(raw).jsonObject.getValue("param_v2").jsonObject
        assertEquals("todo_timer_overtime", v2.getValue("business").jsonPrimitive.content)
        assertTrue(v2.getValue("enableFloat").jsonPrimitive.boolean)

        val smallTimer = v2.getValue("param_island").jsonObject
            .getValue("smallIslandArea").jsonObject
            .getValue("sameWidthDigitInfo").jsonObject
            .getValue("timerInfo").jsonObject
        assertEquals(1, smallTimer.getValue("timerType").jsonPrimitive.int)

        val colorReach = v2.getValue("param_island").jsonObject
            .getValue("bigIslandArea").jsonObject
            .getValue("progressInfo").jsonObject
            .getValue("colorReach").jsonPrimitive.content
        assertEquals("#FFFF3B30", colorReach)
    }

    @Test
    fun `alarm ringing sets islandProperty 2 and truncates excessively long titles safely under 3KB`() {
        val veryLongTitle = "超长强提醒标题".repeat(80)
        val veryLongSub = "超长描述说明".repeat(80)
        val model = PresentationModel(
            kind = PresentationKind.ALARM_RINGING,
            title = veryLongTitle,
            subtitle = veryLongSub,
            accent = PresentationAccent.DANGER,
            icon = PresentationIcon.ALARM,
            actions = listOf(
                PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                PresentationAction(PresentationActionKind.SNOOZE_10M, "稍后10分", isPrimary = false),
                PresentationAction(PresentationActionKind.ACKNOWLEDGE, "忽略", isPrimary = false),
            ),
        )

        val raw = HyperIslandParamBuilder.buildParamJson(model, HyperIslandScene.ALARM_RINGING)
        val byteLen = raw.toByteArray(Charsets.UTF_8).size
        assertTrue("Long titles must be capped well under 3KB, actual=$byteLen", byteLen < HyperIslandParamBuilder.MAX_JSON_BYTES)

        val v2 = json.parseToJsonElement(raw).jsonObject.getValue("param_v2").jsonObject
        assertEquals("todo_alarm", v2.getValue("business").jsonPrimitive.content)
        assertTrue(v2.getValue("enableFloat").jsonPrimitive.boolean)

        val island = v2.getValue("param_island").jsonObject
        assertEquals(2, island.getValue("islandProperty").jsonPrimitive.int)
        // Actions capped to max 2
        assertEquals(2, island.getValue("bigIslandArea").jsonObject.getValue("actions").jsonArray.size)
        // Non-chronometer falls back to combinePicInfo
        assertTrue(island.getValue("smallIslandArea").jsonObject.containsKey("combinePicInfo"))
    }
}
