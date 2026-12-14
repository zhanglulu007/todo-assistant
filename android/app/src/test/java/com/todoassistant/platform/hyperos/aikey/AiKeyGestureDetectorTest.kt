package com.todoassistant.platform.hyperos.aikey

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AiKeyGestureDetectorTest {

    private class FakeScheduler : AiKeyTimerScheduler {
        private var currentMs = 0L
        private data class ScheduledTask(
            val dueMs: Long,
            val task: () -> Unit,
            var cancelled: Boolean = false,
        )
        private val queue = ArrayList<ScheduledTask>()

        override fun nowMs(): Long = currentMs

        override fun schedule(delayMs: Long, task: () -> Unit): AiKeyTimerHandle {
            val item = ScheduledTask(dueMs = currentMs + delayMs, task = task)
            queue.add(item)
            return object : AiKeyTimerHandle {
                override fun cancel() {
                    item.cancelled = true
                }
            }
        }

        fun advanceBy(ms: Long) {
            val target = currentMs + ms
            while (true) {
                val next = queue
                    .filter { !it.cancelled && it.dueMs <= target }
                    .minByOrNull { it.dueMs }
                    ?: break
                queue.remove(next)
                currentMs = next.dueMs
                next.task.invoke()
            }
            currentMs = target
        }
    }

    private class RecordingListener : AiKeyGestureListener {
        val events = ArrayList<String>()
        override fun onSingleClick() { events.add("SINGLE") }
        override fun onDoubleClick() { events.add("DOUBLE") }
        override fun onLongPressStart() { events.add("LONG_START") }
        override fun onLongPressEnd(holdAfterTriggerMs: Long) { events.add("LONG_END:$holdAfterTriggerMs") }
    }

    @Test
    fun `parses 24-byte arm64 evdev AI key down and up events and ignores volume up`() {
        val downBytes = buildInputEvent(sec = 67639L, usec = 432355L, type = 1, code = 689, value = 1)
        val upBytes = buildInputEvent(sec = 67639L, usec = 783596L, type = 1, code = 689, value = 0)
        val volUpBytes = buildInputEvent(sec = 67640L, usec = 1000L, type = 1, code = 115, value = 1)

        val down = EvdevInputEvent.parse64Bit(downBytes)
        val up = EvdevInputEvent.parse64Bit(upBytes)
        val volUp = EvdevInputEvent.parse64Bit(volUpBytes)

        assertNotNull(down)
        assertTrue(down!!.isAiKeyDown)
        assertFalse(down.isAiKeyUp)
        assertEquals(67639_432L, down.timestampMs)

        assertNotNull(up)
        assertTrue(up!!.isAiKeyUp)
        assertFalse(up.isAiKeyDown)

        assertNotNull(volUp)
        assertFalse(volUp!!.isAiKeyDown)
        assertFalse(volUp.isAiKeyUp)
    }

    @Test
    fun `discovers event5 containing 02b1 from real Xiaomi 18 getevent -p output`() {
        val sample = """
            add device 1: /dev/input/event4
              name:     "pmic_pwrkey_resin_bark"
              events:
                KEY (0001): 0072  0074
            add device 2: /dev/input/event5
              name:     "gpio-keys"
              events:
                KEY (0001): 0073  02b1
              input props:
                <none>
        """.trimIndent()

        assertEquals("/dev/input/event5", EvdevDeviceDiscovery.findAiKeyDevicePath(sample))
        assertNull(EvdevDeviceDiscovery.findAiKeyDevicePath("add device 1: /dev/input/event4\n  KEY (0001): 0072"))
    }

    @Test
    fun `parses Alipay 胖乖生活 pinned desktop shortcut from dumpsys shortcut`() {
        val sample = """
          ShortcutInfo {id=2018072460764274, flags=0x8a [PinIc-fStr]
            packageName=com.eg.android.AlipayGphone
            activity=ComponentInfo{com.eg.android.AlipayGphone/com.eg.android.AlipayGphone.AlipayLogin}
            shortLabel=胖乖生活, resId=0[null]
            longLabel=胖乖生活, resId=0[null]
            intents=[Intent { act=android.intent.action.VIEW cat=[android.intent.category.DEFAULT] dat=alipays://platformapi/... flg=0x14000000 cmp=com.eg.android.AlipayGphone/com.alipay.mobile.framework.service.common.SchemeStartActivity.alias }/PersistableBundle[{fromDesktop=true}]]
          ShortcutInfo {id=99999999, flags=0x0 [Dyn]
            packageName=com.eg.android.AlipayGphone
            shortLabel=非桌面快捷方式, resId=0[null]
        """.trimIndent()

        val parsed = PinnedShortcutParser.parse(sample)
        assertEquals(1, parsed.size)
        assertEquals("胖乖生活", parsed[0].label)
        assertEquals(AiKeyAction.PANGGUAI_ALIPAY_URI, parsed[0].launchUri)
        assertTrue(parsed[0].fromDesktop)
    }

    @Test
    fun `default config fires double click immediately on 2nd down and never fires single click`() {
        val scheduler = FakeScheduler()
        val listener = RecordingListener()
        val detector = AiKeyGestureDetector(
            scheduler = scheduler,
            listener = listener,
            initialConfig = AiKeyDetectorConfig.from(AiKeyConfig(enabled = true)),
        )

        // Real Xiaomi 18 double-click timing: 102ms down, 104ms gap, 114ms down
        detector.onKeyDown()
        scheduler.advanceBy(102)
        detector.onKeyUp()
        scheduler.advanceBy(104)
        detector.onKeyDown()

        assertEquals(listOf("DOUBLE"), listener.events)

        scheduler.advanceBy(114)
        detector.onKeyUp()
        scheduler.advanceBy(1000)

        assertEquals(listOf("DOUBLE"), listener.events)
    }

    @Test
    fun `natural 351ms single click does not falsely trigger 480ms long press`() {
        val scheduler = FakeScheduler()
        val listener = RecordingListener()
        val cfg = AiKeyConfig(
            enabled = true,
            singleClickAction = AiKeyAction.TODO_QUICK_ADD,
            doubleClickAction = AiKeyAction.PANGGUAI_ALIPAY,
            longPressAction = AiKeyAction.TODO_VOICE_INPUT,
            longPressTimeoutMs = 480L,
            doubleClickTimeoutMs = 300L,
        )
        val detector = AiKeyGestureDetector(scheduler, listener, AiKeyDetectorConfig.from(cfg))

        detector.onKeyDown()
        scheduler.advanceBy(351)
        detector.onKeyUp()

        // Waiting inside double-click window
        assertTrue(listener.events.isEmpty())

        scheduler.advanceBy(300)
        assertEquals(listOf("SINGLE"), listener.events)
    }

    @Test
    fun `long press triggers at 480ms and reports holdAfterTriggerMs on release`() {
        val scheduler = FakeScheduler()
        val listener = RecordingListener()
        val detector = AiKeyGestureDetector(
            scheduler = scheduler,
            listener = listener,
            initialConfig = AiKeyDetectorConfig.from(AiKeyConfig(enabled = true)),
        )

        detector.onKeyDown()
        scheduler.advanceBy(479)
        assertTrue(listener.events.isEmpty())

        scheduler.advanceBy(1)
        assertEquals(listOf("LONG_START"), listener.events)

        // User keeps holding for 2000ms while speaking, then releases
        scheduler.advanceBy(2000)
        detector.onKeyUp()

        assertEquals(listOf("LONG_START", "LONG_END:2000"), listener.events)
    }

    @Test
    fun `screen off press is cleanly ignored when shouldProcess is false`() {
        val scheduler = FakeScheduler()
        val listener = RecordingListener()
        val cfg = AiKeyConfig(
            enabled = true,
            singleClickAction = AiKeyAction.TODO_QUICK_ADD,
            doubleClickAction = AiKeyAction.PANGGUAI_ALIPAY,
            longPressAction = AiKeyAction.TODO_VOICE_INPUT,
        )
        val detector = AiKeyGestureDetector(scheduler, listener, AiKeyDetectorConfig.from(cfg))

        detector.onKeyDown(shouldProcess = false)
        scheduler.advanceBy(800)
        detector.onKeyUp()
        scheduler.advanceBy(500)

        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `single click waits out system double click window without misfiring`() {
        val scheduler = FakeScheduler()
        val listener = RecordingListener()
        val cfg = AiKeyConfig(
            enabled = true,
            singleClickAction = AiKeyAction.TODO_QUICK_ADD,
            doubleClickAction = AiKeyAction.SYSTEM_DEFAULT,
            longPressAction = AiKeyAction.SYSTEM_DEFAULT,
        )
        val detector = AiKeyGestureDetector(scheduler, listener, AiKeyDetectorConfig.from(cfg))

        // User performs a HyperOS native double click
        detector.onKeyDown()
        scheduler.advanceBy(100)
        detector.onKeyUp()
        scheduler.advanceBy(100)
        detector.onKeyDown()
        scheduler.advanceBy(100)
        detector.onKeyUp()
        scheduler.advanceBy(500)

        // Must NOT falsely fire SINGLE
        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `AiKeyConfig JSON round-trip preserves defaults for 胖乖生活 scan and voice input`() {
        val original = AiKeyConfig(enabled = true)
        val encoded = AiKeyJson.encodeToString(original)
        val decoded = AiKeyJson.decodeFromString<AiKeyConfig>(encoded)

        assertEquals(original, decoded)
        assertEquals("胖乖生活 · 扫一扫", decoded.doubleClickAction.label)
        assertEquals(AiKeyAction.PANGGUAI_ALIPAY_URI, decoded.doubleClickAction.target)
        assertEquals("扫一扫", decoded.doubleClickAction.autoTapText)
        assertEquals("XRiverActivity", decoded.doubleClickAction.autoTapRequiredActivity)
        assertEquals("ToolsCaptureActivity", decoded.doubleClickAction.autoTapDoneActivity)
        assertEquals(AiKeyActionType.TODO_VOICE_INPUT, decoded.longPressAction.type)
        assertEquals(AiKeyHapticStyle.CRISP_CLICK, decoded.hapticStyle)
        assertTrue(decoded.voiceFloatingCardEnabled)
    }

    @Test
    fun `legacy AiKeyConfig JSON without hapticStyle or voiceFloatingCardEnabled decodes safely with new defaults`() {
        val legacyJson = """
            {"enabled":true,"hapticFeedbackEnabled":true,"allowWhenScreenOff":false,"holdToStopVoiceEnabled":true}
        """.trimIndent()
        val decoded = AiKeyJson.decodeFromString<AiKeyConfig>(legacyJson)

        assertTrue(decoded.enabled)
        assertEquals(AiKeyHapticStyle.CRISP_CLICK, decoded.hapticStyle)
        assertTrue(decoded.voiceFloatingCardEnabled)
        // Verify every haptic preset maps to valid HAL prebaked effect IDs (0..5)
        AiKeyHapticStyle.entries.forEach { style ->
            assertTrue(style.clickEffectId in 0..5)
            assertTrue(style.longPressEffectId in 0..5)
            assertTrue(style.releaseEffectId in 0..5)
        }
    }

    @Test
    fun `parses topResumedActivity component from dumpsys activity activities`() {
        val sample = """
            mResumedActivity: ActivityRecord{...}
              topResumedActivity=ActivityRecord{126444313 u0 com.eg.android.AlipayGphone/com.alipay.mobile.scan.as.tool.ToolsCaptureActivity t429}
        """.trimIndent()
        assertEquals(
            "com.eg.android.AlipayGphone/com.alipay.mobile.scan.as.tool.ToolsCaptureActivity",
            AiKeyDaemonService.parseTopResumedActivityComponent(sample),
        )
    }

    private fun buildInputEvent(sec: Long, usec: Long, type: Int, code: Int, value: Int): ByteArray {
        val bb = ByteBuffer.allocate(EvdevInputEvent.STRUCT_SIZE_64BIT).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(sec)
        bb.putLong(usec)
        bb.putShort(type.toShort())
        bb.putShort(code.toShort())
        bb.putInt(value)
        return bb.array()
    }
}
