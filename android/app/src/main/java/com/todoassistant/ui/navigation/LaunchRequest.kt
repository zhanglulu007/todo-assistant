package com.todoassistant.ui.navigation

import android.content.Intent
import android.net.Uri
import com.todoassistant.MainActivity
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Unified one-shot launch request parsed from deep links (`todoassistant://`) or legacy Intent extras
 * (`02-交互与易用性改造.md` §1.3, U-06, U-14).
 */
sealed interface LaunchRequest {
    data class OpenOccurrence(val occurrenceId: String, val clearDigest: String? = null) : LaunchRequest
    data class OpenTask(val taskId: String) : LaunchRequest
    data class OpenTab(val tab: String, val segment: String? = null, val clearDigest: String? = null) : LaunchRequest
    data class OpenQuickAdd(val mode: String = "task", val text: String? = null) : LaunchRequest
    data class OpenAssistantVoice(val autoStartVoice: Boolean = true) : LaunchRequest
    data object StopAssistantVoice : LaunchRequest
    data class OpenEditorWithDraft(val draftJson: String) : LaunchRequest
    data object OpenReliability : LaunchRequest
    data object OpenDndSettings : LaunchRequest
    data object OpenAiKeySettings : LaunchRequest

    companion object {
        fun parseAndConsume(intent: Intent?): LaunchRequest? {
            if (intent == null) return null
            val uri = intent.data
            val parsed = parseUri(uri) ?: parseLegacyExtras(intent)
            if (parsed != null) {
                // U-14: Clear data and extras after consuming so rotation / dark-mode recreate never replays.
                intent.data = null
                intent.removeExtra(MainActivity.EXTRA_OPEN_TAB)
            }
            return parsed
        }

        fun parseUri(uri: Uri?): LaunchRequest? {
            if (uri == null) return null
            return parseUriString(uri.toString())
        }

        /**
         * Pure JVM-safe deep link parser supporting all v1.1 `todoassistant://` URIs.
         */
        fun parseUriString(raw: String?): LaunchRequest? {
            if (raw.isNullOrBlank()) return null
            val parsed = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!parsed.scheme.equals("todoassistant", ignoreCase = true)) return null
            val host = parsed.host?.lowercase().orEmpty()
            val segments = parsed.rawPath
                .orEmpty()
                .split('/')
                .filter { it.isNotBlank() }
                .map { decodeComponent(it) }
            val query = parseQueryParams(parsed.rawQuery)

            return when (host) {
                "occurrence" -> {
                    val occId = segments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
                    val clearDigest = query["clear"]?.takeIf { it.isNotBlank() }
                    OpenOccurrence(occId, clearDigest = clearDigest)
                }

                "task" -> {
                    val taskId = segments.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
                    OpenTask(taskId)
                }

                "tab" -> {
                    val tab = segments.firstOrNull()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
                    val normalized = if (tab == "all") "plan" else tab
                    val segment = query["segment"]?.takeIf { it.isNotBlank() }
                    val clearDigest = query["clear"]?.takeIf { it.isNotBlank() }
                    OpenTab(normalized, segment, clearDigest = clearDigest)
                }

                "quickadd", "quick_add" -> {
                    val mode = query["mode"]?.lowercase()?.takeIf { it.isNotBlank() } ?: "task"
                    val text = query["text"]
                    OpenQuickAdd(mode = mode, text = text)
                }

                "assistant", "ai" -> {
                    val voiceParam = query["voice"]
                    when {
                        voiceParam.equals("stop", ignoreCase = true) -> StopAssistantVoice
                        voiceParam == "1" || voiceParam.equals("true", ignoreCase = true) ->
                            OpenAssistantVoice(autoStartVoice = true)
                        else -> OpenTab("ai")
                    }
                }

                "settings" -> {
                    when (segments.firstOrNull()?.lowercase()) {
                        "reliability" -> OpenReliability
                        "dnd" -> OpenDndSettings
                        "ai_key", "aikey" -> OpenAiKeySettings
                        else -> OpenTab("settings")
                    }
                }

                "editor" -> {
                    val draft = query["draft"]?.takeIf { it.isNotBlank() } ?: return null
                    OpenEditorWithDraft(draft)
                }

                else -> null
            }
        }

        private fun parseQueryParams(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val map = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isBlank()) continue
                val idx = pair.indexOf('=')
                if (idx >= 0) {
                    val key = decodeComponent(pair.substring(0, idx))
                    val value = decodeComponent(pair.substring(idx + 1))
                    map[key] = value
                } else {
                    map[decodeComponent(pair)] = ""
                }
            }
            return map
        }

        private fun decodeComponent(value: String): String = runCatching {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        }.getOrDefault(value)

        private fun parseLegacyExtras(intent: Intent): LaunchRequest? {
            val rawTab = intent.getStringExtra(MainActivity.EXTRA_OPEN_TAB)?.lowercase() ?: return null
            val normalized = if (rawTab == "all") "plan" else rawTab
            return OpenTab(normalized)
        }
    }
}
