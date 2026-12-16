using Microsoft.Win32;

namespace TodoAssistant.App.Services;

public enum AutostartState
{
    Disabled,
    Enabled,
    DisabledBySystem
}

/// <summary>
/// S-36: Manages HKCU Run autostart AND detects when Windows Task Manager / Settings
/// has disabled the startup entry via Explorer\StartupApproved\Run.
/// </summary>
public sealed class AutostartService
{
    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string StartupApprovedRunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run";
    private const string ValueName = "TodoAssistant";

    public AutostartState GetState()
    {
        try
        {
            using RegistryKey? runKey = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
            string? value = runKey?.GetValue(ValueName) as string;
            if (string.IsNullOrWhiteSpace(value))
            {
                return AutostartState.Disabled;
            }

            // S-36: Check Explorer\StartupApproved\Run binary flag.
            // Leading byte 0x02 or 0x06 indicates Enabled; odd bytes (e.g. 0x03, 0x07) indicate Disabled by user in Task Manager / Settings.
            using RegistryKey? approvedKey = Registry.CurrentUser.OpenSubKey(StartupApprovedRunKeyPath, writable: false);
            if (approvedKey?.GetValue(ValueName) is byte[] bytes && bytes.Length > 0)
            {
                byte statusByte = bytes[0];
                if (statusByte != 0x02 && statusByte != 0x06)
                {
                    return AutostartState.DisabledBySystem;
                }
            }

            return AutostartState.Enabled;
        }
        catch
        {
            return AutostartState.Disabled;
        }
    }

    public bool IsEnabled() => GetState() == AutostartState.Enabled;

    public bool IsDisabledBySystem() => GetState() == AutostartState.DisabledBySystem;

    public string? GetCurrentCommand()
    {
        try
        {
            using RegistryKey? key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
            return key?.GetValue(ValueName) as string;
        }
        catch
        {
            return null;
        }
    }

    public void SetEnabled(bool enabled)
    {
        using RegistryKey key = Registry.CurrentUser.CreateSubKey(RunKeyPath, writable: true);
        if (enabled)
        {
            key.SetValue(ValueName, BuildLaunchCommand(), RegistryValueKind.String);
            // P2-14: Clear any Task Manager StartupApproved disable entry so re-enabling actually takes effect.
            try
            {
                using RegistryKey? approved = Registry.CurrentUser.OpenSubKey(StartupApprovedRunKeyPath, writable: true);
                approved?.DeleteValue(ValueName, throwOnMissingValue: false);
            }
            catch
            {
                // Best effort if Explorer StartupApproved key is locked.
            }
        }
        else
        {
            key.DeleteValue(ValueName, throwOnMissingValue: false);
        }
    }

    public bool RefreshPathIfEnabled()
    {
        try
        {
            string? current = GetCurrentCommand();
            if (string.IsNullOrWhiteSpace(current))
            {
                return false;
            }

            string desired = BuildLaunchCommand();
            if (string.Equals(current, desired, StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }

            using RegistryKey key = Registry.CurrentUser.CreateSubKey(RunKeyPath, writable: true);
            key.SetValue(ValueName, desired, RegistryValueKind.String);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static string BuildLaunchCommand()
    {
        string exePath = Environment.ProcessPath
            ?? Path.Combine(AppContext.BaseDirectory, "TodoAssistant.App.exe");
        return $"\"{exePath}\" --background";
    }
}
