package com.todoassistant.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-E1 / T-C2 / W2-07 / S2-07: Verifies [TimerEmojiGuesser] keyword buckets and explicit custom emoji priority.
 */
class TimerEmojiGuesserTest {

    @Test
    fun `guesses matching emoji across all nine keyword families`() {
        assertEquals("🧺", TimerEmojiGuesser.guess("洗衣服"))
        assertEquals("🧺", TimerEmojiGuesser.guess("洗碗机烘干"))
        assertEquals("🍅", TimerEmojiGuesser.guess("番茄专注 25 分钟"))
        assertEquals("🍅", TimerEmojiGuesser.guess("Deep Focus Pomodoro"))
        assertEquals("☕", TimerEmojiGuesser.guess("手冲咖啡"))
        assertEquals("☕", TimerEmojiGuesser.guess("泡茶"))
        assertEquals("🍚", TimerEmojiGuesser.guess("煮面"))
        assertEquals("🍚", TimerEmojiGuesser.guess("水煮蛋"))
        assertEquals("🏃", TimerEmojiGuesser.guess("夜跑运动"))
        assertEquals("🧴", TimerEmojiGuesser.guess("敷面膜"))
        assertEquals("😴", TimerEmojiGuesser.guess("午睡小憩"))
        assertEquals("💊", TimerEmojiGuesser.guess("吃药提醒"))
        assertEquals("💼", TimerEmojiGuesser.guess("产品评审会议"))
    }

    @Test
    fun `falls back to default stopwatch for unknown or blank titles`() {
        assertEquals(TimerEmojiGuesser.DEFAULT_EMOJI, TimerEmojiGuesser.guess("自定义倒计时"))
        assertEquals(TimerEmojiGuesser.DEFAULT_EMOJI, TimerEmojiGuesser.guess("   "))
    }

    @Test
    fun `preserves explicit non-default custom emoji and guesses when explicit is null or default`() {
        assertEquals("🔥", TimerEmojiGuesser.guess("洗衣服", explicitEmoji = "🔥"))
        assertEquals("🧺", TimerEmojiGuesser.guess("洗衣服", explicitEmoji = null))
        assertEquals("🧺", TimerEmojiGuesser.guess("洗衣服", explicitEmoji = TimerEmojiGuesser.DEFAULT_EMOJI))
        assertEquals("🧺", TimerEmojiGuesser.guess("洗衣服", explicitEmoji = "  "))
    }
}
