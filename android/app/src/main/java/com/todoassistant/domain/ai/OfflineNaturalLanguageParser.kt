package com.todoassistant.domain.ai

import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.TriggerType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * Pure Kotlin deterministic natural-language parser and LLM tool-call normalizer
 * implementing `spec/ai-assistant.md` §3–§4 and verified against `spec/vectors/nl_parser_vectors.json`.
 */
object OfflineNaturalLanguageParser {

    private val ISO_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SPLIT_TOKEN_REGEX = Regex("([，,;；]\\s*(?:然后|顺便|并且|还有)?|(?:然后|顺便|并且|还有))")

    private val MODIFIER_ACK_ONLY_REGEX = Regex(
        "^(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃|要确认|需确认|需要确认|必须确认|重复提醒|一直提醒|确认型|只通知|仅通知|通知一次)$",
    )
    private val LEAD_REMINDER_PHRASE_REGEX = Regex(
        "提前\\s*((?:(?:\\d+|半|[一二两三四五六七八九十]{1,3})\\s*(?:天|日|小时|个小时|分钟|分)\\s*(?:[、,，和与及]\\s*)?)+)\\s*(?:提醒|预警|通知)?",
    )
    private val LEAD_SINGLE_UNIT_REGEX = Regex(
        "(\\d+|半|[一二两三四五六七八九十]{1,3})\\s*(天|日|小时|个小时|分钟|分)",
    )

    private val QUERY_TRIGGER_REGEX = Regex(
        "(?:今天有什么|今日有什么|今日待办|今天待办|有哪些待办|有什么待办|有什么提醒|查看.*(?:待办|任务|提醒|逾期|错过|计时)|^(?:帮我|请)?(?:搜索|找一下|查一下)\\s*.+)",
    )
    private val DELETE_PREFIX_REGEX = Regex("^(?:帮我|请)?(?:删除|删掉|移除)\\s*")
    private val COMPLETE_DONE_PREFIX_REGEX = Regex("^(?:帮我|请)?(?:已完成|已经完成|完成|做完了|做完|搞定了|搞定)\\s*")
    private val COMPLETE_SKIP_PREFIX_REGEX = Regex("^(?:帮我|请)?跳过\\s*")
    private val SNOOZE_SPLIT_REGEX = Regex("^(.*?)(?:推迟到?|推到|延后到?|顺延到?|改到)\\s*(.+)$")

    private val TIMER_DURATION_REGEX = Regex(
        "(\\d+|半|[一二两三四五六七八九十]{1,3})\\s*(个小时|小时|分钟|分)",
    )

    private val WORKDAY_REGEX = Regex("(?:每个?|法定)工作日")
    private val LUNAR_REGEX = Regex(
        "农历(闰)?(正|冬|腊|十二|十一|十|九|八|七|六|五|四|三|二|一|\\d{1,2})月(初[一二三四五六七八九十]|三十|二十[一二三四五六七八九]?|廿[一二三四五六七八九]|十[一二三四五六七八九]?|\\d{1,2})[号日]?",
    )
    private val INTERVAL_REGEX = Regex(
        "完成后\\s*每?隔?\\s*(\\d+|[一二两三四五六七八九十]{1,3})\\s*天",
    )
    private val DAILY_REGEX = Regex("(?:每天|每日)")
    private val WEEKLY_REGEX = Regex("每(?:周|星期|礼拜)([一二三四五六日天、,，和与]+)")
    private val MONTHLY_LAST_DAY_REGEX = Regex("每月最后一天")
    private val MONTHLY_DAY_REGEX = Regex("每月(\\d{1,2}|[一二三四五六七八九十]{1,3})[号日]?")
    private val YEARLY_DATE_REGEX = Regex(
        "每年(\\d{1,2}|[一二三四五六七八九十]{1,2})月(\\d{1,2}|[一二三四五六七八九十]{1,3})[号日]?",
    )

    private val RELATIVE_OFFSET_REGEX = Regex(
        "(\\d+|半|[一二两三四五六七八九十]{1,3})\\s*(分钟|分|个小时|小时|天)后",
    )
    private val EXPLICIT_DATE_REGEX = Regex(
        "(?:(\\d{4})年)?(\\d{1,2}|[一二三四五六七八九十]{1,2})月(\\d{1,2}|[一二三四五六七八九十]{1,3})[号日]",
    )
    private val WEEKDAY_REGEX = Regex("(这|本|下)?(?:周|星期|礼拜)([一二三四五六日天])")
    private val RELATIVE_DAY_REGEX = Regex("(大后天|后天|明早|明晚|明天|明日|今晚|今早|今天|今日)")

    private val CLOCK_COLON_REGEX = Regex(
        "(凌晨|早上|早晨|清晨|上午|中午|下午|傍晚|晚上)?\\s*(\\d{1,2})[:：](\\d{2})",
    )
    private val CLOCK_CHINESE_REGEX = Regex(
        "(凌晨|早上|早晨|清晨|上午|中午|下午|傍晚|晚上)?\\s*(\\d{1,2}|[零一二两三四五六七八九十]{1,3})\\s*[点时](?:\\s*(半|一刻|三刻|(?:[零〇]?\\d{1,2}|[零〇一二三四五六七八九十]{1,3})\\s*分?))?",
    )

    private val ACK_ALARM_REGEX = Regex("(?:强提醒|闹钟提醒|闹钟|全屏提醒|全屏|响铃提醒|响铃)")
    private val ACK_CONFIRM_REGEX = Regex("(?:需要确认|必须确认|要确认|需确认|重复提醒|一直提醒|确认型)")
    private val ACK_NOTIFY_REGEX = Regex("(?:只通知|仅通知|通知一次)")
    private val DEADLINE_WORD_REGEX = Regex("(?:之前|前)?截止(?:日期|时间)?")

    private val LEADING_FILLER_REGEX = Regex(
        "^(?:请帮我|帮我|请|提醒我|记得|添加待办|新建待办|加个待办|建一个待办|创建一个待办|创建待办|提醒)+\\s*",
    )
    private val SURROUNDING_PUNCT_REGEX = Regex("^[\\s，,。；;：:！!？?、~～\\-—]+|[\\s，,。；;：:！!？?、~～\\-—]+$")

    private val WEEKDAY_ORDER = listOf(
        DayOfWeek.MONDAY to "MO",
        DayOfWeek.TUESDAY to "TU",
        DayOfWeek.WEDNESDAY to "WE",
        DayOfWeek.THURSDAY to "TH",
        DayOfWeek.FRIDAY to "FR",
        DayOfWeek.SATURDAY to "SA",
        DayOfWeek.SUNDAY to "SU",
    )

    fun parse(
        inputText: String,
        nowMs: Long,
        timezone: String,
        existingTimerTitles: List<String> = emptyList(),
        defaultAckMode: AckMode = AckMode.NOTIFY,
        defaultCalendarMode: CalendarMode = CalendarMode.DISPLAY,
        fallbackReason: String? = null,
    ): AiPlanResult {
        val normalized = normalizeInput(inputText)
        if (normalized.isEmpty()) {
            return AiPlanResult(
                inputText = inputText,
                assistantReply = "请输入需要处理的待办指令。",
                operations = emptyList(),
                usedOfflineFallback = true,
                fallbackReason = fallbackReason,
            )
        }

        val zoneId = RecurrenceEngine.safeZoneId(timezone)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId).withNano(0)
        val clauses = splitClauses(normalized, existingTimerTitles)

        val operations = ArrayList<AiOperation>()
        for (clause in clauses) {
            val op = parseClause(
                clause = clause,
                nowZdt = nowZdt,
                zoneId = zoneId,
                existingTimerTitles = existingTimerTitles,
                defaultAckMode = defaultAckMode,
                defaultCalendarMode = defaultCalendarMode,
            )
            if (op != null) {
                operations.add(op)
            }
        }

        val reply = when {
            operations.isEmpty() -> "未能解析出可执行的操作，请换一种表达试试。"
            operations.all { it.isReadOnly } -> "已为你查询相关待办。"
            operations.size == 1 -> "已解析 1 项操作：${operations.first().summary}，请确认后执行。"
            else -> "已解析 ${operations.size} 项操作，请勾选确认后执行。"
        }

        return AiPlanResult(
            inputText = inputText,
            assistantReply = reply,
            operations = operations,
            usedOfflineFallback = true,
            fallbackReason = fallbackReason,
        )
    }

    fun normalizeToolCall(
        toolName: String,
        argumentsJson: String,
        defaultAckMode: AckMode = AckMode.NOTIFY,
        defaultCalendarMode: CalendarMode = CalendarMode.DISPLAY,
    ): AiOperation? {
        val kind = AiOperationKind.fromWireName(toolName) ?: return null
        val obj: JsonObject = runCatching {
            val parsed = com.todoassistant.domain.TodoJson.json.parseToJsonElement(argumentsJson)
            parsed.jsonObject
        }.getOrElse { JsonObject(emptyMap()) }

        return when (kind) {
            AiOperationKind.CREATE_TASK -> {
                val title = obj.str("title")?.trim().orEmpty()
                if (title.isEmpty()) return null
                val rawRrule = sanitizeRrule(obj.str("rrule"))
                val intervalDays = obj.int("intervalDays")?.takeIf { it >= 1 }
                val timerMinutes = obj.int("timerMinutes")?.takeIf { it >= 1 }
                val lunarMonth = obj.int("lunarMonth")?.takeIf { it in 1..12 }
                val lunarDay = obj.int("lunarDay")?.takeIf { it in 1..30 }
                val lunarIsLeap = obj.bool("lunarIsLeap") ?: false
                val leadReminders = RecurrenceEngine.normalizeLeadReminders(obj.intList("leadReminders"))
                val dueAtIso = obj.str("dueAtIso")?.trim()?.ifBlank { null }
                val timeOfDayMinutes = obj.int("timeOfDayMinutes")?.coerceIn(0, 1439)

                val triggerType = obj.str("triggerType")?.let {
                    runCatching { TriggerType.fromWireName(it.trim().lowercase()) }.getOrNull()
                } ?: inferTriggerType(
                    rrule = rawRrule,
                    intervalDays = intervalDays,
                    timerMinutes = timerMinutes,
                    lunarMonth = lunarMonth,
                    lunarDay = lunarDay,
                    leadReminders = leadReminders,
                    dueAtIso = dueAtIso,
                )

                val parsedAckMode = obj.str("ackMode")?.let {
                    runCatching { AckMode.fromWireName(it.trim().lowercase()) }.getOrNull()
                }
                val ackMode = parsedAckMode ?: if (triggerType == TriggerType.TIMER) AckMode.CONFIRM else defaultAckMode

                val calendarMode = obj.str("calendarMode")?.let {
                    runCatching { CalendarMode.fromWireName(it.trim().lowercase()) }.getOrNull()
                } ?: if (triggerType == TriggerType.TIMER) CalendarMode.OFF else defaultCalendarMode

                val tags = obj.stringList("tags")
                val subtasks = obj.stringList("subtasks")
                val notes = obj.str("notes")?.trim()?.ifBlank { null }

                AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, triggerType, dueAtIso, rawRrule, intervalDays, timerMinutes),
                    title = title,
                    notes = notes,
                    triggerType = triggerType,
                    dueAtIso = dueAtIso,
                    rrule = rawRrule,
                    intervalDays = intervalDays,
                    timerMinutes = timerMinutes,
                    timeOfDayMinutes = timeOfDayMinutes,
                    leadReminders = leadReminders,
                    lunarMonth = lunarMonth,
                    lunarDay = lunarDay,
                    lunarIsLeap = lunarIsLeap,
                    ackMode = ackMode,
                    ackModeExplicit = parsedAckMode != null,
                    calendarMode = calendarMode,
                    tags = tags,
                    subtasks = subtasks,
                )
            }

            AiOperationKind.UPDATE_TASK -> {
                val taskId = obj.str("taskId")?.trim()?.ifBlank { null }
                val hint = obj.str("taskTitleHint")?.trim()?.ifBlank { null }
                val newTitle = obj.str("newTitle")?.trim()?.ifBlank { null }
                if (taskId == null && hint == null) return null
                val rawRrule = sanitizeRrule(obj.str("rrule"))
                val triggerType = obj.str("triggerType")?.let {
                    runCatching { TriggerType.fromWireName(it.trim().lowercase()) }.getOrNull()
                }
                val ackMode = obj.str("ackMode")?.let {
                    runCatching { AckMode.fromWireName(it.trim().lowercase()) }.getOrNull()
                }
                val calendarMode = obj.str("calendarMode")?.let {
                    runCatching { CalendarMode.fromWireName(it.trim().lowercase()) }.getOrNull()
                }
                val label = newTitle ?: hint ?: taskId.orEmpty()
                AiOperation(
                    kind = AiOperationKind.UPDATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = "修改待办：$label",
                    taskId = taskId,
                    taskTitleHint = hint,
                    newTitle = newTitle,
                    notes = obj.str("notes"),
                    triggerType = triggerType,
                    dueAtIso = obj.str("dueAtIso")?.trim()?.ifBlank { null },
                    rrule = rawRrule,
                    intervalDays = obj.int("intervalDays")?.takeIf { it >= 1 },
                    timerMinutes = obj.int("timerMinutes")?.takeIf { it >= 1 },
                    timeOfDayMinutes = obj.int("timeOfDayMinutes")?.coerceIn(0, 1439),
                    leadReminders = RecurrenceEngine.normalizeLeadReminders(obj.intList("leadReminders")),
                    lunarMonth = obj.int("lunarMonth")?.takeIf { it in 1..12 },
                    lunarDay = obj.int("lunarDay")?.takeIf { it in 1..30 },
                    lunarIsLeap = obj.bool("lunarIsLeap") ?: false,
                    ackMode = ackMode,
                    calendarMode = calendarMode,
                    tags = obj.stringList("tags"),
                    subtasks = obj.stringList("subtasks"),
                    archived = obj.bool("archived"),
                )
            }

            AiOperationKind.COMPLETE_OCCURRENCE -> {
                val occurrenceId = obj.str("occurrenceId")?.trim()?.ifBlank { null }
                val taskId = obj.str("taskId")?.trim()?.ifBlank { null }
                val hint = obj.str("taskTitleHint")?.trim()?.ifBlank { null }
                if (occurrenceId == null && taskId == null && hint == null) return null
                val action = obj.str("action")?.trim()?.lowercase()?.takeIf { it == "done" || it == "skip" } ?: "done"
                val verb = if (action == "skip") "跳过" else "完成"
                val label = hint ?: taskId ?: occurrenceId.orEmpty()
                AiOperation(
                    kind = AiOperationKind.COMPLETE_OCCURRENCE,
                    risk = AiActionRisk.NORMAL,
                    summary = "$verb：$label",
                    occurrenceId = occurrenceId,
                    taskId = taskId,
                    taskTitleHint = hint,
                    action = action,
                )
            }

            AiOperationKind.SNOOZE_OCCURRENCE -> {
                val occurrenceId = obj.str("occurrenceId")?.trim()?.ifBlank { null }
                val taskId = obj.str("taskId")?.trim()?.ifBlank { null }
                val hint = obj.str("taskTitleHint")?.trim()?.ifBlank { null }
                if (occurrenceId == null && taskId == null && hint == null) return null
                val snoozeUntilIso = obj.str("snoozeUntilIso")?.trim()?.ifBlank { null }
                val snoozeMinutes = obj.int("snoozeMinutes")?.takeIf { it >= 1 }
                val preset = obj.str("preset")?.trim()?.lowercase()?.ifBlank { null }
                val label = hint ?: taskId ?: occurrenceId.orEmpty()
                val detail = when {
                    snoozeMinutes != null -> "推迟 $snoozeMinutes 分钟"
                    preset == "tonight" -> "推到今晚"
                    preset == "tomorrow_morning" -> "推到明天早上"
                    preset == "10m" -> "推迟 10 分钟"
                    preset == "1h" -> "推迟 1 小时"
                    snoozeUntilIso != null -> "推迟至 $snoozeUntilIso"
                    else -> "稍后提醒"
                }
                AiOperation(
                    kind = AiOperationKind.SNOOZE_OCCURRENCE,
                    risk = AiActionRisk.NORMAL,
                    summary = "推迟「$label」：$detail",
                    occurrenceId = occurrenceId,
                    taskId = taskId,
                    taskTitleHint = hint,
                    snoozeUntilIso = snoozeUntilIso,
                    snoozeMinutes = snoozeMinutes,
                    preset = preset,
                )
            }

            AiOperationKind.START_TIMER -> {
                val taskId = obj.str("taskId")?.trim()?.ifBlank { null }
                val hint = obj.str("taskTitleHint")?.trim()?.ifBlank { null }
                val timerMinutes = obj.int("timerMinutes")?.takeIf { it >= 1 }
                if (taskId == null && hint == null && timerMinutes == null) return null
                val label = hint ?: taskId ?: "倒计时"
                val detail = if (timerMinutes != null) "（${timerMinutes} 分钟）" else ""
                AiOperation(
                    kind = AiOperationKind.START_TIMER,
                    risk = AiActionRisk.NORMAL,
                    summary = "开始计时：$label$detail",
                    taskId = taskId,
                    taskTitleHint = hint,
                    timerMinutes = timerMinutes,
                )
            }

            AiOperationKind.DELETE_TASK -> {
                val taskId = obj.str("taskId")?.trim()?.ifBlank { null }
                val hint = obj.str("taskTitleHint")?.trim()?.ifBlank { null }
                if (taskId == null && hint == null) return null
                val reason = obj.str("reason")?.trim()?.ifBlank { null }
                val label = hint ?: taskId.orEmpty()
                AiOperation(
                    kind = AiOperationKind.DELETE_TASK,
                    risk = AiActionRisk.DESTRUCTIVE,
                    summary = "删除待办：$label",
                    taskId = taskId,
                    taskTitleHint = hint,
                    reason = reason,
                )
            }

            AiOperationKind.QUERY_TASKS -> {
                val scope = obj.str("scope")?.trim()?.lowercase()?.ifBlank { null } ?: "all"
                val keyword = obj.str("keyword")?.trim()?.ifBlank { null }
                val daysAhead = obj.int("daysAhead")?.takeIf { it >= 1 }
                AiOperation(
                    kind = AiOperationKind.QUERY_TASKS,
                    risk = AiActionRisk.READ,
                    summary = buildQuerySummary(scope, keyword, daysAhead),
                    scope = scope,
                    keyword = keyword,
                    daysAhead = daysAhead,
                )
            }
        }
    }

    internal fun sanitizeRrule(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val stripped = if (trimmed.startsWith("RRULE:", ignoreCase = true)) {
            trimmed.substring(6).trim()
        } else {
            trimmed
        }
        return stripped.ifBlank { null }
    }

    // -------------------------------------------------------------------------
    // Normalization & Clause Splitting
    // -------------------------------------------------------------------------

    private fun normalizeInput(raw: String): String =
        raw.trim().replace(WHITESPACE_REGEX, " ")

    private fun splitClauses(text: String, existingTimerTitles: List<String>): List<String> {
        val matches = SPLIT_TOKEN_REGEX.findAll(text).toList()
        if (matches.isEmpty()) return listOf(text)

        val parts = ArrayList<Pair<String?, String>>()
        var cursor = 0
        var pendingDelim: String? = null
        for (m in matches) {
            val seg = text.substring(cursor, m.range.first).trim()
            if (seg.isNotEmpty()) {
                parts.add(pendingDelim to seg)
            }
            pendingDelim = m.value
            cursor = m.range.last + 1
        }
        val tail = text.substring(cursor).trim()
        if (tail.isNotEmpty()) {
            parts.add(pendingDelim to tail)
        }
        if (parts.isEmpty()) return listOf(text)

        val merged = ArrayList<String>()
        for ((delim, seg) in parts) {
            if (merged.isEmpty()) {
                merged.add(seg)
                continue
            }
            val d = delim.orEmpty()
            val isHardConjunction = d.contains("然后") || d.contains("顺便") ||
                d.contains("并且") || d.contains("还有") || d.contains(';') || d.contains('；')

            val shouldMergeIntoPrevious = when {
                isPureModifierClause(seg) -> true
                isWeekdayContinuation(merged.last(), seg) -> true
                isHardConjunction -> false
                else -> !startsNewIntent(seg, existingTimerTitles)
            }

            if (shouldMergeIntoPrevious) {
                val joiner = if (d.contains(',') || d.contains('，')) "，" else d.ifBlank { "，" }
                merged[merged.lastIndex] = "${merged.last()}$joiner$seg"
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    private fun isPureModifierClause(segment: String): Boolean {
        val trimmed = segment.trim()
        if (MODIFIER_ACK_ONLY_REGEX.matches(trimmed)) return true
        val withoutLeads = LEAD_REMINDER_PHRASE_REGEX.replace(trimmed, "").trim()
        val withoutAck = ACK_ALARM_REGEX.replace(
            ACK_CONFIRM_REGEX.replace(ACK_NOTIFY_REGEX.replace(withoutLeads, ""), ""),
            "",
        ).replace(SURROUNDING_PUNCT_REGEX, "").trim()
        return withoutAck.isEmpty() && trimmed.isNotEmpty()
    }

    private fun isWeekdayContinuation(previous: String, segment: String): Boolean {
        if (!Regex("每(?:周|星期|礼拜)[一二三四五六日天、,，和与]+$").containsMatchIn(previous)) {
            return false
        }
        return Regex("^[一二三四五六日天]").containsMatchIn(segment)
    }

    private fun startsNewIntent(segment: String, existingTimerTitles: List<String>): Boolean {
        if (QUERY_TRIGGER_REGEX.containsMatchIn(segment)) return true
        if (DELETE_PREFIX_REGEX.containsMatchIn(segment)) return true
        if (COMPLETE_DONE_PREFIX_REGEX.containsMatchIn(segment)) return true
        if (COMPLETE_SKIP_PREFIX_REGEX.containsMatchIn(segment)) return true
        if (SNOOZE_SPLIT_REGEX.matches(segment)) return true
        if (isStartTimerIntent(segment, existingTimerTitles)) return true
        if (LEADING_FILLER_REGEX.containsMatchIn(segment)) return true
        if (WORKDAY_REGEX.containsMatchIn(segment) ||
            LUNAR_REGEX.containsMatchIn(segment) ||
            INTERVAL_REGEX.containsMatchIn(segment) ||
            DAILY_REGEX.containsMatchIn(segment) ||
            WEEKLY_REGEX.containsMatchIn(segment) ||
            MONTHLY_LAST_DAY_REGEX.containsMatchIn(segment) ||
            MONTHLY_DAY_REGEX.containsMatchIn(segment) ||
            YEARLY_DATE_REGEX.containsMatchIn(segment) ||
            RELATIVE_OFFSET_REGEX.containsMatchIn(segment) ||
            EXPLICIT_DATE_REGEX.containsMatchIn(segment) ||
            WEEKDAY_REGEX.containsMatchIn(segment) ||
            RELATIVE_DAY_REGEX.containsMatchIn(segment)
        ) {
            return true
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Intent Priority per Clause (§4.3)
    // -------------------------------------------------------------------------

    private fun parseClause(
        clause: String,
        nowZdt: ZonedDateTime,
        zoneId: ZoneId,
        existingTimerTitles: List<String>,
        defaultAckMode: AckMode,
        defaultCalendarMode: CalendarMode,
    ): AiOperation? {
        val text = clause.trim()
        if (text.isEmpty()) return null

        // 1. Query
        parseQuery(text)?.let { return it }

        // 2. Delete
        parseDelete(text)?.let { return it }

        // 3. Complete / Skip
        parseCompleteOrSkip(text)?.let { return it }

        // 4. Snooze / Postpone
        parseSnooze(text, nowZdt, zoneId)?.let { return it }

        // 5. Start Timer
        parseStartTimer(text, existingTimerTitles)?.let { return it }

        // 6. Create Task (default)
        return parseCreateTask(
            clause = text,
            nowZdt = nowZdt,
            zoneId = zoneId,
            defaultAckMode = defaultAckMode,
            defaultCalendarMode = defaultCalendarMode,
        )
    }

    private fun parseQuery(text: String): AiOperation? {
        if (!QUERY_TRIGGER_REGEX.containsMatchIn(text)) return null

        val searchMatch = Regex("^(?:搜索|找一下|查一下)\\s*(.+)$").find(text)
        if (searchMatch != null) {
            val kw = searchMatch.groupValues[1].replace(SURROUNDING_PUNCT_REGEX, "").trim()
            if (kw.isNotEmpty() && !kw.contains("逾期") && !kw.contains("错过") && !kw.contains("今天") && !kw.contains("今日")) {
                return AiOperation(
                    kind = AiOperationKind.QUERY_TASKS,
                    risk = AiActionRisk.READ,
                    summary = buildQuerySummary("search", kw, null),
                    scope = "search",
                    keyword = kw,
                )
            }
        }

        val scope = when {
            text.contains("逾期") || text.contains("错过") -> "overdue"
            text.contains("计时") -> "timers"
            text.contains("今天") || text.contains("今日") -> "today"
            text.contains("本周") || text.contains("未来") || text.contains("接下来") -> "upcoming"
            else -> "all"
        }
        val daysAhead = if (scope == "upcoming") 7 else null
        return AiOperation(
            kind = AiOperationKind.QUERY_TASKS,
            risk = AiActionRisk.READ,
            summary = buildQuerySummary(scope, null, daysAhead),
            scope = scope,
            daysAhead = daysAhead,
        )
    }

    private fun parseDelete(text: String): AiOperation? {
        val m = DELETE_PREFIX_REGEX.find(text) ?: return null
        var rest = text.substring(m.range.last + 1).trim()
        rest = rest.replaceFirst(Regex("^(?:待办|任务|提醒)\\s*"), "").trim()
        rest = rest.replace(SURROUNDING_PUNCT_REGEX, "").trim()
        if (rest.isEmpty()) return null
        return AiOperation(
            kind = AiOperationKind.DELETE_TASK,
            risk = AiActionRisk.DESTRUCTIVE,
            summary = "删除待办：$rest",
            taskTitleHint = rest,
        )
    }

    private fun parseCompleteOrSkip(text: String): AiOperation? {
        // Avoid matching "完成后每隔7天..." which is an interval create_task!
        if (INTERVAL_REGEX.containsMatchIn(text)) return null

        val skipMatch = COMPLETE_SKIP_PREFIX_REGEX.find(text)
        if (skipMatch != null) {
            val target = cleanTargetHint(text.substring(skipMatch.range.last + 1))
            if (target.isEmpty()) return null
            return AiOperation(
                kind = AiOperationKind.COMPLETE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "跳过：$target",
                taskTitleHint = target,
                action = "skip",
            )
        }

        val doneMatch = COMPLETE_DONE_PREFIX_REGEX.find(text)
        if (doneMatch != null) {
            val target = cleanTargetHint(text.substring(doneMatch.range.last + 1))
            if (target.isEmpty()) return null
            return AiOperation(
                kind = AiOperationKind.COMPLETE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "完成：$target",
                taskTitleHint = target,
                action = "done",
            )
        }
        return null
    }

    private fun parseSnooze(
        text: String,
        nowZdt: ZonedDateTime,
        zoneId: ZoneId,
    ): AiOperation? {
        val m = SNOOZE_SPLIT_REGEX.find(text) ?: return null
        val leftRaw = m.groupValues[1].trim()
        val rightRaw = m.groupValues[2].replace(SURROUNDING_PUNCT_REGEX, "").trim()
        if (leftRaw.isEmpty() || rightRaw.isEmpty()) return null

        val targetHint = cleanSnoozeTargetHint(leftRaw)
        if (targetHint.isEmpty()) return null

        // Check relative duration first (e.g. 30分钟, 1小时, 半小时)
        val durMinutes = extractDurationMinutes(rightRaw)
        if (durMinutes != null) {
            return AiOperation(
                kind = AiOperationKind.SNOOZE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "推迟「$targetHint」$durMinutes 分钟",
                taskTitleHint = targetHint,
                snoozeMinutes = durMinutes,
            )
        }

        // Check explicit date/day + optional explicit clock time
        val dateExtraction = extractDate(rightRaw, nowZdt)
        val clockExtraction = extractClockTime(dateExtraction?.remaining ?: rightRaw, dateExtraction?.impliedPeriod)

        if (clockExtraction != null) {
            val targetDate = dateExtraction?.date ?: nowZdt.toLocalDate()
            var targetZdt = ZonedDateTime.of(
                targetDate,
                LocalTime.of(clockExtraction.hour, clockExtraction.minute, 0),
                zoneId,
            )
            if (dateExtraction == null && !targetZdt.isAfter(nowZdt)) {
                targetZdt = targetZdt.plusDays(1)
            }
            val iso = formatIso(targetZdt)
            return AiOperation(
                kind = AiOperationKind.SNOOZE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "推迟「$targetHint」至 $iso",
                taskTitleHint = targetHint,
                snoozeUntilIso = iso,
            )
        }

        // Presets without explicit clock time
        return when {
            rightRaw.contains("明晚") || rightRaw.contains("明天晚上") -> {
                val targetZdt = ZonedDateTime.of(nowZdt.toLocalDate().plusDays(1), LocalTime.of(20, 0, 0), zoneId)
                val iso = formatIso(targetZdt)
                AiOperation(
                    kind = AiOperationKind.SNOOZE_OCCURRENCE,
                    risk = AiActionRisk.NORMAL,
                    summary = "推迟「$targetHint」至 $iso",
                    taskTitleHint = targetHint,
                    snoozeUntilIso = iso,
                )
            }

            rightRaw.contains("今晚") || rightRaw.contains("晚上") -> AiOperation(
                kind = AiOperationKind.SNOOZE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "把「$targetHint」推到今晚",
                taskTitleHint = targetHint,
                preset = "tonight",
            )

            rightRaw.contains("明天") || rightRaw.contains("明早") || rightRaw.contains("明日") -> AiOperation(
                kind = AiOperationKind.SNOOZE_OCCURRENCE,
                risk = AiActionRisk.NORMAL,
                summary = "把「$targetHint」推到明天",
                taskTitleHint = targetHint,
                preset = "tomorrow_morning",
            )

            dateExtraction != null -> {
                val defaultHour = if (dateExtraction.impliedPeriod == "evening") 20 else 9
                val targetZdt = ZonedDateTime.of(dateExtraction.date, LocalTime.of(defaultHour, 0, 0), zoneId)
                val iso = formatIso(targetZdt)
                AiOperation(
                    kind = AiOperationKind.SNOOZE_OCCURRENCE,
                    risk = AiActionRisk.NORMAL,
                    summary = "推迟「$targetHint」至 $iso",
                    taskTitleHint = targetHint,
                    snoozeUntilIso = iso,
                )
            }

            else -> null
        }
    }

    private fun isStartTimerIntent(text: String, existingTimerTitles: List<String>): Boolean {
        if (text.contains("开始计时") || text.contains("倒计时") || Regex("开始.*计时").containsMatchIn(text)) {
            return true
        }
        if (text.contains("计时") && TIMER_DURATION_REGEX.containsMatchIn(text)) {
            return true
        }
        if ((text.contains("计时") || text.contains("定时")) &&
            existingTimerTitles.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }
        ) {
            return true
        }
        return false
    }

    private fun parseStartTimer(
        text: String,
        existingTimerTitles: List<String>,
    ): AiOperation? {
        if (!isStartTimerIntent(text, existingTimerTitles)) return null

        val durationMinutes = extractDurationMinutes(text)
        val matchedTemplate = existingTimerTitles
            .filter { it.isNotBlank() && text.contains(it, ignoreCase = true) }
            .maxByOrNull { it.length }

        val titleHint = if (matchedTemplate != null) {
            matchedTemplate
        } else {
            var cleaned = text
            cleaned = cleaned.replace(LEADING_FILLER_REGEX, "")
            cleaned = TIMER_DURATION_REGEX.replace(cleaned, " ")
            cleaned = cleaned.replace(Regex("(?:开始计时|倒计时|开始|计时|定时)"), " ")
            cleaned = cleaned.replaceFirst(Regex("^(?:的|一个|个)\\s*"), "")
            cleaned = cleaned.replace(SURROUNDING_PUNCT_REGEX, "").replace(WHITESPACE_REGEX, " ").trim()
            cleaned.ifBlank {
                if (durationMinutes != null) "倒计时 ${durationMinutes} 分钟" else "倒计时"
            }
        }

        val detail = if (durationMinutes != null) "（${durationMinutes} 分钟）" else ""
        return AiOperation(
            kind = AiOperationKind.START_TIMER,
            risk = AiActionRisk.NORMAL,
            summary = "开始计时：$titleHint$detail",
            taskTitleHint = titleHint,
            timerMinutes = durationMinutes,
        )
    }

    private fun parseCreateTask(
        clause: String,
        nowZdt: ZonedDateTime,
        zoneId: ZoneId,
        defaultAckMode: AckMode,
        defaultCalendarMode: CalendarMode,
    ): AiOperation? {
        var remaining = clause

        // 1. Extract AckMode
        var ackMode: AckMode? = null
        when {
            ACK_ALARM_REGEX.containsMatchIn(remaining) -> {
                ackMode = AckMode.ALARM
                remaining = ACK_ALARM_REGEX.replace(remaining, " ")
            }
            ACK_CONFIRM_REGEX.containsMatchIn(remaining) -> {
                ackMode = AckMode.CONFIRM
                remaining = ACK_CONFIRM_REGEX.replace(remaining, " ")
            }
            ACK_NOTIFY_REGEX.containsMatchIn(remaining) -> {
                ackMode = AckMode.NOTIFY
                remaining = ACK_NOTIFY_REGEX.replace(remaining, " ")
            }
        }

        // 2. Extract Lead Reminders
        val leadList = ArrayList<Int>()
        for (m in LEAD_REMINDER_PHRASE_REGEX.findAll(remaining)) {
            val inner = m.groupValues[1]
            for (u in LEAD_SINGLE_UNIT_REGEX.findAll(inner)) {
                val qtyRaw = u.groupValues[1]
                val unit = u.groupValues[2]
                val minutes = when (unit) {
                    "天", "日" -> parseChineseOrArabicInt(qtyRaw)?.times(1440)
                    "小时", "个小时" -> if (qtyRaw == "半") 30 else parseChineseOrArabicInt(qtyRaw)?.times(60)
                    "分钟", "分" -> parseChineseOrArabicInt(qtyRaw)
                    else -> null
                }
                if (minutes != null && minutes > 0) {
                    leadList.add(minutes)
                }
            }
        }
        if (leadList.isNotEmpty()) {
            remaining = LEAD_REMINDER_PHRASE_REGEX.replace(remaining, " ")
        }
        var leadReminders = RecurrenceEngine.normalizeLeadReminders(leadList)

        val ackModeExplicit = ackMode != null
        val resolvedAckMode = ackMode ?: defaultAckMode

        // 3a. Workday
        val workdayMatch = WORKDAY_REGEX.find(remaining)
        if (workdayMatch != null) {
            remaining = removeRange(remaining, workdayMatch.range)
            val clock = extractClockTime(remaining, null)
            if (clock != null) remaining = clock.remaining
            val timeOfDay = clock?.minutesOfDay ?: 540
            val title = cleanTaskTitle(remaining).ifEmpty { clause }
            return AiOperation(
                kind = AiOperationKind.CREATE_TASK,
                risk = AiActionRisk.NORMAL,
                summary = buildCreateSummary(title, TriggerType.WORKDAY, null, null, null, null),
                title = title,
                triggerType = TriggerType.WORKDAY,
                timeOfDayMinutes = timeOfDay,
                ackMode = resolvedAckMode,
                ackModeExplicit = ackModeExplicit,
                calendarMode = defaultCalendarMode,
            )
        }

        // 3b. Lunar
        val lunarMatch = LUNAR_REGEX.find(remaining)
        if (lunarMatch != null) {
            val isLeap = lunarMatch.groupValues[1] == "闰"
            val lunarMonth = parseLunarMonth(lunarMatch.groupValues[2])
            val lunarDay = parseLunarDay(lunarMatch.groupValues[3])
            if (lunarMonth != null && lunarDay != null) {
                remaining = removeRange(remaining, lunarMatch.range)
                val clock = extractClockTime(remaining, null)
                if (clock != null) remaining = clock.remaining
                val timeOfDay = clock?.minutesOfDay ?: 540
                val title = cleanTaskTitle(remaining).ifEmpty { clause }
                return AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, TriggerType.LUNAR, null, null, null, null),
                    title = title,
                    triggerType = TriggerType.LUNAR,
                    lunarMonth = lunarMonth,
                    lunarDay = lunarDay,
                    lunarIsLeap = isLeap,
                    timeOfDayMinutes = timeOfDay,
                    ackMode = resolvedAckMode,
                    ackModeExplicit = ackModeExplicit,
                    calendarMode = defaultCalendarMode,
                )
            }
        }

        // 3c. Interval after completion
        val intervalMatch = INTERVAL_REGEX.find(remaining)
        if (intervalMatch != null) {
            val days = parseChineseOrArabicInt(intervalMatch.groupValues[1])?.coerceAtLeast(1) ?: 1
            remaining = removeRange(remaining, intervalMatch.range)
            val clock = extractClockTime(remaining, null)
            if (clock != null) remaining = clock.remaining
            val timeOfDay = clock?.minutesOfDay ?: 540
            val title = cleanTaskTitle(remaining).ifEmpty { clause }
            return AiOperation(
                kind = AiOperationKind.CREATE_TASK,
                risk = AiActionRisk.NORMAL,
                summary = buildCreateSummary(title, TriggerType.INTERVAL, null, null, days, null),
                title = title,
                triggerType = TriggerType.INTERVAL,
                intervalDays = days,
                timeOfDayMinutes = timeOfDay,
                ackMode = resolvedAckMode,
                ackModeExplicit = ackModeExplicit,
                calendarMode = defaultCalendarMode,
            )
        }

        // 3d. RRULE (weekly / daily / monthly last day / monthly day / yearly)
        parseRruleCreate(remaining, clause, nowZdt, zoneId, resolvedAckMode, ackModeExplicit, defaultCalendarMode)?.let {
            return it
        }

        // 3e. Deadline marker check
        val hasDeadlineWord = DEADLINE_WORD_REGEX.containsMatchIn(remaining)
        if (hasDeadlineWord) {
            remaining = DEADLINE_WORD_REGEX.replace(remaining, " ")
            if (leadReminders.isEmpty()) {
                leadReminders = listOf(1440, 120)
            }
        }
        val isDeadline = hasDeadlineWord || leadReminders.isNotEmpty()

        // 3f. Relative offset ("10分钟后", "半小时后", "2天后")
        val relMatch = RELATIVE_OFFSET_REGEX.find(remaining)
        if (relMatch != null) {
            val qtyRaw = relMatch.groupValues[1]
            val unit = relMatch.groupValues[2]
            val targetZdt = when (unit) {
                "分钟", "分" -> parseChineseOrArabicInt(qtyRaw)?.let { nowZdt.plusMinutes(it.toLong()) }
                "小时", "个小时" -> if (qtyRaw == "半") {
                    nowZdt.plusMinutes(30)
                } else {
                    parseChineseOrArabicInt(qtyRaw)?.let { nowZdt.plusHours(it.toLong()) }
                }
                "天" -> parseChineseOrArabicInt(qtyRaw)?.let { nowZdt.plusDays(it.toLong()) }
                else -> null
            }
            if (targetZdt != null) {
                remaining = removeRange(remaining, relMatch.range)
                val clock = extractClockTime(remaining, null)
                val finalZdt = if (clock != null && unit == "天") {
                    remaining = clock.remaining
                    ZonedDateTime.of(targetZdt.toLocalDate(), LocalTime.of(clock.hour, clock.minute, 0), zoneId)
                } else {
                    targetZdt
                }
                val dueIso = formatIso(finalZdt)
                val triggerType = if (isDeadline) TriggerType.DEADLINE else TriggerType.ONCE
                val title = cleanTaskTitle(remaining).ifEmpty { clause }
                return AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, triggerType, dueIso, null, null, null),
                    title = title,
                    triggerType = triggerType,
                    dueAtIso = dueIso,
                    leadReminders = if (isDeadline) leadReminders else emptyList(),
                    ackMode = resolvedAckMode,
                    ackModeExplicit = ackModeExplicit,
                    calendarMode = defaultCalendarMode,
                )
            }
        }

        // 3g. Explicit date / weekday / relative day + clock time
        val dateExtraction = extractDate(remaining, nowZdt)
        if (dateExtraction != null) {
            remaining = dateExtraction.remaining
        }
        val clockExtraction = extractClockTime(remaining, dateExtraction?.impliedPeriod)
        if (clockExtraction != null) {
            remaining = clockExtraction.remaining
        }

        if (dateExtraction != null || clockExtraction != null) {
            val defaultHour = when (dateExtraction?.impliedPeriod) {
                "evening" -> 20
                "morning" -> 9
                else -> 9
            }
            val time = if (clockExtraction != null) {
                LocalTime.of(clockExtraction.hour, clockExtraction.minute, 0)
            } else {
                LocalTime.of(defaultHour, 0, 0)
            }
            var targetDate = dateExtraction?.date ?: nowZdt.toLocalDate()
            var targetZdt = ZonedDateTime.of(targetDate, time, zoneId)
            if (dateExtraction == null && !targetZdt.isAfter(nowZdt)) {
                targetDate = targetDate.plusDays(1)
                targetZdt = ZonedDateTime.of(targetDate, time, zoneId)
            }
            val dueIso = formatIso(targetZdt)
            val triggerType = if (isDeadline) TriggerType.DEADLINE else TriggerType.ONCE
            val title = cleanTaskTitle(remaining).ifEmpty { clause }
            return AiOperation(
                kind = AiOperationKind.CREATE_TASK,
                risk = AiActionRisk.NORMAL,
                summary = buildCreateSummary(title, triggerType, dueIso, null, null, null),
                title = title,
                triggerType = triggerType,
                dueAtIso = dueIso,
                leadReminders = if (isDeadline) leadReminders else emptyList(),
                ackMode = resolvedAckMode,
                ackModeExplicit = ackModeExplicit,
                calendarMode = defaultCalendarMode,
            )
        }

        // 3h. Inbox fallback (no time expression matched)
        val title = cleanTaskTitle(remaining).ifEmpty { clause }
        return AiOperation(
            kind = AiOperationKind.CREATE_TASK,
            risk = AiActionRisk.NORMAL,
            summary = buildCreateSummary(title, TriggerType.INBOX, null, null, null, null),
            title = title,
            triggerType = TriggerType.INBOX,
            ackMode = resolvedAckMode,
            ackModeExplicit = ackModeExplicit,
            calendarMode = defaultCalendarMode,
        )
    }

    private fun parseRruleCreate(
        initialRemaining: String,
        originalClause: String,
        nowZdt: ZonedDateTime,
        zoneId: ZoneId,
        ackMode: AckMode,
        ackModeExplicit: Boolean,
        calendarMode: CalendarMode,
    ): AiOperation? {
        val today = nowZdt.toLocalDate()

        // Weekly: 每周一、三、五 / 每周三
        val weeklyMatch = WEEKLY_REGEX.find(initialRemaining)
        if (weeklyMatch != null) {
            val rawDays = weeklyMatch.groupValues[1]
            val days = parseWeekdaySet(rawDays)
            if (days.isNotEmpty()) {
                var rem = removeRange(initialRemaining, weeklyMatch.range)
                val clock = extractClockTime(rem, null)
                if (clock != null) rem = clock.remaining
                val timeOfDay = clock?.minutesOfDay ?: 540
                val time = LocalTime.of(timeOfDay / 60, timeOfDay % 60, 0)

                val byDay = WEEKDAY_ORDER.filter { it.first in days }.joinToString(",") { it.second }
                val rrule = "FREQ=WEEKLY;BYDAY=$byDay"
                val anchorDate = firstMatchingDate(today) { d ->
                    d.dayOfWeek in days && (d.isAfter(today) || ZonedDateTime.of(d, time, zoneId).isAfter(nowZdt))
                }
                val dueIso = formatIso(ZonedDateTime.of(anchorDate, time, zoneId))
                val title = cleanTaskTitle(rem).ifEmpty { originalClause }
                return AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, TriggerType.RRULE, dueIso, rrule, null, null),
                    title = title,
                    triggerType = TriggerType.RRULE,
                    rrule = rrule,
                    dueAtIso = dueIso,
                    timeOfDayMinutes = timeOfDay,
                    ackMode = ackMode,
                    ackModeExplicit = ackModeExplicit,
                    calendarMode = calendarMode,
                )
            }
        }

        // Daily: 每天 / 每日
        val dailyMatch = DAILY_REGEX.find(initialRemaining)
        if (dailyMatch != null) {
            var rem = removeRange(initialRemaining, dailyMatch.range)
            val clock = extractClockTime(rem, null)
            if (clock != null) rem = clock.remaining
            val timeOfDay = clock?.minutesOfDay ?: 540
            val time = LocalTime.of(timeOfDay / 60, timeOfDay % 60, 0)
            val todayCandidate = ZonedDateTime.of(today, time, zoneId)
            val anchorZdt = if (todayCandidate.isAfter(nowZdt)) {
                todayCandidate
            } else {
                ZonedDateTime.of(today.plusDays(1), time, zoneId)
            }
            val dueIso = formatIso(anchorZdt)
            val rrule = "FREQ=DAILY"
            val title = cleanTaskTitle(rem).ifEmpty { originalClause }
            return AiOperation(
                kind = AiOperationKind.CREATE_TASK,
                risk = AiActionRisk.NORMAL,
                summary = buildCreateSummary(title, TriggerType.RRULE, dueIso, rrule, null, null),
                title = title,
                triggerType = TriggerType.RRULE,
                rrule = rrule,
                dueAtIso = dueIso,
                timeOfDayMinutes = timeOfDay,
                ackMode = ackMode,
                ackModeExplicit = ackModeExplicit,
                calendarMode = calendarMode,
            )
        }

        // Monthly last day: 每月最后一天
        val monthlyLastMatch = MONTHLY_LAST_DAY_REGEX.find(initialRemaining)
        if (monthlyLastMatch != null) {
            var rem = removeRange(initialRemaining, monthlyLastMatch.range)
            val clock = extractClockTime(rem, null)
            if (clock != null) rem = clock.remaining
            val timeOfDay = clock?.minutesOfDay ?: 540
            val time = LocalTime.of(timeOfDay / 60, timeOfDay % 60, 0)

            var ym = YearMonth.from(today)
            var candidateDate = ym.atEndOfMonth()
            if (candidateDate.isBefore(today) ||
                (candidateDate == today && !ZonedDateTime.of(candidateDate, time, zoneId).isAfter(nowZdt))
            ) {
                ym = ym.plusMonths(1)
                candidateDate = ym.atEndOfMonth()
            }
            val dueIso = formatIso(ZonedDateTime.of(candidateDate, time, zoneId))
            val rrule = "FREQ=MONTHLY;BYMONTHDAY=-1"
            val title = cleanTaskTitle(rem).ifEmpty { originalClause }
            return AiOperation(
                kind = AiOperationKind.CREATE_TASK,
                risk = AiActionRisk.NORMAL,
                summary = buildCreateSummary(title, TriggerType.RRULE, dueIso, rrule, null, null),
                title = title,
                triggerType = TriggerType.RRULE,
                rrule = rrule,
                dueAtIso = dueIso,
                timeOfDayMinutes = timeOfDay,
                ackMode = ackMode,
                ackModeExplicit = ackModeExplicit,
                calendarMode = calendarMode,
            )
        }

        // Monthly specific day: 每月10号
        val monthlyDayMatch = MONTHLY_DAY_REGEX.find(initialRemaining)
        if (monthlyDayMatch != null) {
            val day = parseChineseOrArabicInt(monthlyDayMatch.groupValues[1])
            if (day != null && day in 1..31) {
                var rem = removeRange(initialRemaining, monthlyDayMatch.range)
                val clock = extractClockTime(rem, null)
                if (clock != null) rem = clock.remaining
                val timeOfDay = clock?.minutesOfDay ?: 540
                val time = LocalTime.of(timeOfDay / 60, timeOfDay % 60, 0)

                var ym = YearMonth.from(today)
                var anchorDate: LocalDate? = null
                for (i in 0..12) {
                    if (day <= ym.lengthOfMonth()) {
                        val candidate = ym.atDay(day)
                        if (candidate.isAfter(today) ||
                            (candidate == today && ZonedDateTime.of(candidate, time, zoneId).isAfter(nowZdt))
                        ) {
                            anchorDate = candidate
                            break
                        }
                    }
                    ym = ym.plusMonths(1)
                }
                val finalDate = anchorDate ?: today.plusMonths(1)
                val dueIso = formatIso(ZonedDateTime.of(finalDate, time, zoneId))
                val rrule = "FREQ=MONTHLY;BYMONTHDAY=$day"
                val title = cleanTaskTitle(rem).ifEmpty { originalClause }
                return AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, TriggerType.RRULE, dueIso, rrule, null, null),
                    title = title,
                    triggerType = TriggerType.RRULE,
                    rrule = rrule,
                    dueAtIso = dueIso,
                    timeOfDayMinutes = timeOfDay,
                    ackMode = ackMode,
                    ackModeExplicit = ackModeExplicit,
                    calendarMode = calendarMode,
                )
            }
        }

        // Yearly: 每年5月1日
        val yearlyMatch = YEARLY_DATE_REGEX.find(initialRemaining)
        if (yearlyMatch != null) {
            val month = parseChineseOrArabicInt(yearlyMatch.groupValues[1])
            val day = parseChineseOrArabicInt(yearlyMatch.groupValues[2])
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                var rem = removeRange(initialRemaining, yearlyMatch.range)
                val clock = extractClockTime(rem, null)
                if (clock != null) rem = clock.remaining
                val timeOfDay = clock?.minutesOfDay ?: 540
                val time = LocalTime.of(timeOfDay / 60, timeOfDay % 60, 0)

                var year = today.year
                var anchorDate: LocalDate? = null
                for (i in 0..4) {
                    val ym = YearMonth.of(year + i, month)
                    if (day <= ym.lengthOfMonth()) {
                        val candidate = ym.atDay(day)
                        if (candidate.isAfter(today) ||
                            (candidate == today && ZonedDateTime.of(candidate, time, zoneId).isAfter(nowZdt))
                        ) {
                            anchorDate = candidate
                            break
                        }
                    }
                }
                val finalDate = anchorDate ?: LocalDate.of(year + 1, month, minOf(day, YearMonth.of(year + 1, month).lengthOfMonth()))
                val dueIso = formatIso(ZonedDateTime.of(finalDate, time, zoneId))
                val rrule = "FREQ=YEARLY;BYMONTH=$month;BYMONTHDAY=$day"
                val title = cleanTaskTitle(rem).ifEmpty { originalClause }
                return AiOperation(
                    kind = AiOperationKind.CREATE_TASK,
                    risk = AiActionRisk.NORMAL,
                    summary = buildCreateSummary(title, TriggerType.RRULE, dueIso, rrule, null, null),
                    title = title,
                    triggerType = TriggerType.RRULE,
                    rrule = rrule,
                    dueAtIso = dueIso,
                    timeOfDayMinutes = timeOfDay,
                    ackMode = ackMode,
                    ackModeExplicit = ackModeExplicit,
                    calendarMode = calendarMode,
                )
            }
        }

        return null
    }

    // -------------------------------------------------------------------------
    // Date / Clock / Number Extractors
    // -------------------------------------------------------------------------

    private data class DateExtraction(
        val date: LocalDate,
        val impliedPeriod: String?,
        val remaining: String,
    )

    private data class ClockExtraction(
        val hour: Int,
        val minute: Int,
        val remaining: String,
    ) {
        val minutesOfDay: Int get() = hour * 60 + minute
    }

    private fun extractDate(text: String, nowZdt: ZonedDateTime): DateExtraction? {
        val today = nowZdt.toLocalDate()

        // 1. Explicit date: (YYYY年)?M月D(号|日)
        val explicit = EXPLICIT_DATE_REGEX.find(text)
        if (explicit != null) {
            val yearRaw = explicit.groupValues[1].toIntOrNull()
            val month = parseChineseOrArabicInt(explicit.groupValues[2])
            val day = parseChineseOrArabicInt(explicit.groupValues[3])
            if (month != null && day != null && month in 1..12 && day in 1..31) {
                var year = yearRaw ?: today.year
                var ym = YearMonth.of(year, month)
                var date = ym.atDay(minOf(day, ym.lengthOfMonth()))
                if (yearRaw == null && date.isBefore(today)) {
                    year += 1
                    ym = YearMonth.of(year, month)
                    date = ym.atDay(minOf(day, ym.lengthOfMonth()))
                }
                return DateExtraction(
                    date = date,
                    impliedPeriod = null,
                    remaining = removeRange(text, explicit.range),
                )
            }
        }

        // 2. Weekday: (这|本|下)?(周|星期|礼拜)[一二三四五六日天]
        val weekday = WEEKDAY_REGEX.find(text)
        if (weekday != null) {
            val prefix = weekday.groupValues[1]
            val targetDow = parseSingleWeekday(weekday.groupValues[2].first())
            if (targetDow != null) {
                val startOfThisWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val date = when (prefix) {
                    "下" -> startOfThisWeek.plusWeeks(1).plusDays((targetDow.value - 1).toLong())
                    "这", "本" -> {
                        val candidate = startOfThisWeek.plusDays((targetDow.value - 1).toLong())
                        if (candidate.isBefore(today)) candidate.plusWeeks(1) else candidate
                    }
                    else -> today.with(TemporalAdjusters.nextOrSame(targetDow))
                }
                return DateExtraction(
                    date = date,
                    impliedPeriod = null,
                    remaining = removeRange(text, weekday.range),
                )
            }
        }

        // 3. Relative day: 大后天 / 后天 / 明早 / 明晚 / 明天 / 今晚 / 今早 / 今天
        val relDay = RELATIVE_DAY_REGEX.find(text)
        if (relDay != null) {
            val token = relDay.groupValues[1]
            val (date, period) = when (token) {
                "今天", "今日" -> today to null
                "今早" -> today to "morning"
                "今晚" -> today to "evening"
                "明天", "明日" -> today.plusDays(1) to null
                "明早" -> today.plusDays(1) to "morning"
                "明晚" -> today.plusDays(1) to "evening"
                "后天" -> today.plusDays(2) to null
                "大后天" -> today.plusDays(3) to null
                else -> return null
            }
            return DateExtraction(
                date = date,
                impliedPeriod = period,
                remaining = removeRange(text, relDay.range),
            )
        }

        return null
    }

    private fun extractClockTime(text: String, impliedPeriod: String?): ClockExtraction? {
        // Prefer HH:mm format first
        val colonMatch = CLOCK_COLON_REGEX.find(text)
        if (colonMatch != null) {
            val period = colonMatch.groupValues[1].ifBlank { impliedPeriod }
            val rawHour = colonMatch.groupValues[2].toIntOrNull()
            val minute = colonMatch.groupValues[3].toIntOrNull()
            if (rawHour != null && minute != null && rawHour in 0..23 && minute in 0..59) {
                val hour = applyPeriodToHour(rawHour, period)
                return ClockExtraction(
                    hour = hour,
                    minute = minute,
                    remaining = removeRange(text, colonMatch.range),
                )
            }
        }

        val zhMatch = CLOCK_CHINESE_REGEX.find(text)
        if (zhMatch != null) {
            val period = zhMatch.groupValues[1].ifBlank { impliedPeriod }
            val rawHour = parseChineseOrArabicInt(zhMatch.groupValues[2])
            if (rawHour != null && rawHour in 0..23) {
                val minutePart = zhMatch.groupValues[3].trim()
                val minute = when {
                    minutePart.isEmpty() -> 0
                    minutePart == "半" -> 30
                    minutePart == "一刻" -> 15
                    minutePart == "三刻" -> 45
                    else -> {
                        val cleanMin = minutePart.removeSuffix("分").trim()
                        parseChineseOrArabicInt(cleanMin)?.takeIf { it in 0..59 } ?: 0
                    }
                }
                val hour = applyPeriodToHour(rawHour, period)
                return ClockExtraction(
                    hour = hour,
                    minute = minute,
                    remaining = removeRange(text, zhMatch.range),
                )
            }
        }

        return null
    }

    private fun applyPeriodToHour(hour: Int, period: String?): Int = when (period) {
        "下午", "傍晚", "晚上", "evening" -> if (hour in 1..11) hour + 12 else hour
        "中午" -> if (hour in 1..5) hour + 12 else hour
        "凌晨" -> if (hour == 12) 0 else hour
        else -> hour
    }

    private fun extractDurationMinutes(text: String): Int? {
        val m = TIMER_DURATION_REGEX.find(text) ?: return null
        val qtyRaw = m.groupValues[1]
        val unit = m.groupValues[2]
        return when (unit) {
            "小时", "个小时" -> if (qtyRaw == "半") 30 else parseChineseOrArabicInt(qtyRaw)?.times(60)
            "分钟", "分" -> parseChineseOrArabicInt(qtyRaw)
            else -> null
        }?.takeIf { it >= 1 }
    }

    private fun parseWeekdaySet(raw: String): Set<DayOfWeek> {
        val result = LinkedHashSet<DayOfWeek>()
        for (ch in raw) {
            parseSingleWeekday(ch)?.let { result.add(it) }
        }
        return result
    }

    private fun parseSingleWeekday(ch: Char): DayOfWeek? = when (ch) {
        '一' -> DayOfWeek.MONDAY
        '二' -> DayOfWeek.TUESDAY
        '三' -> DayOfWeek.WEDNESDAY
        '四' -> DayOfWeek.THURSDAY
        '五' -> DayOfWeek.FRIDAY
        '六' -> DayOfWeek.SATURDAY
        '日', '天' -> DayOfWeek.SUNDAY
        else -> null
    }

    private fun firstMatchingDate(start: LocalDate, predicate: (LocalDate) -> Boolean): LocalDate {
        var cur = start
        for (i in 0..14) {
            if (predicate(cur)) return cur
            cur = cur.plusDays(1)
        }
        return start
    }

    private fun parseLunarMonth(raw: String): Int? = when (raw) {
        "正" -> 1
        "冬" -> 11
        "腊" -> 12
        else -> parseChineseOrArabicInt(raw)?.takeIf { it in 1..12 }
    }

    private fun parseLunarDay(raw: String): Int? = when {
        raw == "初十" -> 10
        raw == "二十" -> 20
        raw == "三十" -> 30
        raw.startsWith("初") -> parseChineseOrArabicInt(raw.substring(1))?.takeIf { it in 1..10 }
        raw.startsWith("廿") -> {
            val unit = parseChineseOrArabicInt(raw.substring(1))
            if (unit != null && unit in 1..9) 20 + unit else null
        }
        else -> parseChineseOrArabicInt(raw)?.takeIf { it in 1..30 }
    }

    internal fun parseChineseOrArabicInt(raw: String): Int? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        while (s.length > 1 && (s[0] == '零' || s[0] == '〇')) {
            s = s.substring(1)
        }
        s.toIntOrNull()?.let { return it }

        val digits = mapOf(
            '零' to 0, '〇' to 0,
            '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if (s == "十") return 10
        if (s == "廿") return 20
        if (s.length == 1) return digits[s[0]]

        if (s.startsWith("廿") && s.length == 2) {
            return digits[s[1]]?.let { 20 + it }
        }
        val tenIdx = s.indexOf('十')
        if (tenIdx >= 0) {
            val tens = if (tenIdx == 0) 1 else digits[s[0]] ?: return null
            val ones = if (tenIdx == s.lastIndex) 0 else digits[s[tenIdx + 1]] ?: return null
            return tens * 10 + ones
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Title & Target Cleanup + Formatting
    // -------------------------------------------------------------------------

    private fun cleanTaskTitle(raw: String): String {
        var s = raw.replace(WHITESPACE_REGEX, " ").trim()
        s = s.replace(SURROUNDING_PUNCT_REGEX, "").trim()
        var prev: String
        do {
            prev = s
            s = s.replace(LEADING_FILLER_REGEX, "").trim()
            s = s.replace(SURROUNDING_PUNCT_REGEX, "").trim()
        } while (s != prev)
        return s
    }

    private fun cleanTargetHint(raw: String): String {
        var s = raw.trim()
        s = s.replaceFirst(Regex("^把\\s*"), "")
        val withoutPrefix = s.replaceFirst(Regex("^(?:今晚|今天|今日|明天|明日|待办|任务|提醒)\\s*"), "").trim()
        if (withoutPrefix.isNotEmpty()) {
            s = withoutPrefix
        }
        return s.replace(SURROUNDING_PUNCT_REGEX, "").trim()
    }

    private fun cleanSnoozeTargetHint(raw: String): String {
        var s = raw.trim()
        s = s.replaceFirst(Regex("^(?:帮我|请)?把\\s*"), "")
        s = s.replaceFirst(Regex("^(?:今晚|今早|今天|今日|明早|明晚|明天|明日|后天|这周|本周|下周)\\s*(?:的)?\\s*"), "")
        val withoutTypePrefix = s.replaceFirst(Regex("^(?:待办|任务|提醒)\\s*"), "").trim()
        if (withoutTypePrefix.isNotEmpty()) {
            s = withoutTypePrefix
        }
        return s.replace(SURROUNDING_PUNCT_REGEX, "").trim()
    }

    private fun removeRange(text: String, range: IntRange): String =
        text.substring(0, range.first) + " " + text.substring(range.last + 1)

    private fun formatIso(zdt: ZonedDateTime): String =
        zdt.withNano(0).toOffsetDateTime().format(ISO_FORMATTER)

    private fun inferTriggerType(
        rrule: String?,
        intervalDays: Int?,
        timerMinutes: Int?,
        lunarMonth: Int?,
        lunarDay: Int?,
        leadReminders: List<Int>,
        dueAtIso: String?,
    ): TriggerType = when {
        !rrule.isNullOrBlank() -> TriggerType.RRULE
        intervalDays != null -> TriggerType.INTERVAL
        timerMinutes != null -> TriggerType.TIMER
        lunarMonth != null && lunarDay != null -> TriggerType.LUNAR
        leadReminders.isNotEmpty() -> TriggerType.DEADLINE
        !dueAtIso.isNullOrBlank() -> TriggerType.ONCE
        else -> TriggerType.INBOX
    }

    private fun buildCreateSummary(
        title: String,
        triggerType: TriggerType,
        dueAtIso: String?,
        rrule: String?,
        intervalDays: Int?,
        timerMinutes: Int?,
    ): String {
        val detail = when (triggerType) {
            TriggerType.ONCE -> dueAtIso ?: "一次性"
            TriggerType.RRULE -> rrule ?: "固定周期"
            TriggerType.INTERVAL -> "完成后每隔 ${intervalDays ?: 1} 天"
            TriggerType.TIMER -> "倒计时 ${timerMinutes ?: 1} 分钟"
            TriggerType.DEADLINE -> "截止 ${dueAtIso ?: ""}".trim()
            TriggerType.LUNAR -> "农历周期"
            TriggerType.WORKDAY -> "法定工作日"
            TriggerType.INBOX -> "收件箱"
        }
        return "新建「$title」（$detail）"
    }

    private fun buildQuerySummary(scope: String, keyword: String?, daysAhead: Int?): String = when (scope) {
        "today" -> "查询今日待办"
        "overdue" -> "查询逾期/错过提醒"
        "upcoming" -> "查询未来 ${daysAhead ?: 7} 天待办"
        "timers" -> "查询计时任务"
        "search" -> "搜索待办：${keyword.orEmpty()}"
        else -> "查询全部待办"
    }

    // -------------------------------------------------------------------------
    // Safe JsonObject Accessors
    // -------------------------------------------------------------------------

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
            ?: (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.stringList(key: String): List<String> {
        val arr = this[key] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el: JsonElement ->
            (el as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null }
        }.distinct()
    }

    private fun JsonObject.intList(key: String): List<Int> {
        val arr = this[key] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el: JsonElement ->
            (el as? JsonPrimitive)?.intOrNull
                ?: (el as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        }
    }
}
