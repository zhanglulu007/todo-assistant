package com.todoassistant.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies all v1.1 `todoassistant://` deep link patterns (`02-交互与易用性改造.md` §1.3, U-06).
 */
class LaunchRequestTest {

    @Test
    fun `parses occurrence, task, tab, quickadd, assistant voice, reliability, and editor draft URIs`() {
        assertEquals(
            LaunchRequest.OpenOccurrence("occ-123"),
            LaunchRequest.parseUriString("todoassistant://occurrence/occ-123"),
        )
        assertEquals(
            LaunchRequest.OpenTask("task-456"),
            LaunchRequest.parseUriString("todoassistant://task/task-456"),
        )
        assertEquals(
            LaunchRequest.OpenTab("plan", "inbox"),
            LaunchRequest.parseUriString("todoassistant://tab/plan?segment=inbox"),
        )
        // Legacy "all" maps cleanly to "plan" (D1)
        assertEquals(
            LaunchRequest.OpenTab("plan", null),
            LaunchRequest.parseUriString("todoassistant://tab/all"),
        )
        assertEquals(
            LaunchRequest.OpenQuickAdd(mode = "timer", text = "煮面"),
            LaunchRequest.parseUriString("todoassistant://quickadd?mode=timer&text=%E7%85%AE%E9%9D%A2"),
        )
        assertEquals(
            LaunchRequest.OpenAssistantVoice(autoStartVoice = true),
            LaunchRequest.parseUriString("todoassistant://assistant?voice=1"),
        )
        assertEquals(
            LaunchRequest.StopAssistantVoice,
            LaunchRequest.parseUriString("todoassistant://assistant?voice=stop"),
        )
        assertEquals(
            LaunchRequest.OpenTab("ai"),
            LaunchRequest.parseUriString("todoassistant://assistant"),
        )
        assertEquals(
            LaunchRequest.OpenReliability,
            LaunchRequest.parseUriString("todoassistant://settings/reliability"),
        )
        assertEquals(
            LaunchRequest.OpenDndSettings,
            LaunchRequest.parseUriString("todoassistant://settings/dnd"),
        )
        assertEquals(
            LaunchRequest.OpenAiKeySettings,
            LaunchRequest.parseUriString("todoassistant://settings/ai_key"),
        )
        assertEquals(
            LaunchRequest.OpenEditorWithDraft("""{"title":"买牛奶"}"""),
            LaunchRequest.parseUriString("todoassistant://editor?draft=%7B%22title%22%3A%22%E4%B9%B0%E7%89%9B%E5%A5%B6%22%7D"),
        )
    }

    @Test
    fun `parses digest clear query params on occurrence and tab deep links`() {
        assertEquals(
            LaunchRequest.OpenOccurrence("occ-99", clearDigest = "notified_digest"),
            LaunchRequest.parseUriString("todoassistant://occurrence/occ-99?clear=notified_digest"),
        )
        assertEquals(
            LaunchRequest.OpenTab("today", segment = null, clearDigest = "dnd_digest"),
            LaunchRequest.parseUriString("todoassistant://tab/today?clear=dnd_digest"),
        )
        assertEquals(
            LaunchRequest.OpenTab("today", segment = null, clearDigest = "notified_digest"),
            LaunchRequest.parseUriString("todoassistant://tab/today?clear=notified_digest"),
        )
    }

    @Test
    fun `rejects non-app schemes and malformed paths`() {
        assertNull(LaunchRequest.parseUriString("https://example.com/occurrence/1"))
        assertNull(LaunchRequest.parseUriString("todoassistant://occurrence/"))
        assertNull(LaunchRequest.parseUriString("todoassistant://unknown/foo"))
        assertNull(LaunchRequest.parseUriString(null))
        assertNull(LaunchRequest.parseUriString(""))
    }
}
