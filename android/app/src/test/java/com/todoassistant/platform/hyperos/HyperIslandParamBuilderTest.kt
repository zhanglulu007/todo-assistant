package com.todoassistant.platform.hyperos

import com.todoassistant.data.preferences.DevicePreferencesRepository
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
    fun `timer running builds 05 Glass chatInfo param_v2 with circular actions, sleek gradient progress, and crisp single-line island under 3KB`() {
        val nowMs = 1_799_999_000_000L
        val dueAt = 1_800_000_000_000L
        val totalMs = 2_700_000L
        val model = PresentationModel(
            kind = PresentationKind.TIMER_RUNNING,
            title = "洗衣机快洗",
            subtitle = "预计 21:30 完成",
            accent = PresentationAccent.WARNING,
            icon = PresentationIcon.TIMER,
            chronometer = ChronoSpec(baseEpochMs = dueAt, countDown = true),
            progress = 0.45f,
            actions = listOf(
                PresentationAction(PresentationActionKind.DONE, "完成", isPrimary = true),
                PresentationAction(PresentationActionKind.EXTEND_10M, "+10 分钟", isPrimary = false),
            ),
        )

        val raw = HyperIslandParamBuilder.buildParamJson(
            model = model,
            scene = HyperIslandScene.TIMER_RUNNING,
            nowMs = nowMs,
            timerTotalMs = totalMs,
        )
        assertTrue(
            "Payload must stay below 3KB limit, actual=${raw.toByteArray(Charsets.UTF_8).size}",
            raw.toByteArray(Charsets.UTF_8).size < HyperIslandParamBuilder.MAX_JSON_BYTES,
        )

        val v2 = json.parseToJsonElement(raw).jsonObject.getValue("param_v2").jsonObject
        assertEquals(1, v2.getValue("protocol").jsonPrimitive.int)
        assertEquals("todo_timer", v2.getValue("business").jsonPrimitive.content)
        assertEquals("template_v2", v2.getValue("scene").jsonPrimitive.content)
        assertFalse(v2.getValue("enableFloat").jsonPrimitive.boolean)

        // Focus Card chatInfo (05 Glass squircle without duplicate corner badge + bold title + live chronometer)
        val chatInfo = v2.getValue("chatInfo").jsonObject
        assertEquals("洗衣机快洗", chatInfo.getValue("title").jsonPrimitive.content)
        assertEquals("", chatInfo.getValue("content").jsonPrimitive.content)
        assertEquals(HyperIslandParamBuilder.PIC_KEY_HERO, chatInfo.getValue("picProfile").jsonPrimitive.content)
        assertEquals("none", chatInfo.getValue("appIconPkg").jsonPrimitive.content)
        assertEquals(-1, chatInfo.getValue("timerInfo").jsonObject.getValue("timerType").jsonPrimitive.int)

        // Focus Card circular actions in area_c (secondary first, primary second, linked to miui.focus.action_1/2)
        val actions = v2.getValue("actions").jsonArray
        assertEquals(2, actions.size)
        assertEquals(0, actions[0].jsonObject.getValue("type").jsonPrimitive.int)
        assertEquals(HyperIslandParamBuilder.ACTION_KEY_1, actions[0].jsonObject.getValue("action").jsonPrimitive.content)
        assertEquals("+10 分钟", actions[0].jsonObject.getValue("actionTitle").jsonPrimitive.content)
        assertEquals(HyperIslandParamBuilder.PIC_KEY_ACT1, actions[0].jsonObject.getValue("actionIcon").jsonPrimitive.content)
        assertEquals(HyperIslandParamBuilder.ACTION_KEY_2, actions[1].jsonObject.getValue("action").jsonPrimitive.content)
        assertEquals("完成", actions[1].jsonObject.getValue("actionTitle").jsonPrimitive.content)
        assertEquals(HyperIslandParamBuilder.PIC_KEY_ACT2, actions[1].jsonObject.getValue("actionIcon").jsonPrimitive.content)

        // Focus Card progressInfo in area_d (sleek 05 Glass sky-blue-to-indigo gradient without stretched picForward thumb)
        val progressInfo = v2.getValue("progressInfo").jsonObject
        assertEquals(45, progressInfo.getValue("progress").jsonPrimitive.int)
        assertEquals("#38BDF8", progressInfo.getValue("colorProgress").jsonPrimitive.content)
        assertEquals("#4F46E5", progressInfo.getValue("colorProgressEnd").jsonPrimitive.content)
        assertFalse(progressInfo.containsKey("picForward"))
        assertFalse(v2.containsKey("textButton"))

        val island = v2.getValue("param_island").jsonObject
        assertEquals(1, island.getValue("islandProperty").jsonPrimitive.int)
        assertEquals("#60A5FA", island.getValue("highlightColor").jsonPrimitive.content)

        // Small island carries circular combinePicInfo with progress
        val smallCombine = island.getValue("smallIslandArea").jsonObject.getValue("combinePicInfo").jsonObject
        assertEquals(45, smallCombine.getValue("progressInfo").jsonObject.getValue("progress").jsonPrimitive.int)

        // Big island carries crisp single-line imageTextInfoLeft (no cramped subtitle) & highlighted live countdown
        val big = island.getValue("bigIslandArea").jsonObject
        val left = big.getValue("imageTextInfoLeft").jsonObject
        assertEquals(1, left.getValue("type").jsonPrimitive.int)
        val leftText = left.getValue("textInfo").jsonObject
        assertEquals("洗衣机快洗", leftText.getValue("title").jsonPrimitive.content)
        assertFalse(leftText.containsKey("content"))

        val digitInfo = big.getValue("sameWidthDigitInfo").jsonObject
        assertTrue(digitInfo.getValue("showHighlightColor").jsonPrimitive.boolean)
        val timerInfo = digitInfo.getValue("timerInfo").jsonObject
        assertEquals(-1, timerInfo.getValue("timerType").jsonPrimitive.int)
        assertEquals(dueAt, timerInfo.getValue("timerWhen").jsonPrimitive.long)
        assertEquals(nowMs, timerInfo.getValue("timerSystemCurrent").jsonPrimitive.long)
        assertEquals(totalMs, timerInfo.getValue("timerTotal").jsonPrimitive.long)
    }

    @Test
    fun `timer overtime sets count-up chronometer, red colors, islandProperty 2 and enableFloat`() {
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
        assertEquals("#FF6961", v2.getValue("progressInfo").jsonObject.getValue("colorProgress").jsonPrimitive.content)

        val island = v2.getValue("param_island").jsonObject
        assertEquals(2, island.getValue("islandProperty").jsonPrimitive.int)
        assertEquals("#FF6961", island.getValue("highlightColor").jsonPrimitive.content)
        val timerInfo = island
            .getValue("bigIslandArea").jsonObject
            .getValue("sameWidthDigitInfo").jsonObject
            .getValue("timerInfo").jsonObject
        assertEquals(1, timerInfo.getValue("timerType").jsonPrimitive.int)
    }

    @Test
    fun `alarm ringing sets islandProperty 2, caps buttons to 2, and truncates excessively long titles under 3KB`() {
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
        assertEquals(HyperIslandParamBuilder.PIC_KEY_HERO, v2.getValue("picInfo").jsonObject.getValue("pic").jsonPrimitive.content)
        assertEquals(2, v2.getValue("textButton").jsonArray.size)

        val island = v2.getValue("param_island").jsonObject
        assertEquals(2, island.getValue("islandProperty").jsonPrimitive.int)
        assertTrue(island.getValue("smallIslandArea").jsonObject.containsKey("picInfo"))
        assertTrue(island.getValue("bigIslandArea").jsonObject.containsKey("textInfo"))
    }

    @Test
    fun `private and secret lockscreen privacy redact sensitive title and downgrade secret islandProperty`() {
        val model = PresentationModel(
            kind = PresentationKind.TIMER_RUNNING,
            title = "机密项目汇报",
            subtitle = "预计 15:00 完成",
            accent = PresentationAccent.ACCENT,
            icon = PresentationIcon.TIMER,
            chronometer = ChronoSpec(baseEpochMs = 1_800_000_000_000L, countDown = true),
            progress = 0.5f,
        )

        val privateJson = HyperIslandParamBuilder.buildParamJson(
            model = model,
            scene = HyperIslandScene.TIMER_RUNNING,
            privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
            showNotificationInShade = false,
        )
        assertFalse(privateJson.contains("机密项目汇报"))
        assertTrue(privateJson.contains("计时进行中"))
        val privateV2 = json.parseToJsonElement(privateJson).jsonObject.getValue("param_v2").jsonObject
        assertFalse(privateV2.getValue("isShowNotification").jsonPrimitive.boolean)

        val secretAlarmJson = HyperIslandParamBuilder.buildParamJson(
            model = model.copy(kind = PresentationKind.ALARM_RINGING, chronometer = null, progress = null),
            scene = HyperIslandScene.ALARM_RINGING,
            privacyMode = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_SECRET,
        )
        assertFalse(secretAlarmJson.contains("机密项目汇报"))
        val v2 = json.parseToJsonElement(secretAlarmJson).jsonObject.getValue("param_v2").jsonObject
        assertEquals(1, v2.getValue("param_island").jsonObject.getValue("islandProperty").jsonPrimitive.int)
    }
}
