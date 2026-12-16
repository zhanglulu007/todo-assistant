using System.Collections.Concurrent;
using System.Security;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Extensions.Logging;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Recurrence;
using TodoAssistant.Core.Scheduling;
using TodoAssistant.Core.Settings;
using TodoAssistant.Presentation;
using Windows.Data.Xml.Dom;
using Windows.UI.Notifications;

namespace TodoAssistant.App.Services;

/// <summary>
/// Native Windows Toast notifications with action buttons backed by WinRT ToastNotificationManager
/// + explicit short AUMID ("TodoAssistant.App") + in-process COM INotificationActivationCallback so
/// notifications and cold-start activations work reliably for unpackaged WinUI 3 apps (including
/// elevated / EnableLUA=0). Supports both M0 diagnostic test toasts and M1 real occurrence toasts.
/// </summary>
public sealed class NotificationService : INotificationSink, IDisposable
{
    private const string ReminderGroup = "todoassistant-reminders";
    private const string OccurrenceGroup = "todoassistant-occurrences";
    private const string CatchUpTag = "catchup-summary";
    private const string DailyDigestTag = "daily-digest";
    private const string QuickTimerTag = "quick-timer";
    private const string ActionConfirmTag = "action-confirm";
    public const string OccurrenceSchedulerPrefix = "occ:";

    private readonly IReminderScheduler _scheduler;
    private readonly AppDatabase _database;
    private readonly AppSettings _settings;
    private readonly DiagnosticsState _diagnostics;
    private readonly ILogger<NotificationService> _logger;
    private readonly ToastComActivator _comActivator = new();
    private readonly ToastActivationCoordinator _activationCoordinator = new();
    private readonly ConcurrentDictionary<string, CancellationTokenSource> _alarmRingTimers = new(StringComparer.Ordinal);

    private ToastNotifier? _notifier;
    private Action? _showMainWindowCallback;
    private bool _initialized;
    private volatile bool _disposed;
    private bool _pendingColdStartFromToast;

    public bool IsRegistered { get; private set; }
    public bool IsSystemNotificationsEnabled =>
        IsRegistered && _notifier is not null && _notifier.Setting == NotificationSetting.Enabled;

    public NotificationSetting? CurrentNotificationSetting => _notifier?.Setting;

    public string CurrentNotificationSettingDescription =>
        !IsRegistered || _notifier is null
            ? "通知服务未注册"
            : DescribeSetting(_notifier.Setting);

    public NotificationService(
        IReminderScheduler scheduler,
        AppDatabase database,
        AppSettings settings,
        DiagnosticsState diagnostics,
        ILogger<NotificationService> logger)
    {
        _scheduler = scheduler;
        _database = database;
        _settings = settings;
        _diagnostics = diagnostics;
        _logger = logger;

        _scheduler.ReminderDue += OnReminderDue;
    }

    public void SetShowMainWindowCallback(Action showMainWindowCallback)
    {
        _showMainWindowCallback = showMainWindowCallback;
    }

    public void SetOccurrenceActionHandler(Func<string, string, bool, Task<bool>> handler)
    {
        _ = Task.Run(() => BindOccurrenceActionHandlerAndReplayAsync(handler));
    }

    public async Task BindOccurrenceActionHandlerAndReplayAsync(Func<string, string, bool, Task<bool>> handler)
    {
        // S-01 / P2-17: Drain and replay any cold-start toast activations deterministically before catch-up runs.
        IReadOnlyList<(PendingToastActivation Activation, bool ShouldShowMainWindow)> replayed =
            await _activationCoordinator.BindHandlerAndReplayAsync(
                handler,
                onExpired: expired => LogEventAsync(
                    "notification",
                    "toast_activation_expired",
                    $"冷启动 Toast 动作已超过 30 秒有效期，已忽略：{expired.Action}",
                    expired.OccurrenceId)).ConfigureAwait(false);

        foreach ((_, bool shouldShow) in replayed)
        {
            if (shouldShow)
            {
                _diagnostics.RunOnUi(() => _showMainWindowCallback?.Invoke());
            }
        }
    }

    public void MarkColdStartFromToast(bool startedFromToast)
    {
        _pendingColdStartFromToast = startedFromToast;
    }

    public void Initialize(bool skipComRegistration = false)
    {
        if (_initialized)
        {
            return;
        }

        _initialized = true;

        if (skipComRegistration)
        {
            IsRegistered = false;
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = false;
                _diagnostics.ToastStatusText = "隔离数据目录模式（已跳过系统 COM 注册）";
            });
            return;
        }

        try
        {
            string iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "app.png");
            ToastComActivator.RegisterComRegistry("待办助手", File.Exists(iconPath) ? iconPath : null);
            _comActivator.RegisterClassObject(OnComNotificationActivated);

            _notifier = ToastNotificationManager.CreateToastNotifier(ToastComActivator.AppUserModelId);
            NotificationSetting setting = _notifier.Setting;

            IsRegistered = true;
            string statusText = setting == NotificationSetting.Enabled
                ? $"已注册 (WinRT Toast · {ToastComActivator.AppUserModelId})"
                : $"已注册，但系统通知受限：{DescribeSetting(setting)}";

            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = true;
                _diagnostics.ToastStatusText = statusText;
            });

            _ = LogEventAsync(
                category: "notification",
                action: "registered",
                summary: $"WinRT Toast 注册成功 ({ToastComActivator.AppUserModelId})",
                details: $"setting={setting}, clsid={ToastComActivator.ActivatorClsid:B}");
        }
        catch (Exception ex)
        {
            IsRegistered = false;
            _logger.LogError(ex, "Failed to register WinRT Toast notification service.");
            _diagnostics.RunOnUi(() =>
            {
                _diagnostics.ToastRegistered = false;
                _diagnostics.ToastStatusText = $"注册失败: {ex.Message}";
            });

            _ = LogEventAsync("notification", "register_failed", "WinRT Toast 注册失败", details: ex.Message);
        }
    }

    // =========================================================================
    // M1 Real Occurrence & Catch-Up Notifications
    // =========================================================================

    public async Task<bool> SendOccurrenceNotificationAsync(
        Occurrence occurrence,
        TaskItem task,
        bool isLeadReminder,
        int? leadMinutesFired,
        bool silent = false)
    {
        if (!IsRegistered || _notifier is null)
        {
            await LogEventAsync("notification", "occ_send_failed", $"通知未注册，无法发送：{task.Title}", occurrence.Id).ConfigureAwait(false);
            return false;
        }

        try
        {
            NotificationSetting setting = _notifier.Setting;
            if (setting != NotificationSetting.Enabled)
            {
                string blockedMsg = $"系统当前阻止了本应用通知：{DescribeSetting(setting)}";
                _diagnostics.RunOnUi(() => _diagnostics.ToastStatusText = blockedMsg);
                await LogEventAsync("notification", "blocked", blockedMsg, occurrence.Id, $"setting={setting}").ConfigureAwait(false);
                return false;
            }

            string title = ToastTextHelper.SanitizeXmlText(
                task.TriggerType == TriggerType.Timer && !isLeadReminder
                    ? $"计时结束 · {task.Title}"
                    : task.Title);

            string subtitle = ToastTextHelper.SanitizeXmlText(
                BuildOccurrenceSubtitle(occurrence, task, isLeadReminder, leadMinutesFired));
            string? notesPreview = ToastTextHelper.TruncatePreview(task.Notes, maxTextElements: 90);

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string localTz = TimeZoneHelper.GetDefaultIanaTimeZoneId();

            string xmlPayload = ToastPayloadBuilder.BuildOccurrenceToastXml(
                occurrence: occurrence,
                task: task,
                isLeadReminder: isLeadReminder,
                subtitle: subtitle,
                notesPreview: notesPreview,
                silent: silent,
                alarmLoopSound: _settings.AlarmLoopSound,
                privacyHideTitle: _settings.PrivacyHideToastTitle,
                nowMs: nowMs,
                timezone: localTz);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = ToOccurrenceToastTag(occurrence.Id),
                Group = OccurrenceGroup,
                SuppressPopup = silent
            };

            string occId = occurrence.Id;
            CancelAlarmRingTimer(occId);

            toast.Activated += OnToastObjectActivated;
            toast.Dismissed += (_, _) => CancelAlarmRingTimer(occId);
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            if (ToastPayloadBuilder.ShouldEnforceAlarmRingDuration(
                    silent, isLeadReminder, task.AckMode, _settings.AlarmLoopSound))
            {
                string silentFollowUpXml = ToastPayloadBuilder.BuildOccurrenceToastXml(
                    occurrence: occurrence,
                    task: task,
                    isLeadReminder: isLeadReminder,
                    subtitle: subtitle,
                    notesPreview: notesPreview,
                    silent: true,
                    alarmLoopSound: _settings.AlarmLoopSound,
                    privacyHideTitle: _settings.PrivacyHideToastTitle,
                    nowMs: nowMs,
                    timezone: localTz);
                ScheduleAlarmRingTimeout(
                    occId,
                    silentFollowUpXml,
                    ToastPayloadBuilder.ResolveAlarmRingDuration(_settings.AlarmRingDurationSeconds));
            }

            string logTitle = _settings.PrivacyHideToastTitle ? "待办提醒（隐私模式）" : title;
            await LogEventAsync(
                category: "notification",
                action: silent ? "occ_silent_sent" : (isLeadReminder ? "occ_lead_sent" : "occ_sent"),
                summary: $"{(silent ? "已静默投递" : "已提醒")}：{logTitle}（{subtitle}）",
                reminderId: occurrence.Id,
                details: $"ack={task.AckMode.ToWireString()}, nag={occurrence.NagCount}, silent={silent}, privacy={_settings.PrivacyHideToastTitle}").ConfigureAwait(false);

            return true;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show occurrence toast for {OccurrenceId}.", occurrence.Id);
            await LogEventAsync("notification", "occ_send_failed", $"发送提醒失败：{ex.Message}", occurrence.Id).ConfigureAwait(false);
            return false;
        }
    }

    public async Task<bool> SendCatchUpSummaryNotificationAsync(
        int missedCount,
        IReadOnlyList<string> topTitles,
        CatchUpReason reason = CatchUpReason.SleepResume)
    {
        if (missedCount <= 0 || !IsRegistered || _notifier is null)
        {
            return false;
        }

        try
        {
            if (_notifier.Setting != NotificationSetting.Enabled)
            {
                return false;
            }

            string title = reason switch
            {
                CatchUpReason.SleepResume => $"休眠期间错过了 {missedCount} 条待办提醒",
                CatchUpReason.QuietHoursEnded => $"夜间静默期间有 {missedCount} 条待办提醒",
                CatchUpReason.SimultaneousDue => $"有 {missedCount} 条待办已到提醒时间",
                _ => $"应用未运行期间错过了 {missedCount} 条待办提醒"
            };
            bool hideTitle = _settings.PrivacyHideToastTitle;
            string preview = hideTitle || topTitles.Count == 0
                ? "请打开应用查看并处理。"
                : ToastTextHelper.SanitizeXmlText(
                    string.Join("、", topTitles.Take(4)) + (missedCount > 4 ? $" 等 {missedCount} 项" : string.Empty));

            string xmlPayload = BuildCatchUpToastXml(title, preview);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = CatchUpTag,
                Group = OccurrenceGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            await LogEventAsync(
                category: "notification",
                action: "catchup_summary_sent",
                summary: title,
                details: preview).ConfigureAwait(false);

            return true;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show catch-up summary toast.");
            return false;
        }
    }

    public async Task<bool> SendActionConfirmationToastAsync(string title, string body)
    {
        if (!IsRegistered || _notifier is null)
        {
            return false;
        }

        try
        {
            if (_notifier.Setting != NotificationSetting.Enabled)
            {
                return false;
            }

            string safeTitle = ToastTextHelper.SanitizeXmlText(title);
            string safeBody = _settings.PrivacyHideToastTitle
                ? "操作已完成，打开应用查看详情。"
                : ToastTextHelper.TruncatePreview(body, maxTextElements: 100) ?? string.Empty;
            string escapedTitle = SecurityElement.Escape(safeTitle) ?? safeTitle;
            string escapedBody = SecurityElement.Escape(safeBody) ?? safeBody;

            string xmlPayload =
                $"""
                <toast launch="action=occ_open;id={ActionConfirmTag}">
                  <visual>
                    <binding template="ToastGeneric">
                      <text>{escapedTitle}</text>
                      <text>{escapedBody}</text>
                    </binding>
                  </visual>
                </toast>
                """;
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = ActionConfirmTag,
                Group = OccurrenceGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;
            _notifier.Show(toast);
            return true;
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed to show confirmation toast.");
            return false;
        }
    }

    public async Task<bool> SendMissedDigestNotificationAsync(
        int count,
        IReadOnlyList<string> topTitles,
        bool isTest = false)
    {
        if (count <= 0 && !isTest)
        {
            return false;
        }

        if (!IsRegistered || _notifier is null)
        {
            await LogEventAsync("notification", "daily_digest_send_failed", "通知未注册，无法发送每日汇总。", DailyDigestTag).ConfigureAwait(false);
            return false;
        }

        try
        {
            NotificationSetting setting = _notifier.Setting;
            if (setting != NotificationSetting.Enabled)
            {
                string blockedMsg = $"系统当前阻止了本应用通知：{DescribeSetting(setting)}";
                _diagnostics.RunOnUi(() => _diagnostics.ToastStatusText = blockedMsg);
                await LogEventAsync("notification", "blocked", blockedMsg, DailyDigestTag, $"setting={setting}").ConfigureAwait(false);
                return false;
            }

            string title;
            string preview;
            if (count > 0)
            {
                title = $"待办每日汇总 · 有 {count} 项未确认/错过提醒";
                preview = _settings.PrivacyHideToastTitle || topTitles.Count == 0
                    ? "请打开应用查看并处理未确认或错过的待办。"
                    : ToastTextHelper.SanitizeXmlText(
                        string.Join("、", topTitles.Take(4)) + (count > 4 ? $" 等 {count} 项" : string.Empty));
            }
            else
            {
                title = "待办每日汇总（测试） · 当前无未确认/错过提醒";
                preview = "每日汇总通知通道正常，当前没有待确认或错过的提醒。";
            }

            string xmlPayload = BuildDailyDigestToastXml(title, preview);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = DailyDigestTag,
                Group = OccurrenceGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            await LogEventAsync(
                category: "notification",
                action: isTest ? "daily_digest_test_sent" : "daily_digest_toast_sent",
                summary: title,
                reminderId: DailyDigestTag,
                details: preview).ConfigureAwait(false);

            return true;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show daily missed digest toast.");
            await LogEventAsync("notification", "daily_digest_send_failed", $"发送每日汇总失败：{ex.Message}", DailyDigestTag).ConfigureAwait(false);
            return false;
        }
    }

    public async Task<bool> SendQuickTimerStartedToastAsync(
        string taskTitle,
        int timerMinutes,
        long dueAtMs)
    {
        if (!IsRegistered || _notifier is null)
        {
            return false;
        }

        try
        {
            if (_notifier.Setting != NotificationSetting.Enabled)
            {
                return false;
            }

            int clampedMinutes = Math.Max(1, timerMinutes);
            DateTimeOffset dueLocal = DateTimeOffset.FromUnixTimeMilliseconds(dueAtMs).ToLocalTime();
            string title = _settings.PrivacyHideToastTitle
                ? "已开始计时"
                : ToastTextHelper.SanitizeXmlText($"已开始计时 · {taskTitle}");
            string body = ToastTextHelper.SanitizeXmlText($"时长 {clampedMinutes} 分钟 · 将于 {dueLocal:HH:mm:ss} 提醒");

            string xmlPayload = BuildQuickTimerStartedToastXml(title, body);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = QuickTimerTag,
                Group = OccurrenceGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            await LogEventAsync(
                category: "notification",
                action: "quick_timer_started",
                summary: title,
                reminderId: QuickTimerTag,
                details: body).ConfigureAwait(false);

            return true;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show quick timer started toast for '{TaskTitle}'.", taskTitle);
            return false;
        }
    }

    public void RemoveOccurrenceToast(string occurrenceId)
    {
        if (string.IsNullOrWhiteSpace(occurrenceId))
        {
            return;
        }

        CancelAlarmRingTimer(occurrenceId);

        try
        {
            ToastNotificationManager.History.Remove(
                ToOccurrenceToastTag(occurrenceId),
                OccurrenceGroup,
                ToastComActivator.AppUserModelId);
        }
        catch
        {
            // Non-fatal cleanup.
        }
    }

    // =========================================================================
    // M0 Diagnostic Test Notifications (Preserved Intact)
    // =========================================================================

    public async Task<(bool Ok, string ReminderId, string Message)> SendTestReminderAsync(
        string? title = null,
        string? body = null,
        string? reminderId = null)
    {
        string id = string.IsNullOrWhiteSpace(reminderId)
            ? UuidV7Generator.Shared.NextString()
            : reminderId;

        string finalTitle = string.IsNullOrWhiteSpace(title)
            ? "待办助手 · 测试提醒"
            : title;

        string finalBody = string.IsNullOrWhiteSpace(body)
            ? $"触发时间：{DateTimeOffset.Now:HH:mm:ss}（可点击下方“完成”或“10分钟后”）"
            : body;

        if (!IsRegistered || _notifier is null)
        {
            string msg = "通知服务未注册，无法发送 Toast。";
            await LogEventAsync("notification", "send_failed", msg, id).ConfigureAwait(false);
            return (false, id, msg);
        }

        try
        {
            NotificationSetting setting = _notifier.Setting;
            if (setting != NotificationSetting.Enabled)
            {
                string blockedMsg = $"系统当前阻止了本应用通知：{DescribeSetting(setting)}";
                _diagnostics.RunOnUi(() => _diagnostics.ToastStatusText = blockedMsg);
                await LogEventAsync("notification", "blocked", blockedMsg, id, $"setting={setting}").ConfigureAwait(false);
                return (false, id, blockedMsg);
            }

            string xmlPayload = BuildReminderToastXml(id, finalTitle, finalBody);
            var xmlDoc = new XmlDocument();
            xmlDoc.LoadXml(xmlPayload);

            var toast = new ToastNotification(xmlDoc)
            {
                Tag = ToToastTag(id),
                Group = ReminderGroup
            };

            toast.Activated += OnToastObjectActivated;
            toast.Failed += OnToastFailed;

            _notifier.Show(toast);

            await LogEventAsync(
                category: "notification",
                action: "sent",
                summary: $"已发送 Toast：{finalTitle}",
                reminderId: id,
                details: finalBody).ConfigureAwait(false);

            return (true, id, "已发送测试提醒");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to show toast notification.");
            await LogEventAsync(
                category: "notification",
                action: "send_failed",
                summary: $"发送 Toast 失败：{ex.Message}",
                reminderId: id).ConfigureAwait(false);
            return (false, id, ex.Message);
        }
    }

    public async Task<ScheduledReminder> ScheduleTestReminderInSecondsAsync(int seconds)
    {
        string id = UuidV7Generator.Shared.NextString();
        DateTimeOffset dueAtUtc = DateTimeOffset.UtcNow.AddSeconds(seconds);

        var reminder = new ScheduledReminder(
            Id: id,
            Title: $"待办助手 · {seconds} 秒定时测试提醒",
            Body: $"计划于 {dueAtUtc.ToLocalTime():HH:mm:ss} 触发（来自内置调度器）",
            DueAtUtc: dueAtUtc);

        _scheduler.Schedule(reminder);
        UpdatePendingCount();

        await LogEventAsync(
            category: "scheduler",
            action: "scheduled",
            summary: $"已排程 {seconds} 秒后提醒（{dueAtUtc.ToLocalTime():HH:mm:ss}）",
            reminderId: id).ConfigureAwait(false);

        return reminder;
    }

    /// <summary>
    /// Handles a toast activation (either in-process Activated/COM callback or cold-launch COM activation).
    /// Returns true if the main window should be shown/activated.
    /// </summary>
    public async Task<bool> HandleToastActivationAsync(string rawArgument, bool isColdStart)
    {
        Dictionary<string, string> parsed = ParseArguments(rawArgument);

        string action = parsed.TryGetValue("action", out string? a) ? a : "open";
        string reminderId = parsed.TryGetValue("id", out string? id) ? id : "unknown";

        string dedupKey = $"{action}|{reminderId}|{rawArgument}";
        // S-05: Atomic check-and-set deduplication slot (zero race window between COM & ToastActivated channels).
        if (!_activationCoordinator.TryAcquireDedupSlot(dedupKey))
        {
            return false;
        }

        // S-01: Route M1 occurrence actions via ToastActivationCoordinator so cold-start clicks arriving
        // before ReminderOrchestratorService binds its handler are queued and replayed instead of dropped.
        if (action.StartsWith("occ_", StringComparison.OrdinalIgnoreCase))
        {
            CancelAlarmRingTimer(reminderId);
            string normalizedAction = action.ToLowerInvariant();
            (_, bool shouldShowMain, _) = await _activationCoordinator.DispatchOrEnqueueAsync(
                normalizedAction,
                reminderId,
                isColdStart,
                onDeferred: deferred => LogEventAsync(
                    "notification",
                    "toast_activation_deferred",
                    $"冷启动 Toast 动作已入队等待编排器就绪：{deferred.Action}",
                    deferred.OccurrenceId)).ConfigureAwait(false);

            return shouldShowMain;
        }

        // Preserve M0 diagnostic test toast callbacks intact.
        string sourceTag = isColdStart ? "冷启动唤起" : "运行中回调";

        if (string.Equals(action, "done", StringComparison.OrdinalIgnoreCase))
        {
            _scheduler.Cancel(reminderId);
            RemoveFromActionCenter(reminderId);
            UpdatePendingCount();

            await LogEventAsync(
                category: "notification",
                action: "done",
                summary: $"用户点击【完成】({sourceTag})",
                reminderId: reminderId,
                details: rawArgument).ConfigureAwait(false);

            return false;
        }

        if (string.Equals(action, "snooze", StringComparison.OrdinalIgnoreCase))
        {
            RemoveFromActionCenter(reminderId);
            DateTimeOffset snoozeDueUtc = DateTimeOffset.UtcNow.AddMinutes(10);
            var snoozed = new ScheduledReminder(
                Id: reminderId,
                Title: "待办助手 · 推迟后的提醒",
                Body: $"已推迟 10 分钟，计划于 {snoozeDueUtc.ToLocalTime():HH:mm:ss} 再次提醒",
                DueAtUtc: snoozeDueUtc);

            _scheduler.Schedule(snoozed);
            UpdatePendingCount();

            await LogEventAsync(
                category: "notification",
                action: "snooze",
                summary: $"用户点击【10分钟后】({sourceTag})，已重新排程至 {snoozeDueUtc.ToLocalTime():HH:mm:ss}",
                reminderId: reminderId,
                details: rawArgument).ConfigureAwait(false);

            return false;
        }

        await LogEventAsync(
            category: "notification",
            action: "open",
            summary: $"用户点击通知主体 ({sourceTag})",
            reminderId: reminderId,
            details: rawArgument).ConfigureAwait(false);

        return true;
    }

    private void OnComNotificationActivated(string appUserModelId, string invokedArgs)
    {
        bool isColdStart = _pendingColdStartFromToast;
        _pendingColdStartFromToast = false;
        DispatchActivation(invokedArgs, isColdStart);
    }

    private void OnToastObjectActivated(ToastNotification sender, object args)
    {
        string rawArgs = args is ToastActivatedEventArgs toastArgs ? toastArgs.Arguments : string.Empty;
        DispatchActivation(rawArgs, isColdStart: false);
    }

    private void OnToastFailed(ToastNotification sender, ToastFailedEventArgs args)
    {
        string err = args.ErrorCode?.Message ?? "Unknown WinRT Toast failure";
        _logger.LogError(args.ErrorCode, "WinRT Toast delivery failed for tag {Tag}.", sender.Tag);
        _ = LogEventAsync(
            category: "notification",
            action: "delivery_failed",
            summary: $"系统通知投递失败：{err}",
            reminderId: sender.Tag,
            details: args.ErrorCode?.HResult.ToString("X8"));
    }

    private void DispatchActivation(string rawArgs, bool isColdStart)
    {
        _ = Task.Run(async () =>
        {
            bool shouldShowWindow = await HandleToastActivationAsync(rawArgs, isColdStart).ConfigureAwait(false);
            if (shouldShowWindow)
            {
                _diagnostics.RunOnUi(() => _showMainWindowCallback?.Invoke());
            }
        });
    }

    private void OnReminderDue(object? sender, ReminderDueEventArgs e)
    {
        // Real occurrence reminders are handled by ReminderOrchestratorService.
        if (e.Reminder.Id.StartsWith(OccurrenceSchedulerPrefix, StringComparison.Ordinal))
        {
            return;
        }

        UpdatePendingCount();

        _ = Task.Run(async () =>
        {
            await LogEventAsync(
                category: "scheduler",
                action: "fired",
                summary: $"调度器到点触发：{e.Reminder.Title}",
                reminderId: e.Reminder.Id,
                details: $"due={e.Reminder.DueAtUtc.ToLocalTime():HH:mm:ss}, fired={e.FiredAtUtc.ToLocalTime():HH:mm:ss}")
                .ConfigureAwait(false);

            await SendTestReminderAsync(
                title: e.Reminder.Title,
                body: e.Reminder.Body,
                reminderId: e.Reminder.Id).ConfigureAwait(false);
        });
    }

    private void UpdatePendingCount()
    {
        int count = _scheduler.GetPending().Count;
        _diagnostics.RunOnUi(() => _diagnostics.PendingReminderCount = count);
    }

    private static void RemoveFromActionCenter(string reminderId)
    {
        if (string.IsNullOrWhiteSpace(reminderId) || reminderId == "unknown")
        {
            return;
        }

        try
        {
            ToastNotificationManager.History.Remove(
                ToToastTag(reminderId),
                ReminderGroup,
                ToastComActivator.AppUserModelId);
        }
        catch
        {
            // Non-fatal cleanup.
        }
    }

    private static string BuildOccurrenceSubtitle(
        Occurrence occurrence,
        TaskItem task,
        bool isLeadReminder,
        int? leadMinutesFired)
    {
        string timeText = occurrence.ScheduledAtMs.HasValue
            ? RelativeTimeFormatter.FormatRelativeDateTime(occurrence.ScheduledAtMs.Value)
            : string.Empty;

        if (isLeadReminder && leadMinutesFired.HasValue)
        {
            return $"提前 {FormatLeadMinutes(leadMinutesFired.Value)} 提醒 · 截止 {timeText}";
        }

        var parts = new List<string>();
        if (task.AckMode is AckMode.Confirm or AckMode.Alarm)
        {
            NagPolicy policy = task.GetNagPolicy();
            string badge = policy.MaxCount > 0
                ? $"第 {occurrence.NagCount}/{policy.MaxCount} 次提醒"
                : $"第 {occurrence.NagCount} 次提醒";
            parts.Add(badge);
        }

        if (task.TriggerType == TriggerType.Timer)
        {
            // N-53: Compute actual timer duration including extensions when ScheduledAtMs/SnoozeUntilMs/LastFiredAtMs exist.
            int baseMinutes = Math.Max(0, task.TimerMinutes ?? 0);
            int effectiveMinutes = baseMinutes;
            if (occurrence.ScheduledAtMs.HasValue && occurrence.SnoozeUntilMs.HasValue &&
                occurrence.SnoozeUntilMs.Value > occurrence.ScheduledAtMs.Value)
            {
                int extraMin = (int)Math.Round((occurrence.SnoozeUntilMs.Value - occurrence.ScheduledAtMs.Value) / 60_000.0);
                if (extraMin > 0)
                {
                    effectiveMinutes = baseMinutes > 0 ? baseMinutes + extraMin : extraMin;
                }
            }

            parts.Add(effectiveMinutes > 0 ? $"计时 {effectiveMinutes} 分钟已到" : "倒计时已到");
        }
        else
        {
            parts.Add(task.TriggerType.ToDisplayName());
            if (!string.IsNullOrEmpty(timeText))
            {
                parts.Add($"计划 {timeText}");
            }
        }

        return string.Join(" · ", parts);
    }

    private static string FormatLeadMinutes(int minutes)
    {
        if (minutes >= 1440 && minutes % 1440 == 0)
        {
            return $"{minutes / 1440} 天";
        }

        if (minutes >= 60 && minutes % 60 == 0)
        {
            return $"{minutes / 60} 小时";
        }

        return $"{minutes} 分钟";
    }

    private static string BuildCatchUpToastXml(string title, string body)
    {
        string escapedTitle = SecurityElement.Escape(title) ?? title;
        string escapedBody = SecurityElement.Escape(body) ?? body;

        return
            $"""
            <toast launch="action=occ_open;id=catchup" scenario="reminder">
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedBody}</text>
                </binding>
              </visual>
              <actions>
                <action content="查看今日待办" arguments="action=occ_open;id=catchup" activationType="foreground" />
              </actions>
            </toast>
            """;
    }

    private static string BuildDailyDigestToastXml(string title, string body)
    {
        string escapedTitle = SecurityElement.Escape(title) ?? title;
        string escapedBody = SecurityElement.Escape(body) ?? body;

        return
            $"""
            <toast launch="action=occ_open;id={DailyDigestTag}" scenario="reminder">
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedBody}</text>
                </binding>
              </visual>
              <actions>
                <action content="查看今日待办" arguments="action=occ_open;id={DailyDigestTag}" activationType="foreground" />
              </actions>
            </toast>
            """;
    }

    private static string BuildQuickTimerStartedToastXml(string title, string body)
    {
        string escapedTitle = SecurityElement.Escape(title) ?? title;
        string escapedBody = SecurityElement.Escape(body) ?? body;

        return
            $"""
            <toast launch="action=occ_open;id={QuickTimerTag}">
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedBody}</text>
                </binding>
              </visual>
              <actions>
                <action content="查看今日待办" arguments="action=occ_open;id={QuickTimerTag}" activationType="foreground" />
              </actions>
            </toast>
            """;
    }

    private static string BuildReminderToastXml(string id, string title, string body)
    {
        string escapedId = SecurityElement.Escape(id) ?? id;
        string escapedTitle = SecurityElement.Escape(title) ?? title;
        string escapedBody = SecurityElement.Escape(body) ?? body;

        return
            $"""
            <toast launch="action=open;id={escapedId}" scenario="reminder">
              <visual>
                <binding template="ToastGeneric">
                  <text>{escapedTitle}</text>
                  <text>{escapedBody}</text>
                </binding>
              </visual>
              <actions>
                <action content="完成" arguments="action=done;id={escapedId}" activationType="foreground" />
                <action content="10分钟后" arguments="action=snooze;id={escapedId}" activationType="foreground" />
              </actions>
            </toast>
            """;
    }

    private static string ToToastTag(string id) => id.Length > 16 ? id[^16..] : id;

    private static string ToOccurrenceToastTag(string occurrenceId)
    {
        byte[] hash = SHA256.HashData(Encoding.UTF8.GetBytes(occurrenceId));
        return Convert.ToHexString(hash.AsSpan(0, 8)); // 16 ASCII hex chars, unique per occurrence
    }

    private static string DescribeSetting(NotificationSetting setting) => setting switch
    {
        NotificationSetting.Enabled => "正常启用",
        NotificationSetting.DisabledForApplication => "Windows 通知设置中已关闭本应用通知",
        NotificationSetting.DisabledForUser => "Windows 系统通知总开关已关闭",
        NotificationSetting.DisabledByGroupPolicy => "已被组策略禁用",
        NotificationSetting.DisabledByManifest => "清单配置禁用",
        _ => setting.ToString()
    };

    private async Task LogEventAsync(
        string category,
        string action,
        string summary,
        string? reminderId = null,
        string? details = null)
    {
        try
        {
            SpikeEventRecord rec = await _database.InsertSpikeEventAsync(
                category: category,
                action: action,
                summary: summary,
                reminderId: reminderId,
                details: details).ConfigureAwait(false);
            _diagnostics.AddSpikeEvent(rec);
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed to persist notification spike event.");
        }
    }

    private static Dictionary<string, string> ParseArguments(string rawArgument)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        if (!string.IsNullOrWhiteSpace(rawArgument))
        {
            foreach (string segment in rawArgument.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
            {
                int idx = segment.IndexOf('=');
                if (idx > 0)
                {
                    string k = Uri.UnescapeDataString(segment[..idx]);
                    string v = Uri.UnescapeDataString(segment[(idx + 1)..]);
                    result.TryAdd(k, v);
                }
            }
        }

        return result;
    }

    private void ScheduleAlarmRingTimeout(string occurrenceId, string silentFollowUpXml, TimeSpan duration)
    {
        if (_disposed)
        {
            return;
        }

        var cts = new CancellationTokenSource();
        CancelAlarmRingTimer(occurrenceId);
        if (!_alarmRingTimers.TryAdd(occurrenceId, cts))
        {
            cts.Dispose();
            return;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(duration, cts.Token).ConfigureAwait(false);
                if (_disposed || cts.IsCancellationRequested || _notifier is null || !IsRegistered)
                {
                    return;
                }

                // Replace the looping alarm banner with a silent Action Center entry so ringing stops
                // cleanly after AlarmRingDurationSeconds while preserving the actionable reminder card.
                var xmlDoc = new XmlDocument();
                xmlDoc.LoadXml(silentFollowUpXml);
                var silentToast = new ToastNotification(xmlDoc)
                {
                    Tag = ToOccurrenceToastTag(occurrenceId),
                    Group = OccurrenceGroup,
                    SuppressPopup = true
                };
                silentToast.Activated += OnToastObjectActivated;
                silentToast.Failed += OnToastFailed;
                _notifier.Show(silentToast);

                await LogEventAsync(
                    category: "notification",
                    action: "alarm_ring_timeout_silenced",
                    summary: $"强提醒响铃已达 {(int)duration.TotalSeconds} 秒上限，已自动静音并保留操作中心卡片",
                    reminderId: occurrenceId).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // User interacted with or dismissed the alarm before timeout.
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Failed to silence looping alarm toast for {OccurrenceId}.", occurrenceId);
            }
            finally
            {
                if (_alarmRingTimers.TryGetValue(occurrenceId, out CancellationTokenSource? current) &&
                    ReferenceEquals(current, cts))
                {
                    _alarmRingTimers.TryRemove(occurrenceId, out _);
                }

                cts.Dispose();
            }
        });
    }

    private void CancelAlarmRingTimer(string occurrenceId)
    {
        if (string.IsNullOrWhiteSpace(occurrenceId))
        {
            return;
        }

        if (_alarmRingTimers.TryRemove(occurrenceId, out CancellationTokenSource? cts))
        {
            try
            {
                cts.Cancel();
            }
            catch
            {
                // Already disposed/canceled.
            }
        }
    }

    public void Dispose()
    {
        _disposed = true;
        foreach (string key in _alarmRingTimers.Keys.ToList())
        {
            CancelAlarmRingTimer(key);
        }

        _scheduler.ReminderDue -= OnReminderDue;
        _comActivator.Dispose();
    }
}
