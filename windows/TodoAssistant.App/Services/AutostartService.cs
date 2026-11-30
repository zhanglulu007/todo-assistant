using Microsoft.Win32;

namespace TodoAssistant.App.Services;

public sealed class AutostartService
{
    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "TodoAssistant";

    public bool IsEnabled()
    {
        try
        {
            using RegistryKey? key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
            string? value = key?.GetValue(ValueName) as string;
            return !string.IsNullOrWhiteSpace(value);
        }
        catch
        {
            return false;
        }
    }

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
        }
        else
        {
            key.DeleteValue(ValueName, throwOnMissingValue: false);
        }
    }

    /// <summary>
    /// Ensures an enabled autostart entry always tracks the current executable path
    /// (for example when upgrading from a Debug build or relocating the installed release folder).
    /// </summary>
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
