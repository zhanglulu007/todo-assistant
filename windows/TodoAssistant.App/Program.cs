using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using TodoAssistant.App.Services;

namespace TodoAssistant.App;

public static class Program
{
    private const string WakeEventName = @"Local\TodoAssistant.WakeMainWindow.v1";
    private const uint AsfwAny = 0xFFFFFFFF;

    private static EventWaitHandle? s_wakeEvent;
    private static CancellationTokenSource? s_wakeCts;

    internal static bool StartInBackground { get; private set; }
    internal static bool StartedFromToast { get; private set; }
    internal static AppActivationArguments? InitialActivationArgs { get; private set; }
    internal static string[] CommandLineArgs { get; private set; } = [];

    [STAThread]
    private static int Main(string[] args)
    {
        // Must be set before WinUI / taskbar / notification registration so Windows uses our short explicit AUMID.
        ToastComActivator.SetProcessAppUserModelId();

        CommandLineArgs = args;
        StartInBackground = args.Any(a =>
            string.Equals(a, "--background", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(a, "/background", StringComparison.OrdinalIgnoreCase));
        StartedFromToast = args.Any(a =>
            string.Equals(a, ToastComActivator.ToastActivatedArg, StringComparison.OrdinalIgnoreCase));

        WinRT.ComWrappersSupport.InitializeComWrappers();

        AppActivationArguments activatedArgs = AppInstance.GetCurrent().GetActivatedEventArgs();
        InitialActivationArgs = activatedArgs;

        AppInstance mainInstance = AppInstance.FindOrRegisterForKey("TodoAssistant.MainInstance");
        if (!mainInstance.IsCurrent)
        {
            // When launched via COM toast activation while the primary instance already exists,
            // COM routes Activate directly to the primary instance; avoid forcing the window open.
            if (StartedFromToast)
            {
                return 0;
            }

            // Grant foreground rights and signal the named Win32 wake event (reliable even under EnableLUA=0 / elevated).
            try
            {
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

    [DllImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AllowSetForegroundWindow(uint dwProcessId);
}
