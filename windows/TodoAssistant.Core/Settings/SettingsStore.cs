using System.Text.Json;
using System.Text.Json.Serialization;
using TodoAssistant.Core.Identity;
using TodoAssistant.Core.Models;
using TodoAssistant.Core.Protocol;

namespace TodoAssistant.Core.Settings;

public sealed class AppSettings
{
    public string DeviceId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = Environment.MachineName;
    public int SyncPort { get; set; } = ProtocolConstants.DefaultHttpPort;
    public int UdpDiscoveryPort { get; set; } = ProtocolConstants.DefaultUdpDiscoveryPort;
    public bool StartWithWindows { get; set; }

    // M1 user reminder & hotkey preferences
    public string DefaultAckMode { get; set; } = "notify";
    public int DefaultNagIntervalMinutes { get; set; } = 10;
    public int DefaultNagMaxCount { get; set; } = 6;
    public string DefaultCalendarMode { get; set; } = "display";
    public bool QuickAddHotkeyEnabled { get; set; } = true;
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
}

public sealed class SettingsStore
{
    private readonly Lock _sync = new();
    private readonly UuidV7Generator _uuidGenerator;

    public string SettingsFilePath { get; }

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
