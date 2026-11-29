using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;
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
    public int DefaultNagIntervalMinutes { get; set; } = 10;
    public int DefaultNagMaxCount { get; set; } = 6;
    public string DefaultCalendarMode { get; set; } = "display";
    public bool QuickAddHotkeyEnabled { get; set; } = true;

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

    public QuietHoursPolicy GetQuietHoursPolicy() => new(
        Enabled: QuietHoursEnabled,
        StartMinutes: Math.Clamp(QuietHoursStartMinutes, 0, 1439),
        EndMinutes: Math.Clamp(QuietHoursEndMinutes, 0, 1439),
        AllowAlarmBypass: QuietHoursAllowAlarmBypass);

    public MissedSummaryPolicy GetMissedSummaryPolicy() => new(
        Enabled: MissedSummaryEnabled,
        SummaryTimeMinutes: Math.Clamp(MissedSummaryTimeMinutes, 0, 1439));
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

    public AppSettings LoadOrCreate()
    {
        lock (_sync)
        {
            AppSettings? settings = null;
            bool needsSave = false;

            if (File.Exists(SettingsFilePath))
            {
                try
                {
                    string json = File.ReadAllText(SettingsFilePath);
                    settings = JsonSerializer.Deserialize(json, SettingsJsonContext.Default.AppSettings);
                }
                catch (Exception)
                {
                    // Corrupt settings file: regenerate with fresh defaults.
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
                settings.DeviceId = _uuidGenerator.NextString();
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

        File.WriteAllText(tempPath, json);
        File.Move(tempPath, SettingsFilePath, overwrite: true);
    }
}
