package com.todoassistant.domain

import java.net.URI

data class ParsedQuickAddText(
    val title: String,
    val notes: String,
)

/**
 * Pure Kotlin parser for incoming `ACTION_SEND` and `ACTION_PROCESS_TEXT` text snippets.
 */
object QuickAddTextParser {

    const val MAX_TITLE_LENGTH = 80

    private val URL_ONLY_REGEX = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

    fun parse(
        rawText: String?,
        subject: String? = null,
    ): ParsedQuickAddText {
        val normalizedRaw = rawText
            ?.replace("\r\n", "\n")
            ?.replace("\r", "\n")
            ?.trim()
            .orEmpty()
        val normalizedSubject = subject
            ?.replace("\r\n", "\n")
            ?.replace("\r", "\n")
            ?.lines()
            ?.firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()

        if (normalizedRaw.isEmpty() && normalizedSubject.isEmpty()) {
            return ParsedQuickAddText(title = "", notes = "")
        }

        if (normalizedRaw.isEmpty()) {
            val truncatedSubject = truncateTitle(normalizedSubject)
            val notes = if (truncatedSubject.wasTruncated) normalizedSubject else ""
            return ParsedQuickAddText(title = truncatedSubject.value, notes = notes)
        }

        val nonBlankLines = normalizedRaw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (nonBlankLines.isEmpty()) {
            return ParsedQuickAddText(title = "", notes = "")
        }

        // If an explicit share subject was supplied and differs from raw text, prefer subject as title.
        if (normalizedSubject.isNotEmpty() && !normalizedSubject.equals(normalizedRaw, ignoreCase = true)) {
            val truncatedSubject = truncateTitle(normalizedSubject)
            val notes = if (truncatedSubject.wasTruncated) {
                "$normalizedSubject\n$normalizedRaw"
            } else {
                normalizedRaw
            }
            return ParsedQuickAddText(title = truncatedSubject.value, notes = notes)
        }

        val firstLine = nonBlankLines.first()
        val remainingLines = nonBlankLines.drop(1)

        if (URL_ONLY_REGEX.matches(firstLine)) {
            val smartTitle = buildSmartUrlTitle(firstLine)
            return ParsedQuickAddText(
                title = smartTitle,
                notes = normalizedRaw,
            )
        }

        val truncatedFirst = truncateTitle(firstLine)
        val notes = when {
            truncatedFirst.wasTruncated -> normalizedRaw
            remainingLines.isNotEmpty() -> remainingLines.joinToString("\n")
            else -> ""
        }
        return ParsedQuickAddText(
            title = truncatedFirst.value,
            notes = notes,
        )
    }

    private fun buildSmartUrlTitle(url: String): String {
        val host = runCatching {
            val uri = URI(url)
            uri.host?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotBlank() }
        }.getOrNull()

        return if (host != null) {
            truncateTitle("查看 $host").value
        } else {
            "查看链接"
        }
    }

    private data class TruncatedTitle(
        val value: String,
        val wasTruncated: Boolean,
    )

    private fun truncateTitle(text: String): TruncatedTitle {
        val collapsed = text.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= MAX_TITLE_LENGTH) {
            return TruncatedTitle(collapsed, wasTruncated = false)
        }
        val sliceLimit = MAX_TITLE_LENGTH - 1 // reserve 1 char for ellipsis
        val candidate = collapsed.substring(0, sliceLimit)
        val lastSpace = candidate.lastIndexOf(' ')
        val cut = if (lastSpace >= sliceLimit - 16 && lastSpace > 20) {
            candidate.substring(0, lastSpace).trimEnd()
        } else {
            candidate.trimEnd()
        }
        return TruncatedTitle("$cut…", wasTruncated = true)
    }
}
