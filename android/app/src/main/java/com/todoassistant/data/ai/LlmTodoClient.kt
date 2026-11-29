package com.todoassistant.data.ai

import com.nlf.calendar.Lunar
import com.nlf.calendar.Solar
import com.todoassistant.domain.DayCategory
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AiContextSnapshot
import com.todoassistant.domain.ai.AiOperation
import com.todoassistant.domain.ai.AiPlanResult
import com.todoassistant.domain.ai.OfflineNaturalLanguageParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class ConnectionTestResult(
    val ok: Boolean,
    val message: String,
    val latencyMs: Long,
    val modelCount: Int? = null,
)

@Singleton
class LlmTodoClient @Inject constructor(
    baseOkHttpClient: OkHttpClient,
    private val json: Json,
) {
    private val llmClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val probeClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun plan(
        inputText: String,
        config: AiConfig,
        apiKey: String?,
        context: AiContextSnapshot,
    ): AiPlanResult {
        val trimmed = inputText.trim()
        if (trimmed.isEmpty()) {
            return AiPlanResult(
                inputText = inputText,
                assistantReply = "请输入需要处理的待办指令。",
                operations = emptyList(),
                usedOfflineFallback = true,
            )
        }

        if (config.preferOfflineParser) {
            return parseOffline(trimmed, context, reason = "已开启离线规则模式")
        }

        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            return parseOffline(trimmed, context, reason = "未配置 API Key，已使用离线规则解析")
        }

        val model = config.llmModel.trim().ifBlank { AiConfig.DEFAULT_LLM_MODEL }
        val url = buildChatCompletionsUrl(config.llmBaseUrl)
        val systemPrompt = buildSystemPrompt(context)

        val requestPayload = buildJsonObject {
            put("model", model)
            put("temperature", 0.1)
            put("tool_choice", "auto")
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", trimmed)
                }
            }
            put("tools", buildToolDefinitions())
        }

        val requestBody = json.encodeToString(JsonObject.serializer(), requestPayload)
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $cleanKey")
            .header("Content-Type", "application/json")
            .post(requestBody)
            .build()

        return withContext(Dispatchers.IO) {
            try {
                llmClient.newCall(request).execute().use { response ->
                    val rawBody = response.body.string()
                    if (!response.isSuccessful) {
                        val errDetail = extractApiErrorMessage(rawBody)
                        val reason = if (errDetail != null) {
                            "在线模型返回 HTTP ${response.code}（$errDetail），已自动切换离线解析"
                        } else {
                            "在线模型返回 HTTP ${response.code}，已自动切换离线解析"
                        }
                        return@withContext parseOffline(trimmed, context, reason = reason)
                    }

                    val parsed = parseChatCompletionResponse(
                        rawBody = rawBody,
                        inputText = trimmed,
                        modelUsed = model,
                        context = context,
                    )
                    parsed ?: parseOffline(
                        trimmed,
                        context,
                        reason = "在线模型返回内容无法解析，已自动切换离线解析",
                    )
                }
            } catch (e: Exception) {
                val errKind = e.javaClass.simpleName.ifBlank { "网络异常" }
                parseOffline(
                    trimmed,
                    context,
                    reason = "在线请求失败（$errKind），已自动切换离线解析",
                )
            }
        }
    }

    suspend fun testConnection(
        config: AiConfig,
        apiKey: String?,
    ): ConnectionTestResult {
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            return ConnectionTestResult(
                ok = false,
                message = "请先填写并保存 API Key",
                latencyMs = 0L,
            )
        }

        val url = buildModelsUrl(config.llmBaseUrl)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $cleanKey")
            .get()
            .build()

        return withContext(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            try {
                probeClient.newCall(request).execute().use { response ->
                    val elapsed = System.currentTimeMillis() - start
                    val body = response.body.string()
                    if (!response.isSuccessful) {
                        val detail = extractApiErrorMessage(body)
                        val msg = when (response.code) {
                            401 -> "认证失败 (HTTP 401)，请检查 API Key 是否有效"
                            403 -> "无权限访问 (HTTP 403)"
                            404 -> "接口不存在 (HTTP 404)，请检查 Base URL"
                            else -> if (detail != null) "连接失败 (HTTP ${response.code}): $detail" else "连接失败 (HTTP ${response.code})"
                        }
                        return@withContext ConnectionTestResult(
                            ok = false,
                            message = msg,
                            latencyMs = elapsed,
                        )
                    }
                    val count = runCatching {
                        val root = json.parseToJsonElement(body).jsonObject
                        (root["data"] as? JsonArray)?.size
                    }.getOrNull()
                    val countLabel = if (count != null) "，发现 $count 个可用模型" else ""
                    ConnectionTestResult(
                        ok = true,
                        message = "连接成功 (${elapsed}ms$countLabel)",
                        latencyMs = elapsed,
                        modelCount = count,
                    )
                }
            } catch (e: Exception) {
                val elapsed = System.currentTimeMillis() - start
                ConnectionTestResult(
                    ok = false,
                    message = "连接失败：${e.message ?: e.javaClass.simpleName}",
                    latencyMs = elapsed,
                )
            }
        }
    }

    internal fun buildSystemPrompt(context: AiContextSnapshot): String {
        val zoneId = RecurrenceEngine.safeZoneId(context.timezone)
        val nowZdt = Instant.ofEpochMilli(context.nowMs).atZone(zoneId).withNano(0)
        val today = nowZdt.toLocalDate()
        val nowIso = nowZdt.toOffsetDateTime().format(ISO_FORMATTER)
        val weekdayZh = chineseWeekday(today.dayOfWeek)
        val lunarText = formatLunarDate(today)
        val holidayLines = buildUpcomingHolidaySummary(today, context)

        val sb = StringBuilder()
        sb.appendLine("你是「待办助手 (TodoAssistant)」的智能日程与待办规划引擎。请将用户的自然语言指令解析为标准化的函数工具调用。")
        sb.appendLine()
        sb.appendLine("## 当前时空上下文")
        sb.appendLine("- 当前本地时间: $nowIso ($weekdayZh)")
        sb.appendLine("- 时区: ${zoneId.id}")
        if (lunarText.isNotEmpty()) {
            sb.appendLine("- 当前农历: $lunarText")
        }
        sb.appendLine("- 未来 14 天中国法定节假日与调休补班: $holidayLines")
        sb.appendLine("- 默认提醒强度: ${context.defaultAckMode.wireName}；默认日历策略: ${context.defaultCalendarMode.wireName}")
        sb.appendLine()

        if (context.timerTemplates.isNotEmpty()) {
            sb.appendLine("## 已有计时模板 (TriggerType=timer)")
            context.timerTemplates.take(30).forEach { tpl ->
                sb.appendLine("- taskId=${tpl.id} | title=${tpl.title} | timerMinutes=${tpl.timerMinutes ?: 0}")
            }
            sb.appendLine()
        }

        if (context.activeTasks.isNotEmpty()) {
            sb.appendLine("## 当前活跃任务 (最多显示 50 条)")
            context.activeTasks.take(50).forEach { detail ->
                val t = detail.task
                val nextIso = detail.nextOccurrence?.let { occ ->
                    (occ.snoozeUntilMs ?: occ.scheduledAtMs)?.let { formatEpochIso(it, zoneId) }
                } ?: "无"
                val timerPart = if (t.timerMinutes != null) " | timer=${t.timerMinutes}m" else ""
                sb.appendLine(
                    "- taskId=${t.id} | title=${t.title} | type=${t.triggerType.wireName}$timerPart | next=$nextIso | ack=${t.ackMode.wireName}",
                )
            }
            sb.appendLine()
        }

        val relevantOccurrences = context.activeOccurrences
            .filter { !it.occurrence.state.isTerminal }
            .sortedBy { it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: Long.MAX_VALUE }
            .take(50)
        if (relevantOccurrences.isNotEmpty()) {
            sb.appendLine("## 活跃/逾期/今日待办实例 (Occurrences)")
            relevantOccurrences.forEach { item ->
                val occ = item.occurrence
                val dueIso = (occ.snoozeUntilMs ?: occ.scheduledAtMs)?.let { formatEpochIso(it, zoneId) } ?: "无"
                sb.appendLine(
                    "- occurrenceId=${occ.id} | taskId=${item.task.id} | title=${item.task.title} | state=${occ.state.wireName} | scheduledAt=$dueIso",
                )
            }
            sb.appendLine()
        }

        sb.appendLine("## 严格规则")
        sb.appendLine("1. 对用户的每一个具体待办意图，优先调用一个或多个工具函数（复合指令可一次调用多个工具）。")
        sb.appendLine("2. 绝不编造 UUID；若不确定对应的 taskId 或 occurrenceId，请省略 ID 并填写 taskTitleHint。")
        sb.appendLine("3. rrule 字段使用标准 RFC 5545 规则且不要带 `RRULE:` 前缀（例如 `FREQ=WEEKLY;BYDAY=WE`）。")
        sb.appendLine("4. dueAtIso 与 snoozeUntilIso 必须带本地时区偏移的 ISO-8601 格式（例如 `$nowIso`）。")
        sb.appendLine("5. 只有用户明确表达删除意图时才调用 delete_task；查询类问题调用 query_tasks。")
        sb.appendLine("6. 回复内容简洁明了，使用中文。")
        return sb.toString()
    }

    private fun parseChatCompletionResponse(
        rawBody: String,
        inputText: String,
        modelUsed: String,
        context: AiContextSnapshot,
    ): AiPlanResult? {
        val root = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        if (choices.isEmpty()) return null
        val message = (choices[0] as? JsonObject)?.get("message") as? JsonObject ?: return null

        val content = (message["content"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val toolCalls = message["tool_calls"] as? JsonArray
        val operations = ArrayList<AiOperation>()

        if (toolCalls != null) {
            for (el in toolCalls) {
                val tcObj = el as? JsonObject ?: continue
                val fn = tcObj["function"] as? JsonObject ?: continue
                val name = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: continue
                val argsRaw = when (val argsEl = fn["arguments"]) {
                    is JsonPrimitive -> argsEl.contentOrNull.orEmpty()
                    is JsonObject -> json.encodeToString(JsonObject.serializer(), argsEl)
                    else -> "{}"
                }
                val op = OfflineNaturalLanguageParser.normalizeToolCall(
                    toolName = name,
                    argumentsJson = argsRaw,
                    defaultAckMode = context.defaultAckMode,
                    defaultCalendarMode = context.defaultCalendarMode,
                )
                if (op != null) {
                    operations.add(op)
                }
            }
        }

        val reply = when {
            content.isNotBlank() -> content
            operations.isEmpty() -> "未识别到具体操作，请提供更清晰的待办说明。"
            operations.all { it.isReadOnly } -> "已为你查询相关待办。"
            operations.size == 1 -> "已为你规划 1 项操作：${operations.first().summary}，请确认后执行。"
            else -> "已为你规划 ${operations.size} 项操作，请勾选确认后执行。"
        }

        return AiPlanResult(
            inputText = inputText,
            assistantReply = reply,
            operations = operations,
            usedOfflineFallback = false,
            fallbackReason = null,
            modelUsed = modelUsed,
        )
    }

    private fun parseOffline(
        trimmedInput: String,
        context: AiContextSnapshot,
        reason: String,
    ): AiPlanResult = OfflineNaturalLanguageParser.parse(
        inputText = trimmedInput,
        nowMs = context.nowMs,
        timezone = context.timezone,
        existingTimerTitles = context.existingTimerTitles,
        defaultAckMode = context.defaultAckMode,
        defaultCalendarMode = context.defaultCalendarMode,
        fallbackReason = reason,
    )

    private fun extractApiErrorMessage(rawBody: String): String? = runCatching {
        val obj = json.parseToJsonElement(rawBody).jsonObject
        val errObj = obj["error"] as? JsonObject
        (errObj?.get("message") as? JsonPrimitive)?.contentOrNull?.take(120)
            ?: (obj["message"] as? JsonPrimitive)?.contentOrNull?.take(120)
    }.getOrNull()

    private fun formatLunarDate(date: LocalDate): String = runCatching {
        val lunar: Lunar = Solar.fromYmd(date.year, date.monthValue, date.dayOfMonth).lunar
        "农历${lunar.yearInGanZhi}年 ${lunar.monthInChinese}月${lunar.dayInChinese}"
    }.getOrDefault("")

    private fun buildUpcomingHolidaySummary(today: LocalDate, context: AiContextSnapshot): String {
        val cal = context.holidayCalendar
        val special = ArrayList<String>()
        for (offset in 0L until 14L) {
            val d = today.plusDays(offset)
            when (cal.dayCategory(d)) {
                DayCategory.STATUTORY_HOLIDAY -> special.add("$d(休)")
                DayCategory.MAKEUP_WORKDAY -> special.add("$d(调休补班)")
                DayCategory.WORKDAY, DayCategory.WEEKEND -> Unit
            }
        }
        return if (special.isEmpty()) "无特殊调休或法定节假日" else special.joinToString("、")
    }

    private fun chineseWeekday(dow: DayOfWeek): String = when (dow) {
        DayOfWeek.MONDAY -> "星期一"
        DayOfWeek.TUESDAY -> "星期二"
        DayOfWeek.WEDNESDAY -> "星期三"
        DayOfWeek.THURSDAY -> "星期四"
        DayOfWeek.FRIDAY -> "星期五"
        DayOfWeek.SATURDAY -> "星期六"
        DayOfWeek.SUNDAY -> "星期日"
    }

    private fun formatEpochIso(epochMs: Long, zoneId: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).withNano(0).toOffsetDateTime().format(ISO_FORMATTER)

    private fun buildToolDefinitions(): JsonArray = buildJsonArray {
        // 1. create_task
        addTool(
            name = "create_task",
            description = "创建一个新的待办任务、周期提醒、计时模板、截止日任务、农历提醒、工作日提醒或收件箱待办。",
            required = listOf("title"),
            properties = buildJsonObject {
                putProp("title", "string", "待办标题（简洁清晰，不含时间词和提醒词）")
                putProp("notes", "string", "可选备注")
                putEnumProp("triggerType", "触发类型", listOf("once", "rrule", "interval", "timer", "deadline", "lunar", "workday", "inbox"))
                putProp("dueAtIso", "string", "本地时区 ISO-8601 时间戳，用于 once / deadline / rrule 锚点")
                putProp("rrule", "string", "RFC 5545 重复规则（不含 RRULE: 前缀），如 FREQ=WEEKLY;BYDAY=WE")
                putProp("intervalDays", "integer", "完成后间隔天数（triggerType=interval）")
                putProp("timerMinutes", "integer", "倒计时时长分钟数（triggerType=timer）")
                putProp("timeOfDayMinutes", "integer", "一天内的分钟数 0..1439（如 09:00 为 540，20:00 为 1200）")
                putIntArrayProp("leadReminders", "截止前预警分钟列表，如 [4320, 120]")
                putProp("lunarMonth", "integer", "农历月份 1..12")
                putProp("lunarDay", "integer", "农历日期 1..30")
                putProp("lunarIsLeap", "boolean", "是否为农历闰月")
                putEnumProp("ackMode", "提醒确认强度", listOf("notify", "confirm", "alarm"))
                putEnumProp("calendarMode", "系统日历同步策略", listOf("off", "display", "remind"))
                putStringArrayProp("tags", "标签名称列表")
                putStringArrayProp("subtasks", "子任务标题列表")
            },
        )
        // 2. update_task
        addTool(
            name = "update_task",
            description = "修改已有活跃待办的标题、时间、周期、提醒强度或归档状态。",
            required = emptyList(),
            properties = buildJsonObject {
                putProp("taskId", "string", "上下文中已有的精确 taskId（不确定则省略）")
                putProp("taskTitleHint", "string", "要修改的任务标题关键词")
                putProp("newTitle", "string", "新的任务标题")
                putProp("notes", "string", "新的备注")
                putEnumProp("triggerType", "新的触发类型", listOf("once", "rrule", "interval", "timer", "deadline", "lunar", "workday", "inbox"))
                putProp("dueAtIso", "string", "新的到期 ISO-8601 时间")
                putProp("rrule", "string", "新的 RFC 5545 规则（不含 RRULE: 前缀）")
                putProp("intervalDays", "integer", "新的间隔天数")
                putProp("timerMinutes", "integer", "新的倒计时分钟数")
                putProp("timeOfDayMinutes", "integer", "新的时间分钟数 0..1439")
                putEnumProp("ackMode", "新的提醒确认强度", listOf("notify", "confirm", "alarm"))
                putEnumProp("calendarMode", "新的系统日历策略", listOf("off", "display", "remind"))
                putProp("archived", "boolean", "是否归档")
            },
        )
        // 3. complete_occurrence
        addTool(
            name = "complete_occurrence",
            description = "将某个待办实例标记为已完成或跳过（interval 类型会自动生成下一次）。",
            required = emptyList(),
            properties = buildJsonObject {
                putProp("occurrenceId", "string", "上下文中的精确 occurrenceId（不确定则省略）")
                putProp("taskId", "string", "精确 taskId（不确定则省略）")
                putProp("taskTitleHint", "string", "任务标题关键词")
                putEnumProp("action", "done 表示完成，skip 表示跳过", listOf("done", "skip"))
            },
        )
        // 4. snooze_occurrence
        addTool(
            name = "snooze_occurrence",
            description = "推迟或延后某个待办提醒或进行中的倒计时。",
            required = emptyList(),
            properties = buildJsonObject {
                putProp("occurrenceId", "string", "精确 occurrenceId（不确定则省略）")
                putProp("taskId", "string", "精确 taskId（不确定则省略）")
                putProp("taskTitleHint", "string", "任务标题关键词")
                putProp("snoozeUntilIso", "string", "明确目标本地 ISO-8601 时间戳")
                putProp("snoozeMinutes", "integer", "相对延后分钟数")
                putEnumProp("preset", "预设推迟时段", listOf("10m", "1h", "tonight", "tomorrow_morning"))
            },
        )
        // 5. start_timer
        addTool(
            name = "start_timer",
            description = "启动已有的计时模板；若无匹配模板且提供了 timerMinutes，则临时创建并立即开始倒计时。",
            required = emptyList(),
            properties = buildJsonObject {
                putProp("taskId", "string", "精确计时模板 taskId（不确定则省略）")
                putProp("taskTitleHint", "string", "计时名称，如 洗衣服 / 敷面膜 / 番茄钟")
                putProp("timerMinutes", "integer", "倒计时时长（分钟，>=1）")
            },
        )
        // 6. delete_task
        addTool(
            name = "delete_task",
            description = "软删除指定待办任务（破坏性操作，界面会强制要求用户二次确认）。",
            required = emptyList(),
            properties = buildJsonObject {
                putProp("taskId", "string", "精确 taskId（不确定则省略）")
                putProp("taskTitleHint", "string", "待删除任务标题关键词")
                putProp("reason", "string", "删除原因说明")
            },
        )
        // 7. query_tasks
        addTool(
            name = "query_tasks",
            description = "只读查询本地待办列表，不修改数据库。",
            required = listOf("scope"),
            properties = buildJsonObject {
                putEnumProp("scope", "查询范围", listOf("today", "overdue", "upcoming", "timers", "all", "search"))
                putProp("keyword", "string", "当 scope=search 时的搜索关键词")
                putProp("daysAhead", "integer", "当 scope=upcoming 时的未来天数，默认 7")
            },
        )
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addTool(
        name: String,
        description: String,
        required: List<String>,
        properties: JsonObject,
    ) {
        addJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                putJsonObject("parameters") {
                    put("type", "object")
                    put("properties", properties)
                    if (required.isNotEmpty()) {
                        putJsonArray("required") {
                            required.forEach { add(it) }
                        }
                    }
                }
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putProp(
        name: String,
        type: String,
        description: String,
    ) {
        putJsonObject(name) {
            put("type", type)
            put("description", description)
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putEnumProp(
        name: String,
        description: String,
        values: List<String>,
    ) {
        putJsonObject(name) {
            put("type", "string")
            put("description", description)
            putJsonArray("enum") {
                values.forEach { add(it) }
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putStringArrayProp(
        name: String,
        description: String,
    ) {
        putJsonObject(name) {
            put("type", "array")
            put("description", description)
            putJsonObject("items") {
                put("type", "string")
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putIntArrayProp(
        name: String,
        description: String,
    ) {
        putJsonObject(name) {
            put("type", "array")
            put("description", description)
            putJsonObject("items") {
                put("type", "integer")
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ISO_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

        fun buildChatCompletionsUrl(baseUrl: String): String {
            val cleaned = baseUrl.trim().trimEnd('/').ifBlank { AiConfig.DEFAULT_LLM_BASE_URL }
            return if (cleaned.endsWith("/v1", ignoreCase = true)) {
                "$cleaned/chat/completions"
            } else {
                "$cleaned/v1/chat/completions"
            }
        }

        fun buildModelsUrl(baseUrl: String): String {
            val cleaned = baseUrl.trim().trimEnd('/').ifBlank { AiConfig.DEFAULT_LLM_BASE_URL }
            return if (cleaned.endsWith("/v1", ignoreCase = true)) {
                "$cleaned/models"
            } else {
                "$cleaned/v1/models"
            }
        }
    }
}
