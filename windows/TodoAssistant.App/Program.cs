using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using TodoAssistant.App.Services;
using TodoAssistant.Core.Settings;

namespace TodoAssistant.App;

public static class Program
{
    private const string DefaultSingleInstanceKey = "TodoAssistant.MainInstance";
    private const string DefaultWakeEventName = @"Local\TodoAssistant.WakeMainWindow.v1";
    private const uint AsfwAny = 0xFFFFFFFF;

    private static EventWaitHandle? s_wakeEvent;
    private static CancellationTokenSource? s_wakeCts;

    internal static bool StartInBackground { get; private set; }
    internal static bool StartedFromToast { get; private set; }
    internal static bool DisableTray { get; private set; }
    internal static string? DataDirectory { get; private set; }
    internal static string? InitialAction { get; private set; }
    internal static bool IsIsolatedDataDir => !string.IsNullOrWhiteSpace(DataDirectory);
    internal static string EffectiveDataDirectory => DataDirectory ?? AppPaths.DefaultDataDirectory;
    internal static string PendingActionFilePath => Path.Combine(EffectiveDataDirectory, ".pending-action");
    internal static string SingleInstanceKey { get; private set; } = DefaultSingleInstanceKey;
    internal static string WakeEventName { get; private set; } = DefaultWakeEventName;
    internal static AppActivationArguments? InitialActivationArgs { get; private set; }
    internal static string[] CommandLineArgs { get; private set; } = [];

    [STAThread]
    private static int Main(string[] args)
    {
        CommandLineArgs = args;
        DataDirectory = ParseDataDirectory(args);
        if (IsIsolatedDataDir)
        {
            string fullPath = Path.GetFullPath(DataDirectory!);
            Directory.CreateDirectory(fullPath);
            DataDirectory = fullPath;

            string hash = ComputeInstanceHash(fullPath);
            SingleInstanceKey = $"{DefaultSingleInstanceKey}.{hash}";
            WakeEventName = $@"{DefaultWakeEventName}.{hash}";
        }

        // Must be set before WinUI / taskbar / notification registration so Windows uses our short explicit AUMID.
        if (!IsIsolatedDataDir)
        {
            ToastComActivator.SetProcessAppUserModelId();
        }

        StartInBackground = args.Any(a =>
            string.Equals(a, "--background", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(a, "/background", StringComparison.OrdinalIgnoreCase));
        StartedFromToast = args.Any(a =>
            string.Equals(a, ToastComActivator.ToastActivatedArg, StringComparison.OrdinalIgnoreCase));
        DisableTray = args.Any(a =>
            string.Equals(a, "--no-tray", StringComparison.OrdinalIgnoreCase));
        InitialAction = ParseActionArgument(args);

        WinRT.ComWrappersSupport.InitializeComWrappers();

        AppActivationArguments activatedArgs = AppInstance.GetCurrent().GetActivatedEventArgs();
        InitialActivationArgs = activatedArgs;

        AppInstance mainInstance = AppInstance.FindOrRegisterForKey(SingleInstanceKey);
        if (!mainInstance.IsCurrent)
        {
            // When launched via COM toast activation or --background while primary instance already exists,
            // avoid forcing the existing window open.
            if (StartedFromToast || (StartInBackground && string.IsNullOrWhiteSpace(InitialAction)))
            {
                return 0;
            }

            // Grant foreground rights and signal the named Win32 wake event (reliable even under EnableLUA=0 / elevated).
            try
            {
                if (!string.IsNullOrWhiteSpace(InitialAction))
                {
                    Directory.CreateDirectory(EffectiveDataDirectory);
                    File.WriteAllText(PendingActionFilePath, InitialAction);
                }

                AllowSetForegroundWindow(AsfwAny);
                if (EventWaitHandle.TryOpenExisting(WakeEventName, out EventWaitHandle? wake))
                {
                    using (wake)
                    {
                        wake.Set();
                    }
                }
            }
            catch
            {
                // Fall through to AppLifecycle redirection.
            }

            // Also redirect via Windows App SDK AppInstance on a non-STA thread as a secondary channel.
            try
            {
                Task.Run(async () => await mainInstance.RedirectActivationToAsync(activatedArgs).AsTask())
                    .Wait(TimeSpan.FromSeconds(2));
            }
            catch
            {
                // Best effort if the primary instance is shutting down.
            }

            return 0;
        }

        StartWakeListener();
        mainInstance.Activated += OnMainInstanceActivated;

        try
        {
            Application.Start(p =>
            {
                var context = new DispatcherQueueSynchronizationContext(DispatcherQueue.GetForCurrentThread());
                SynchronizationContext.SetSynchronizationContext(context);
                _ = new App();
            });
        }
        finally
        {
            StopWakeListener();
        }

        return 0;
    }

    private static void StartWakeListener()
    {
        try
        {
            s_wakeEvent = new EventWaitHandle(initialState: false, EventResetMode.AutoReset, WakeEventName);
            s_wakeCts = new CancellationTokenSource();
            CancellationToken token = s_wakeCts.Token;

            var thread = new Thread(() =>
            {
                WaitHandle[] handles = [s_wakeEvent, token.WaitHandle];
                while (!token.IsCancellationRequested)
                {
                    try
                    {
                        int signaled = WaitHandle.WaitAny(handles);
                        if (signaled == 0 && !token.IsCancellationRequested)
                        {
                            App.HandleExternalWakeSignal();
                        }
                        else
                        {
                            break;
                        }
                    }
                    catch
                    {
                        break;
                    }
                }
            })
            {
                IsBackground = true,
                Name = "TodoAssistant.WakeListener"
            };
            thread.Start();
        }
        catch
        {
            // Non-fatal fallback if named event cannot be created.
        }
    }

    private static void StopWakeListener()
    {
        try
        {
            s_wakeCts?.Cancel();
            s_wakeEvent?.Dispose();
            s_wakeCts?.Dispose();
        }
        catch
        {
            // Ignore shutdown cleanup errors.
        }
        finally
        {
            s_wakeEvent = null;
            s_wakeCts = null;
        }
    }

    private static void OnMainInstanceActivated(object? sender, AppActivationArguments e)
    {
        App.HandleRedirectedActivation(e);
    }

    internal static string? ConsumePendingExternalAction()
    {
        try
        {
            if (File.Exists(PendingActionFilePath))
            {
                string content = File.ReadAllText(PendingActionFilePath).Trim();
                File.Delete(PendingActionFilePath);
                if (!string.IsNullOrWhiteSpace(content))
                {
                    return content;
                }
            }
        }
        catch
        {
            // Ignore race if file already consumed.
        }

        return null;
    }

    private static string? ParseActionArgument(string[] args)
    {
        for (int i = 0; i < args.Length; i++)
        {
            string arg = args[i];
            if (string.Equals(arg, "--action", StringComparison.OrdinalIgnoreCase))
            {
                if (i + 1 < args.Length && !string.IsNullOrWhiteSpace(args[i + 1]))
                {
                    return args[i + 1].Trim().Trim('"');
                }
            }
            else if (arg.StartsWith("--action=", StringComparison.OrdinalIgnoreCase))
            {
                string value = arg["--action=".Length..].Trim().Trim('"');
                if (!string.IsNullOrWhiteSpace(value))
                {
                    return value;
                }
            }
        }

        return null;
    }

    private static string? ParseDataDirectory(string[] args)
    {
        for (int i = 0; i < args.Length; i++)
        {
            string arg = args[i];
            if (string.Equals(arg, "--data-dir", StringComparison.OrdinalIgnoreCase))
            {
                if (i + 1 < args.Length && !string.IsNullOrWhiteSpace(args[i + 1]))
                {
                    return args[i + 1].Trim().Trim('"');
                }
            }
            else if (arg.StartsWith("--data-dir=", StringComparison.OrdinalIgnoreCase))
            {
                string value = arg["--data-dir=".Length..].Trim().Trim('"');
                if (!string.IsNullOrWhiteSpace(value))
                {
                    return value;
                }
            }
        }

        return null;
    }

    private static string ComputeInstanceHash(string normalizedPath)
    {
        byte[] bytes = SHA256.HashData(Encoding.UTF8.GetBytes(normalizedPath.TrimEnd('\\', '/').ToLowerInvariant()));
        return Convert.ToHexString(bytes[..6]).ToLowerInvariant();
    }

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AllowSetForegroundWindow(uint dwProcessId);
}
