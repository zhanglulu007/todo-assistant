using System.Globalization;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Protocol;
using TodoAssistant.Core.Recurrence;

namespace TodoAssistant.Core.Settings;

public sealed class AppSettings
{
    public string DeviceId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = Environment.MachineName;
    public int SyncPort { get; set; } = ProtocolConstants.DefaultHttpPort;
    public int UdpDiscoveryPort { get; set; } = ProtocolConstants.DefaultUdpDiscoveryPort;
    public bool StartWithWindows { get; set; }
    public string ThemeMode { get; set; } = "system";

    // M1 user reminder & hotkey preferences
    public string DefaultAckMode { get; set; } = "notify";
    public string TimerDefaultAckMode { get; set; } = "confirm";
    public string QuickAddDefaultPreset { get; set; } = "1h";
    public string DefaultLeadRemindersJson { get; set; } = "[4320,1440,120]";
    public int DefaultNagIntervalMinutes { get; set; } = 10;
    public int DefaultNagMaxCount { get; set; } = 6;
    public string DefaultCalendarMode { get; set; } = "display";
    public bool QuickAddHotkeyEnabled { get; set; } = true;
    public string QuickAddHotkey { get; set; } = "Alt+Shift+Space";

    // M3 Desktop window behavior, persistence & feature flags (I-13, I-14, F-30)
    public string CloseWindowBehavior { get; set; } = "tray"; // "tray" | "exit"
    public bool HasShownCloseToTrayTip { get; set; }
    public int? WindowX { get; set; }
    public int? WindowY { get; set; }
    public int? WindowWidth { get; set; }
    public int? WindowHeight { get; set; }
    public bool WindowMaximized { get; set; }
    public string LastPageTag { get; set; } = "today";
    public bool ExperimentalDetailPane { get; set; } = true;
    public bool ExperimentalPlanPage { get; set; } = true;
    public bool ExperimentalTrayPanel { get; set; } = true;

    // M4 Plan sort, quiet extra windows, alarm sound, privacy, onboarding, backup, floating timer, update check
    public string PlanSortOrder { get; set; } = "next_reminder"; // "next_reminder" | "created" | "title" | "type"
    public string QuietHoursExtraWindowsJson { get; set; } = "[]";
    public string AlarmLoopSound { get; set; } = "Alarm"; // "Alarm".."Alarm10", "Default"
    public int AlarmRingDurationSeconds { get; set; } = 30;
    public bool PrivacyHideToastTitle { get; set; }
    public bool CheckUpdatesEnabled { get; set; } = true;
    public long LastUpdateCheckAtMs { get; set; }
    public bool HasCompletedOnboarding { get; set; }
    public string? LastDailyBackupDateIso { get; set; }
    public int? FloatingTimerX { get; set; }
    public int? FloatingTimerY { get; set; }

    // M5 (F-16) Read-only localhost ICS calendar subscription
    public bool CalendarSubscriptionEnabled { get; set; }
    public string CalendarSubscriptionToken { get; set; } = string.Empty;

    public static string GenerateCalendarSubscriptionToken() =>
        Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();

    // M3 Quiet Hours (DND) & Daily Missed Summary Digest preferences
    public bool QuietHoursEnabled { get; set; }
    public int QuietHoursStartMinutes { get; set; } = 1380;
    public int QuietHoursEndMinutes { get; set; } = 420;
    public bool QuietHoursAllowAlarmBypass { get; set; } = true;
    public bool MissedSummaryEnabled { get; set; } = true;
    public int MissedSummaryTimeMinutes { get; set; } = 510;
    public string? LastDigestDateIso { get; set; }

    // M4 AI Natural Language & Voice preferences (non-secret; API keys stored encrypted separately)
    public string LlmBaseUrl { get; set; } = "https://api.deepseek.com";
    public string LlmModel { get; set; } = "deepseek-flash";
    public string AsrProvider { get; set; } = "deepseek";
    public string AsrBaseUrl { get; set; } = string.Empty;
    public string AsrModel { get; set; } = string.Empty;
    public bool PreferOfflineAiParser { get; set; }

    public QuietHoursPolicy GetQuietHoursPolicy()
    {
        IReadOnlyList<QuietHoursWindow> extra = GetQuietHoursExtraWindows();
        return new QuietHoursPolicy(
            Enabled: QuietHoursEnabled,
            StartMinutes: Math.Clamp(QuietHoursStartMinutes, 0, 1439),
            EndMinutes: Math.Clamp(QuietHoursEndMinutes, 0, 1439),
            AllowAlarmBypass: QuietHoursAllowAlarmBypass,
            ExtraWindows: extra.Count > 0 ? extra : null);
    }

    public IReadOnlyList<QuietHoursWindow> GetQuietHoursExtraWindows()
    {
        if (string.IsNullOrWhiteSpace(QuietHoursExtraWindowsJson))
        {
            return [];
        }

        try
        {
            List<QuietHoursWindow>? list = JsonSerializer.Deserialize(
                QuietHoursExtraWindowsJson,
                DomainJsonContext.Default.ListQuietHoursWindow);
            if (list is null || list.Count == 0)
            {
                return [];
            }

            return list
                .Select(w => new QuietHoursWindow(Math.Clamp(w.StartMinutes, 0, 1439), Math.Clamp(w.EndMinutes, 0, 1439)))
                .Where(w => w.IsValid)
                .ToArray();
        }
        catch (JsonException)
        {
            return [];
        }
    }

    public void SetQuietHoursExtraWindows(IEnumerable<QuietHoursWindow> windows)
    {
        var normalized = windows
            .Select(w => new QuietHoursWindow(Math.Clamp(w.StartMinutes, 0, 1439), Math.Clamp(w.EndMinutes, 0, 1439)))
            .Where(w => w.IsValid)
            .ToList();
        QuietHoursExtraWindowsJson = JsonSerializer.Serialize(normalized, DomainJsonContext.Default.ListQuietHoursWindow);
    }

    public MissedSummaryPolicy GetMissedSummaryPolicy() => new(
        Enabled: MissedSummaryEnabled,
        SummaryTimeMinutes: Math.Clamp(MissedSummaryTimeMinutes, 0, 1439));

    public IReadOnlyList<int> GetDefaultLeadReminders()
    {
        if (string.IsNullOrWhiteSpace(DefaultLeadRemindersJson))
        {
            return [4320, 1440, 120];
        }

        try
        {
            List<int>? list = JsonSerializer.Deserialize(DefaultLeadRemindersJson, DomainJsonContext.Default.ListInt32);
            if (list is null)
            {
                return [4320, 1440, 120];
            }

            return list.Where(m => m > 0).Distinct().OrderDescending().ToArray();
        }
        catch (JsonException)
        {
            return [4320, 1440, 120];
        }
    }

    public void SetDefaultLeadReminders(IEnumerable<int> minutes)
    {
        var normalized = minutes.Where(m => m > 0).Distinct().OrderDescending().ToList();
        DefaultLeadRemindersJson = JsonSerializer.Serialize(normalized, DomainJsonContext.Default.ListInt32);
    }
}

[JsonSourceGenerationOptions(
    PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase,
    WriteIndented = true)]
[JsonSerializable(typeof(AppSettings))]
internal sealed partial class SettingsJsonContext : JsonSerializerContext
{
}

public static class AppPaths
{
    public static string DefaultDataDirectory =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "TodoAssistant");

    public static string GetSettingsPath(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "settings.json");

    public static string GetDatabasePath(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "todoassistant.db");

    public static string GetAiSecretsPath(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "ai_secrets.json");

    public static string GetLogsDirectory(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "logs");

    public static string GetBackupsDirectory(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "backups");

    public static string GetAiTurnsPath(string? dataDirectory = null) =>
        Path.Combine(dataDirectory ?? DefaultDataDirectory, "ai_turns.json");
}

public sealed class SettingsStore
{
    private readonly Lock _sync = new();
    private readonly UuidV7Generator _uuidGenerator;

    public string SettingsFilePath { get; }

    public event EventHandler<AppSettings>? SettingsSaved;

    public SettingsStore(string? dataDirectory = null, UuidV7Generator? uuidGenerator = null)
    {
        SettingsFilePath = AppPaths.GetSettingsPath(dataDirectory);
        _uuidGenerator = uuidGenerator ?? UuidV7Generator.Shared;
    }

    private static readonly int[] IoRetryDelaysMs = [50, 150, 300];
    private static readonly Regex DeviceIdExtractRegex = new(
        "\"deviceId\"\\s*:\\s*\"([0-9a-fA-F\\-]{36})\"",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    public string? LastCorruptBackupPath { get; private set; }

    public AppSettings LoadOrCreate()
    {
        lock (_sync)
        {
            AppSettings? settings = null;
            bool needsSave = false;
            string? preservedDeviceId = null;

            if (File.Exists(SettingsFilePath))
            {
                string rawJson = ReadSettingsWithRetry(SettingsFilePath);
                try
                {
                    settings = JsonSerializer.Deserialize(rawJson, SettingsJsonContext.Default.AppSettings);
                    if (settings is null)
                    {
                        throw new JsonException("Deserialized settings.json was null.");
                    }
                }
                catch (JsonException)
                {
                    // S-19: Corrupt JSON — back up original file and preserve DeviceId so paired devices stay intact.
                    preservedDeviceId = TryExtractDeviceId(rawJson);
                    LastCorruptBackupPath = BackupCorruptFile(SettingsFilePath);
                    settings = null;
                    needsSave = true;
                }
            }
            else
            {
                needsSave = true;
            }

            settings ??= new AppSettings();

            if (string.IsNullOrWhiteSpace(settings.DeviceId) || !Guid.TryParse(settings.DeviceId, out _))
            {
                settings.DeviceId = preservedDeviceId ?? _uuidGenerator.NextString();
                needsSave = true;
            }

            if (string.IsNullOrWhiteSpace(settings.DeviceName))
            {
                settings.DeviceName = Environment.MachineName;
                needsSave = true;
            }

            if (settings.SyncPort is <= 0 or > 65535)
            {
                settings.SyncPort = ProtocolConstants.DefaultHttpPort;
                needsSave = true;
            }

            if (settings.UdpDiscoveryPort is <= 0 or > 65535)
            {
                settings.UdpDiscoveryPort = ProtocolConstants.DefaultUdpDiscoveryPort;
                needsSave = true;
            }

            string normalizedThemeMode = (settings.ThemeMode?.Trim().ToLowerInvariant()) switch
            {
                "light" => "light",
                "dark" => "dark",
                _ => "system"
            };
            if (!string.Equals(settings.ThemeMode, normalizedThemeMode, StringComparison.Ordinal))
            {
                settings.ThemeMode = normalizedThemeMode;
                needsSave = true;
            }

            if (!EnumWireExtensions.TryParseAckMode(settings.DefaultAckMode, out AckMode parsedAck))
            {
                settings.DefaultAckMode = AckMode.Notify.ToWireString();
                needsSave = true;
            }
            else
            {
                settings.DefaultAckMode = parsedAck.ToWireString();
            }

            if (!EnumWireExtensions.TryParseAckMode(settings.TimerDefaultAckMode, out AckMode parsedTimerAck))
            {
                settings.TimerDefaultAckMode = AckMode.Confirm.ToWireString();
                needsSave = true;
            }
            else
            {
                settings.TimerDefaultAckMode = parsedTimerAck.ToWireString();
            }

            string normalizedQuickPreset = (settings.QuickAddDefaultPreset?.Trim().ToLowerInvariant()) switch
            {
                "1h" => "1h",
                "tonight" => "tonight",
                "tomorrow" => "tomorrow",
                "weekend" => "weekend",
                "inbox" => "inbox",
                _ => "1h"
            };
            if (!string.Equals(settings.QuickAddDefaultPreset, normalizedQuickPreset, StringComparison.Ordinal))
            {
                settings.QuickAddDefaultPreset = normalizedQuickPreset;
                needsSave = true;
            }

            string normalizedCloseBehavior = (settings.CloseWindowBehavior?.Trim().ToLowerInvariant()) switch
            {
                "exit" => "exit",
                _ => "tray"
            };
            if (!string.Equals(settings.CloseWindowBehavior, normalizedCloseBehavior, StringComparison.Ordinal))
            {
                settings.CloseWindowBehavior = normalizedCloseBehavior;
                needsSave = true;
            }

            string normalizedHotkey = string.IsNullOrWhiteSpace(settings.QuickAddHotkey)
                ? "Alt+Shift+Space"
                : settings.QuickAddHotkey.Trim();
            if (!string.Equals(settings.QuickAddHotkey, normalizedHotkey, StringComparison.Ordinal))
            {
                settings.QuickAddHotkey = normalizedHotkey;
                needsSave = true;
            }

            string normalizedLastPage = (settings.LastPageTag?.Trim().ToLowerInvariant()) switch
            {
                "today" => "today",
                "plan" or "all" => "plan",
                "timer" => "timer",
                "ai" => "ai",
                "settings" => "settings",
                _ => "today"
            };
            if (!string.Equals(settings.LastPageTag, normalizedLastPage, StringComparison.Ordinal))
            {
                settings.LastPageTag = normalizedLastPage;
                needsSave = true;
            }

            if (settings.DefaultNagIntervalMinutes is < 1 or > 240)
            {
                settings.DefaultNagIntervalMinutes = 10;
                needsSave = true;
            }

            if (settings.DefaultNagMaxCount is < 0 or > 100)
            {
                settings.DefaultNagMaxCount = 6;
                needsSave = true;
            }

            if (!EnumWireExtensions.TryParseCalendarMode(settings.DefaultCalendarMode, out CalendarMode parsedCal))
            {
                settings.DefaultCalendarMode = CalendarMode.Display.ToWireString();
                needsSave = true;
            }
            else
            {
                settings.DefaultCalendarMode = parsedCal.ToWireString();
            }

            int clampedQuietStart = Math.Clamp(settings.QuietHoursStartMinutes, 0, 1439);
            if (settings.QuietHoursStartMinutes != clampedQuietStart)
            {
                settings.QuietHoursStartMinutes = clampedQuietStart;
                needsSave = true;
            }

            int clampedQuietEnd = Math.Clamp(settings.QuietHoursEndMinutes, 0, 1439);
            if (settings.QuietHoursEndMinutes != clampedQuietEnd)
            {
                settings.QuietHoursEndMinutes = clampedQuietEnd;
                needsSave = true;
            }

            int clampedSummaryTime = Math.Clamp(settings.MissedSummaryTimeMinutes, 0, 1439);
            if (settings.MissedSummaryTimeMinutes != clampedSummaryTime)
            {
                settings.MissedSummaryTimeMinutes = clampedSummaryTime;
                needsSave = true;
            }

            if (settings.LastDigestDateIso is not null)
            {
                string trimmedDigestDate = settings.LastDigestDateIso.Trim();
                if (string.IsNullOrEmpty(trimmedDigestDate) ||
                    !DateOnly.TryParseExact(
                        trimmedDigestDate,
                        "yyyy-MM-dd",
                        CultureInfo.InvariantCulture,
                        DateTimeStyles.None,
                        out _))
                {
                    settings.LastDigestDateIso = null;
                    needsSave = true;
                }
                else if (!string.Equals(settings.LastDigestDateIso, trimmedDigestDate, StringComparison.Ordinal))
                {
                    settings.LastDigestDateIso = trimmedDigestDate;
                    needsSave = true;
                }
            }

            string normalizedLlmBase = string.IsNullOrWhiteSpace(settings.LlmBaseUrl)
                ? "https://api.deepseek.com"
                : settings.LlmBaseUrl.Trim();
            if (!string.Equals(settings.LlmBaseUrl, normalizedLlmBase, StringComparison.Ordinal))
            {
                settings.LlmBaseUrl = normalizedLlmBase;
                needsSave = true;
            }

            string normalizedLlmModel = string.IsNullOrWhiteSpace(settings.LlmModel)
                ? "deepseek-flash"
                : settings.LlmModel.Trim();
            if (!string.Equals(settings.LlmModel, normalizedLlmModel, StringComparison.Ordinal))
            {
                settings.LlmModel = normalizedLlmModel;
                needsSave = true;
            }

            string normalizedAsrProvider = (settings.AsrProvider?.Trim().ToLowerInvariant()) switch
            {
                "deepseek" => "deepseek",
                "openai_compatible" => "openai_compatible",
                "none" or "system" or "disabled" => "none",
                _ => "deepseek"
            };
            if (!string.Equals(settings.AsrProvider, normalizedAsrProvider, StringComparison.Ordinal))
            {
                settings.AsrProvider = normalizedAsrProvider;
                needsSave = true;
            }

            string normalizedAsrBase = settings.AsrBaseUrl?.Trim() ?? string.Empty;
            if (!string.Equals(settings.AsrBaseUrl, normalizedAsrBase, StringComparison.Ordinal))
            {
                settings.AsrBaseUrl = normalizedAsrBase;
                needsSave = true;
            }

            string normalizedAsrModel = settings.AsrModel?.Trim() ?? string.Empty;
            if (!string.Equals(settings.AsrModel, normalizedAsrModel, StringComparison.Ordinal))
            {
                settings.AsrModel = normalizedAsrModel;
                needsSave = true;
            }

            string normalizedSort = PlanSortOrderExtensions.ParsePlanSortOrder(settings.PlanSortOrder).ToWireString();
            if (!string.Equals(settings.PlanSortOrder, normalizedSort, StringComparison.Ordinal))
            {
                settings.PlanSortOrder = normalizedSort;
                needsSave = true;
            }

            string normalizedAlarmSound = NormalizeAlarmLoopSound(settings.AlarmLoopSound);
            if (!string.Equals(settings.AlarmLoopSound, normalizedAlarmSound, StringComparison.Ordinal))
            {
                settings.AlarmLoopSound = normalizedAlarmSound;
                needsSave = true;
            }

            int clampedRingSeconds = Math.Clamp(settings.AlarmRingDurationSeconds, 5, 180);
            if (settings.AlarmRingDurationSeconds != clampedRingSeconds)
            {
                settings.AlarmRingDurationSeconds = clampedRingSeconds;
                needsSave = true;
            }

            if (string.IsNullOrWhiteSpace(settings.QuietHoursExtraWindowsJson))
            {
                settings.QuietHoursExtraWindowsJson = "[]";
                needsSave = true;
            }

            if (needsSave)
            {
                SaveUnsafe(settings);
            }

            return settings;
        }
    }

    public void Save(AppSettings settings)
    {
        ArgumentNullException.ThrowIfNull(settings);

        lock (_sync)
        {
            SaveUnsafe(settings);
        }

        SettingsSaved?.Invoke(this, settings);
    }

    private void SaveUnsafe(AppSettings settings)
    {
        string? directory = Path.GetDirectoryName(SettingsFilePath);
        if (!string.IsNullOrEmpty(directory))
        {
            Directory.CreateDirectory(directory);
        }

        string json = JsonSerializer.Serialize(settings, SettingsJsonContext.Default.AppSettings);
        string tempPath = $"{SettingsFilePath}.{Guid.NewGuid():N}.tmp";

        try
        {
            File.WriteAllText(tempPath, json);
            for (int attempt = 0; ; attempt++)
            {
                try
                {
                    File.Move(tempPath, SettingsFilePath, overwrite: true);
                    break;
                }
                catch (IOException) when (attempt < IoRetryDelaysMs.Length)
                {
                    Thread.Sleep(IoRetryDelaysMs[attempt]);
                }
            }
        }
        catch
        {
            try
            {
                if (File.Exists(tempPath))
                {
                    File.Delete(tempPath);
                }
            }
            catch
            {
                // Best-effort cleanup of temp file.
            }

            throw;
        }
    }

    private static string ReadSettingsWithRetry(string path)
    {
        for (int attempt = 0; ; attempt++)
        {
            try
            {
                return File.ReadAllText(path);
            }
            catch (IOException) when (attempt < IoRetryDelaysMs.Length)
            {
                Thread.Sleep(IoRetryDelaysMs[attempt]);
            }
        }
    }

    private static string? TryExtractDeviceId(string rawJson)
    {
        if (string.IsNullOrEmpty(rawJson))
        {
            return null;
        }

        Match match = DeviceIdExtractRegex.Match(rawJson);
        if (match.Success && Guid.TryParse(match.Groups[1].Value, out _))
        {
            return match.Groups[1].Value;
        }

        return null;
    }

    private static string NormalizeAlarmLoopSound(string? raw) => (raw?.Trim()) switch
    {
        "Default" => "Default",
        "Alarm" => "Alarm",
        "Alarm2" => "Alarm2",
        "Alarm3" => "Alarm3",
        "Alarm4" => "Alarm4",
        "Alarm5" => "Alarm5",
        "Alarm6" => "Alarm6",
        "Alarm7" => "Alarm7",
        "Alarm8" => "Alarm8",
        "Alarm9" => "Alarm9",
        "Alarm10" => "Alarm10",
        _ => "Alarm"
    };

    private static string? BackupCorruptFile(string path)
    {
        try
        {
            string stamp = DateTimeOffset.UtcNow.ToString("yyyyMMddHHmmss", CultureInfo.InvariantCulture);
            string backupPath = $"{path}.corrupt.{stamp}.bak";
            File.Copy(path, backupPath, overwrite: true);
            return backupPath;
        }
        catch
        {
            return null;
        }
    }
}
