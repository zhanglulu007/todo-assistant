package com.todoassistant.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAddTextParserTest {

    @Test
    fun parsesBlankAndNullInputs() {
        assertEquals(ParsedQuickAddText("", ""), QuickAddTextParser.parse(null))
        assertEquals(ParsedQuickAddText("", ""), QuickAddTextParser.parse("   \r\n\t  "))
    }

    @Test
    fun parsesSingleLineText() {
        val parsed = QuickAddTextParser.parse("  明天上午 10 点提交季度报表  ")
        assertEquals("明天上午 10 点提交季度报表", parsed.title)
        assertEquals("", parsed.notes)
    }

    @Test
    fun parsesMultiLineTextWithLeadingBlanksAndCrlf() {
        val raw = "\r\n  准备周会材料 \r\n\r\n 1. 汇总进度\r\n 2. 确认风险项 \r\n"
        val parsed = QuickAddTextParser.parse(raw)
        assertEquals("准备周会材料", parsed.title)
        assertEquals("1. 汇总进度\n2. 确认风险项", parsed.notes)
    }

    @Test
    fun parsesUrlOnlyIntoSmartTitleAndNotes() {
        val url = "https://www.github.com/example/todo-assistant/issues/42"
        val parsed = QuickAddTextParser.parse(url)
        assertEquals("查看 github.com", parsed.title)
        assertEquals(url, parsed.notes)
    }

    @Test
    fun truncatesLongSingleLineAndKeepsFullTextInNotes() {
        val longText = "这是一段非常非常长的分享文本用于测试当第一行超过八十个字符时是否能够被正确截断为简短清晰的标题同时将完整的原始正文内容保留在备注字段里面以免丢失任何重要上下文信息"
        assertTrue(longText.length > QuickAddTextParser.MAX_TITLE_LENGTH)

        val parsed = QuickAddTextParser.parse(longText)
        assertTrue(parsed.title.length <= QuickAddTextParser.MAX_TITLE_LENGTH)
        assertTrue(parsed.title.endsWith("…"))
        assertEquals(longText, parsed.notes)
    }

    @Test
    fun usesExplicitSubjectWhenProvided() {
        val parsed = QuickAddTextParser.parse(
            rawText = "https://developer.android.com/develop/ui/views/notifications/live-update",
            subject = "Android 16 Live Updates 指南",
        )
        assertEquals("Android 16 Live Updates 指南", parsed.title)
        assertEquals("https://developer.android.com/develop/ui/views/notifications/live-update", parsed.notes)
    }
}
