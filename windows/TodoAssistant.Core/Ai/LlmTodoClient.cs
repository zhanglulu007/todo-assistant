using System.Globalization;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Ai;

/// <summary>
/// OpenAI-compatible DeepSeek Chat Completions function-calling client with automatic
/// deterministic offline fallback when offline mode is selected, API key is absent, or network fails.
/// </summary>
public sealed class LlmTodoClient
{
    private const int MaxTasksInPrompt = 60;
    private const int MaxOccurrencesInPrompt = 60;

    private static readonly string[] ChineseWeekdays =
        ["星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"];

    private readonly HttpClient _httpClient;
    private readonly HolidayCalendar _holidays;

    public LlmTodoClient(HttpClient httpClient, HolidayCalendar? holidays = null)
    {
        _httpClient = httpClient ?? throw new ArgumentNullException(nameof(httpClient));
        _holidays = holidays ?? HolidayCalendar.Default;
    }

    public static string BuildChatCompletionsUrl(string? baseUrl)
    {
        string clean = NormalizeBaseUrl(baseUrl);
        return clean.EndsWith("/v1", StringComparison.OrdinalIgnoreCase)
            ? $"{clean}/chat/completions"
            : $"{clean}/v1/chat/completions";
    }

    public static string BuildModelsUrl(string? baseUrl)
    {
        string clean = NormalizeBaseUrl(baseUrl);
        return clean.EndsWith("/v1", StringComparison.OrdinalIgnoreCase)
            ? $"{clean}/models"
            : $"{clean}/v1/models";
    }

    public async Task<AiPlanResult> PlanAsync(
        string inputText,
        AiContextSnapshot context,
        AiRuntimeConfig config,
        string? apiKey,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(context);
        ArgumentNullException.ThrowIfNull(config);

        string trimmedInput = inputText?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(trimmedInput))
        {
            return new AiPlanResult("请输入待办指令，或点击语音输入。", [], UsedOfflineFallback: false);
        }

        if (config.PreferOfflineAiParser)
        {
            return OfflineNaturalLanguageParser.Parse(
                trimmedInput,
                context.NowMs,
                context.Timezone,
                context.ExistingTimerTitles,
                config.DefaultAckMode,
                config.DefaultCalendarMode,
                usedOfflineFallback: true,
                fallbackReason: "已开启离线规则模式");
        }

        string cleanKey = apiKey?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(cleanKey))
        {
            return OfflineNaturalLanguageParser.Parse(
                trimmedInput,
                context.NowMs,
                context.Timezone,
                context.ExistingTimerTitles,
                config.DefaultAckMode,
                config.DefaultCalendarMode,
                usedOfflineFallback: true,
                fallbackReason: "未配置 API Key，已自动使用离线规则解析");
        }

        try
        {
            string url = BuildChatCompletionsUrl(config.LlmBaseUrl);
            string model = string.IsNullOrWhiteSpace(config.LlmModel) ? "deepseek-flash" : config.LlmModel.Trim();
            string systemPrompt = BuildSystemPrompt(context, config);
            string requestBody = BuildChatCompletionsRequestJson(model, systemPrompt, trimmedInput);

            using var request = new HttpRequestMessage(HttpMethod.Post, url);
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", cleanKey);
            request.Content = new StringContent(requestBody, Encoding.UTF8, "application/json");

            using HttpResponseMessage response = await _httpClient.SendAsync(request, cancellationToken).ConfigureAwait(false);
            string responseText = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);

            if (!response.IsSuccessStatusCode)
            {
                string detail = ExtractErrorMessage(responseText);
                string reason = string.IsNullOrEmpty(detail)
                    ? $"在线模型返回 HTTP {(int)response.StatusCode}，已自动回退离线规则解析"
                    : $"在线模型调用失败（HTTP {(int)response.StatusCode}: {detail}），已自动回退离线规则解析";

                return OfflineNaturalLanguageParser.Parse(
                    trimmedInput,
                    context.NowMs,
                    context.Timezone,
                    context.ExistingTimerTitles,
                    config.DefaultAckMode,
                    config.DefaultCalendarMode,
                    usedOfflineFallback: true,
                    fallbackReason: reason);
            }

            return ParseChatCompletionsResponse(responseText, model, config, trimmedInput, context);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            return OfflineNaturalLanguageParser.Parse(
                trimmedInput,
                context.NowMs,
                context.Timezone,
                context.ExistingTimerTitles,
                config.DefaultAckMode,
                config.DefaultCalendarMode,
                usedOfflineFallback: true,
                fallbackReason: $"在线请求异常（{ex.Message}），已自动回退离线规则解析");
        }
    }

    public async Task<LlmConnectionTestResult> TestConnectionAsync(
        AiRuntimeConfig config,
        string? apiKey,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(config);
        string cleanKey = apiKey?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(cleanKey))
        {
            return new LlmConnectionTestResult(false, "请先输入并保存 API Key。");
        }

        try
        {
            string url = BuildModelsUrl(config.LlmBaseUrl);
            using var request = new HttpRequestMessage(HttpMethod.Get, url);
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", cleanKey);

            using HttpResponseMessage response = await _httpClient.SendAsync(request, cancellationToken).ConfigureAwait(false);
            string body = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);

            if (!response.IsSuccessStatusCode)
            {
                string err = ExtractErrorMessage(body);
                string msg = string.IsNullOrEmpty(err)
                    ? $"连通性测试失败：HTTP {(int)response.StatusCode} ({response.ReasonPhrase})"
                    : $"连通性测试失败：HTTP {(int)response.StatusCode} - {err}";
                return new LlmConnectionTestResult(false, msg);
            }

            var models = new List<string>();
            try
            {
                using JsonDocument doc = JsonDocument.Parse(body);
                if (doc.RootElement.TryGetProperty("data", out JsonElement dataElem) &&
                    dataElem.ValueKind == JsonValueKind.Array)
                {
                    foreach (JsonElement item in dataElem.EnumerateArray())
                    {
                        if (item.TryGetProperty("id", out JsonElement idElem) &&
                            idElem.ValueKind == JsonValueKind.String)
                        {
                            string? id = idElem.GetString();
                            if (!string.IsNullOrWhiteSpace(id))
                            {
                                models.Add(id);
                            }
                        }
                    }
                }
            }
            catch (JsonException)
            {
                // Non-standard /models response body is still HTTP 200 reachable.
            }

            string modelPreview = models.Count > 0
                ? $"（发现 {models.Count} 个模型，例如：{string.Join(", ", models.Take(5))}）"
                : string.Empty;
            return new LlmConnectionTestResult(true, $"连接成功，API 鉴权有效{modelPreview}。", models);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            return new LlmConnectionTestResult(false, $"连接异常：{ex.Message}");
        }
    }

    public string BuildSystemPrompt(AiContextSnapshot context, AiRuntimeConfig config)
    {
        TimeZoneInfo tz = TimeZoneHelper.ResolveTimeZone(context.Timezone);
        DateTimeOffset localNow = TimeZoneHelper.UtcMsToZoned(context.NowMs, tz);
        DateOnly localDate = DateOnly.FromDateTime(localNow.DateTime);
        string weekdayZh = ChineseWeekdays[(int)localNow.DayOfWeek];
        string isoNow = localNow.ToString("yyyy-MM-ddTHH:mm:sszzz", CultureInfo.InvariantCulture);

        // Current lunar date via lunar-csharp Lunar.FromDate
        Lunar.Lunar lunar = Lunar.Lunar.FromDate(new DateTime(localNow.Year, localNow.Month, localNow.Day));
        string lunarText = $"{lunar.YearInChinese}年{lunar.MonthInChinese}月{lunar.DayInChinese}";

        // Upcoming 14-day Chinese holidays / makeup workdays
        IReadOnlyList<(DateOnly Date, bool IsWorkday, string Label)> specialDays =
            _holidays.GetUpcomingSpecialDays(localDate, 14);

        var sb = new StringBuilder();
        sb.AppendLine("你是「待办助手 TodoAssistant」的智能待办与语音助手。请把用户的中文或英文自然语言请求准确转化为一个或多个工具调用。");
        sb.AppendLine();
        sb.AppendLine("## 当前时空上下文");
        sb.AppendLine($"- 当前本地时间：{isoNow}（{weekdayZh}）");
        sb.AppendLine($"- 时区：{context.Timezone}");
        sb.AppendLine($"- 当前农历：{lunarText}");
        sb.AppendLine($"- 默认确认模式：{config.DefaultAckMode.ToWireString()}；默认日历模式：{config.DefaultCalendarMode.ToWireString()}");

        if (specialDays.Count > 0)
        {
            sb.AppendLine("- 未来 14 天中国法定节假日/调休安排：");
            foreach (var (date, _, label) in specialDays)
            {
                sb.AppendLine($"  - {date:yyyy-MM-dd}：{label}");
            }
        }
        else
        {
            sb.AppendLine("- 未来 14 天无法定节假日或调休补班。");
        }

        sb.AppendLine();
        sb.AppendLine("## 当前活跃待办任务");
        if (context.ActiveTasks.Count == 0)
        {
            sb.AppendLine("（暂无活跃任务）");
        }
        else
        {
            foreach (AiTaskSummary t in context.ActiveTasks.Take(MaxTasksInPrompt))
            {
                string dueText = t.NextDueMs.HasValue
                    ? TimeZoneHelper.UtcMsToZoned(t.NextDueMs.Value, tz).ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture)
                    : "无";
                string timerPart = t.TimerMinutes.HasValue ? $", timerMinutes={t.TimerMinutes.Value}" : string.Empty;
                sb.AppendLine($"- taskId={t.Id} | title={t.Title} | trigger={t.TriggerType.ToWireString()}{timerPart} | nextDue={dueText} | ack={t.AckMode.ToWireString()}");
            }
        }

        sb.AppendLine();
        sb.AppendLine("## 当前活跃/今日/逾期实例（Occurrences）");
        if (context.ActiveOccurrences.Count == 0)
        {
            sb.AppendLine("（暂无活跃实例）");
        }
        else
        {
            foreach (AiOccurrenceSummary o in context.ActiveOccurrences.Take(MaxOccurrencesInPrompt))
            {
                long? eff = o.SnoozeUntilMs ?? o.ScheduledAtMs;
                string timeText = eff.HasValue
                    ? TimeZoneHelper.UtcMsToZoned(eff.Value, tz).ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture)
                    : "无定时";
                sb.AppendLine($"- occurrenceId={o.OccurrenceId} | taskId={o.TaskId} | title={o.Title} | state={o.State.ToWireString()} | at={timeText}");
            }
        }

        if (context.ExistingTimerTitles.Count > 0)
        {
            sb.AppendLine();
            sb.AppendLine($"## 现有计时模板：{string.Join("、", context.ExistingTimerTitles)}");
        }

        sb.AppendLine();
        sb.AppendLine("## 严格规则");
        sb.AppendLine("1. 对每一个明确的用户意图优先调用对应工具；复合指令可同时调用多个工具。");
        sb.AppendLine("2. 严禁编造 UUID！如果不确定 taskId/occurrenceId，请省略它们并填写准确的 taskTitleHint。");
        sb.AppendLine("3. RFC 5545 rrule 不得包含 'RRULE:' 前缀（例如直接写 'FREQ=WEEKLY;BYDAY=WE'）。");
        sb.AppendLine($"4. 所有 dueAtIso 和 snoozeUntilIso 必须带有本地时区偏移（例如 {localNow:yyyy-MM-ddTHH:mm:sszzz}）。");
        sb.AppendLine("5. 仅当用户明确要求删除时才调用 delete_task；查询待办使用只读的 query_tasks。");
        sb.AppendLine("6. 用简洁中文回复用户，说明你计划执行的操作。");

        return sb.ToString();
    }

    private AiPlanResult ParseChatCompletionsResponse(
        string responseText,
        string model,
        AiRuntimeConfig config,
        string originalInput,
        AiContextSnapshot context)
    {
        try
        {
            using JsonDocument doc = JsonDocument.Parse(responseText);
            if (!doc.RootElement.TryGetProperty("choices", out JsonElement choices) ||
                choices.ValueKind != JsonValueKind.Array ||
                choices.GetArrayLength() == 0)
            {
                return OfflineNaturalLanguageParser.Parse(
                    originalInput,
                    context.NowMs,
                    context.Timezone,
                    context.ExistingTimerTitles,
                    config.DefaultAckMode,
                    config.DefaultCalendarMode,
                    usedOfflineFallback: true,
                    fallbackReason: "在线模型未返回有效 choices，已自动回退离线规则解析");
            }

            JsonElement message = choices[0].GetProperty("message");
            string? assistantContent = message.TryGetProperty("content", out JsonElement contentElem) &&
                                       contentElem.ValueKind == JsonValueKind.String
                ? contentElem.GetString()?.Trim()
                : null;

            var operations = new List<AiOperation>();
            if (message.TryGetProperty("tool_calls", out JsonElement toolCalls) &&
                toolCalls.ValueKind == JsonValueKind.Array)
            {
                foreach (JsonElement tc in toolCalls.EnumerateArray())
                {
                    if (!tc.TryGetProperty("function", out JsonElement fn) || fn.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    string? toolName = fn.TryGetProperty("name", out JsonElement nameElem) && nameElem.ValueKind == JsonValueKind.String
                        ? nameElem.GetString()
                        : null;
                    if (string.IsNullOrWhiteSpace(toolName))
                    {
                        continue;
                    }

                    string argsJson = "{}";
                    if (fn.TryGetProperty("arguments", out JsonElement argsElem))
                    {
                        argsJson = argsElem.ValueKind == JsonValueKind.String
                            ? (argsElem.GetString() ?? "{}")
                            : argsElem.GetRawText();
                    }

                    AiOperation? op = OfflineNaturalLanguageParser.NormalizeToolCall(
                        toolName,
                        argsJson,
                        config.DefaultAckMode,
                        config.DefaultCalendarMode);
                    if (op is not null)
                    {
                        operations.Add(op);
                    }
                }
            }

            string reply = !string.IsNullOrWhiteSpace(assistantContent)
                ? assistantContent
                : operations.Count switch
                {
                    0 => "模型未生成具体操作，请换一种说法再试试。",
                    1 => $"已为你规划：{operations[0].Summary}",
                    _ => $"已为你规划 {operations.Count} 项操作，请预览确认后执行。"
                };

            return new AiPlanResult(
                AssistantReply: reply,
                Operations: operations,
                UsedOfflineFallback: false,
                FallbackReason: null,
                ModelUsed: model);
        }
        catch (Exception ex)
        {
            return OfflineNaturalLanguageParser.Parse(
                originalInput,
                context.NowMs,
                context.Timezone,
                context.ExistingTimerTitles,
                config.DefaultAckMode,
                config.DefaultCalendarMode,
                usedOfflineFallback: true,
                fallbackReason: $"解析在线响应失败（{ex.Message}），已自动回退离线规则解析");
        }
    }

    private static string BuildChatCompletionsRequestJson(string model, string systemPrompt, string userInput)
    {
        using var stream = new MemoryStream();
        using (var w = new Utf8JsonWriter(stream))
        {
            w.WriteStartObject();
            w.WriteString("model", model);
            w.WriteNumber("temperature", 0.1);
            w.WriteString("tool_choice", "auto");

            w.WritePropertyName("messages");
            w.WriteStartArray();
            w.WriteStartObject();
            w.WriteString("role", "system");
            w.WriteString("content", systemPrompt);
            w.WriteEndObject();
            w.WriteStartObject();
            w.WriteString("role", "user");
            w.WriteString("content", userInput);
            w.WriteEndObject();
            w.WriteEndArray();

            w.WritePropertyName("tools");
            w.WriteStartArray();
            WriteCreateTaskTool(w);
            WriteUpdateTaskTool(w);
            WriteCompleteOccurrenceTool(w);
            WriteSnoozeOccurrenceTool(w);
            WriteStartTimerTool(w);
            WriteDeleteTaskTool(w);
            WriteQueryTasksTool(w);
            w.WriteEndArray();

            w.WriteEndObject();
        }

        return Encoding.UTF8.GetString(stream.ToArray());
    }

    private static void WriteCreateTaskTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "create_task", "创建一条新待办、重复任务、农历提醒、工作日提醒、截止日或计时模板", () =>
        {
            WriteStringProp(w, "title", "待办标题（必填）");
            WriteStringProp(w, "notes", "补充备注");
            WriteEnumProp(w, "triggerType", "触发类型", ["once", "rrule", "interval", "timer", "deadline", "lunar", "workday", "inbox"]);
            WriteStringProp(w, "dueAtIso", "首次或截止时间 ISO-8601（含时区偏移）");
            WriteStringProp(w, "rrule", "RFC 5545 重复规则（不含 RRULE: 前缀）");
            WriteIntProp(w, "intervalDays", "完成后间隔天数（triggerType=interval 时必填）");
            WriteIntProp(w, "timerMinutes", "倒计时分钟数（triggerType=timer 时必填）");
            WriteIntProp(w, "timeOfDayMinutes", "当日分钟数 0..1439（如 09:00 为 540）");
            WriteIntArrayProp(w, "leadReminders", "截止日提前提醒分钟列表（如 [4320, 120]）");
            WriteIntProp(w, "lunarMonth", "农历月份 1..12");
            WriteIntProp(w, "lunarDay", "农历日 1..30");
            WriteBoolProp(w, "lunarIsLeap", "是否农历闰月");
            WriteEnumProp(w, "ackMode", "提醒确认模式", ["notify", "confirm", "alarm"]);
            WriteEnumProp(w, "calendarMode", "日历同步模式", ["off", "display", "remind"]);
            WriteStringArrayProp(w, "tags", "标签名称列表");
            WriteStringArrayProp(w, "subtasks", "子任务标题列表");
        }, required: ["title"]);
    }

    private static void WriteUpdateTaskTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "update_task", "修改已有活跃待办的标题、时间、周期、确认模式或归档状态", () =>
        {
            WriteStringProp(w, "taskId", "精确任务 UUID（不确定则省略）");
            WriteStringProp(w, "taskTitleHint", "用于匹配任务的标题关键词");
            WriteStringProp(w, "newTitle", "新标题");
            WriteStringProp(w, "notes", "新备注");
            WriteStringProp(w, "dueAtIso", "新时间 ISO-8601");
            WriteStringProp(w, "rrule", "新 RFC 5545 规则（不含 RRULE: 前缀）");
            WriteIntProp(w, "intervalDays", "新间隔天数");
            WriteIntProp(w, "timerMinutes", "新计时分钟数");
            WriteIntProp(w, "timeOfDayMinutes", "新当日分钟数 0..1439");
            WriteEnumProp(w, "ackMode", "新确认模式", ["notify", "confirm", "alarm"]);
            WriteEnumProp(w, "calendarMode", "新日历同步模式", ["off", "display", "remind"]);
            WriteBoolProp(w, "archived", "是否归档");
        });
    }

    private static void WriteCompleteOccurrenceTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "complete_occurrence", "将某条待办实例标记为已完成或跳过", () =>
        {
            WriteStringProp(w, "occurrenceId", "精确实例 ID（不确定则省略）");
            WriteStringProp(w, "taskId", "精确任务 UUID（不确定则省略）");
            WriteStringProp(w, "taskTitleHint", "用于匹配待办的标题关键词");
            WriteEnumProp(w, "action", "执行动作，默认 done", ["done", "skip"]);
        });
    }

    private static void WriteSnoozeOccurrenceTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "snooze_occurrence", "推迟某条待办实例或延长进行中的倒计时", () =>
        {
            WriteStringProp(w, "occurrenceId", "精确实例 ID（不确定则省略）");
            WriteStringProp(w, "taskId", "精确任务 UUID（不确定则省略）");
            WriteStringProp(w, "taskTitleHint", "用于匹配待办的标题关键词");
            WriteStringProp(w, "snoozeUntilIso", "推迟目标绝对时间 ISO-8601");
            WriteIntProp(w, "snoozeMinutes", "相对推迟或延长分钟数");
            WriteEnumProp(w, "preset", "快捷推迟预设", ["10m", "1h", "tonight", "tomorrow_morning"]);
        });
    }

    private static void WriteStartTimerTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "start_timer", "启动已有的计时模板；若无匹配模板且给出 timerMinutes 则自动新建并立即开始倒计时", () =>
        {
            WriteStringProp(w, "taskId", "精确计时模板 taskId（不确定则省略）");
            WriteStringProp(w, "taskTitleHint", "计时名称，如洗衣服、敷面膜、番茄钟");
            WriteIntProp(w, "timerMinutes", "倒计时时长（分钟，>=1）");
        });
    }

    private static void WriteDeleteTaskTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "delete_task", "软删除指定待办任务（破坏性操作，将要求用户二次确认）", () =>
        {
            WriteStringProp(w, "taskId", "精确任务 UUID（不确定则省略）");
            WriteStringProp(w, "taskTitleHint", "要删除的待办标题关键词");
            WriteStringProp(w, "reason", "删除原因");
        });
    }

    private static void WriteQueryTasksTool(Utf8JsonWriter w)
    {
        WriteToolEnvelope(w, "query_tasks", "只读查询本地待办列表，不修改数据库", () =>
        {
            WriteEnumProp(w, "scope", "查询范围", ["today", "overdue", "upcoming", "timers", "all", "search"]);
            WriteStringProp(w, "keyword", "当 scope=search 时的搜索关键词");
            WriteIntProp(w, "daysAhead", "当 scope=upcoming 时的未来天数，默认 7");
        }, required: ["scope"]);
    }

    private static void WriteToolEnvelope(
        Utf8JsonWriter w,
        string name,
        string description,
        Action writeProperties,
        string[]? required = null)
    {
        w.WriteStartObject();
        w.WriteString("type", "function");
        w.WritePropertyName("function");
        w.WriteStartObject();
        w.WriteString("name", name);
        w.WriteString("description", description);
        w.WritePropertyName("parameters");
        w.WriteStartObject();
        w.WriteString("type", "object");
        w.WritePropertyName("properties");
        w.WriteStartObject();
        writeProperties();
        w.WriteEndObject();
        if (required is { Length: > 0 })
        {
            w.WritePropertyName("required");
            w.WriteStartArray();
            foreach (string r in required)
            {
                w.WriteStringValue(r);
            }
            w.WriteEndArray();
        }
        w.WriteEndObject();
        w.WriteEndObject();
        w.WriteEndObject();
    }

    private static void WriteStringProp(Utf8JsonWriter w, string name, string desc)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "string");
        w.WriteString("description", desc);
        w.WriteEndObject();
    }

    private static void WriteIntProp(Utf8JsonWriter w, string name, string desc)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "integer");
        w.WriteString("description", desc);
        w.WriteEndObject();
    }

    private static void WriteBoolProp(Utf8JsonWriter w, string name, string desc)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "boolean");
        w.WriteString("description", desc);
        w.WriteEndObject();
    }

    private static void WriteEnumProp(Utf8JsonWriter w, string name, string desc, string[] values)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "string");
        w.WriteString("description", desc);
        w.WritePropertyName("enum");
        w.WriteStartArray();
        foreach (string v in values)
        {
            w.WriteStringValue(v);
        }
        w.WriteEndArray();
        w.WriteEndObject();
    }

    private static void WriteIntArrayProp(Utf8JsonWriter w, string name, string desc)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "array");
        w.WriteString("description", desc);
        w.WritePropertyName("items");
        w.WriteStartObject();
        w.WriteString("type", "integer");
        w.WriteEndObject();
        w.WriteEndObject();
    }

    private static void WriteStringArrayProp(Utf8JsonWriter w, string name, string desc)
    {
        w.WritePropertyName(name);
        w.WriteStartObject();
        w.WriteString("type", "array");
        w.WriteString("description", desc);
        w.WritePropertyName("items");
        w.WriteStartObject();
        w.WriteString("type", "string");
        w.WriteEndObject();
        w.WriteEndObject();
    }

    private static string NormalizeBaseUrl(string? baseUrl)
    {
        string trimmed = string.IsNullOrWhiteSpace(baseUrl)
            ? "https://api.deepseek.com"
            : baseUrl.Trim();
        return trimmed.TrimEnd('/');
    }

    private static string ExtractErrorMessage(string body)
    {
        if (string.IsNullOrWhiteSpace(body))
        {
            return string.Empty;
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(body);
            if (doc.RootElement.TryGetProperty("error", out JsonElement err))
            {
                if (err.ValueKind == JsonValueKind.Object &&
                    err.TryGetProperty("message", out JsonElement msg) &&
                    msg.ValueKind == JsonValueKind.String)
                {
                    return msg.GetString()?.Trim() ?? string.Empty;
                }

                if (err.ValueKind == JsonValueKind.String)
                {
                    return err.GetString()?.Trim() ?? string.Empty;
                }
            }

            if (doc.RootElement.TryGetProperty("message", out JsonElement rootMsg) &&
                rootMsg.ValueKind == JsonValueKind.String)
            {
                return rootMsg.GetString()?.Trim() ?? string.Empty;
            }
        }
        catch (JsonException)
        {
            // Fall through to plain snippet.
        }

        string snippet = body.Trim();
        return snippet.Length > 160 ? snippet[..160] + "…" : snippet;
    }
}
